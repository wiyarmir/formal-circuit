package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure Arrow Raise/Either transition-core tests, pairing every property with a broken-variant negative control.
 */
class CoreModelCheckerTest {
  enum class Rate { Low, High }

  sealed interface BuyInput {
    data class RateArrived(val rate: Rate) : BuyInput
    data object Tap : BuyInput
    data class ComputeSucceeded(val amount: Int) : BuyInput
    data object ComputeFailed : BuyInput
    data object ComputeCancelled : BuyInput
    data object LeaveScreen : BuyInput
  }

  sealed interface BuyEffect {
    data class Compute(val rate: Rate) : BuyEffect
    data class NavigateToConfirm(val amount: Int) : BuyEffect
  }

  enum class BuyRejected { AlreadySubmitting, AlreadyNavigated, RatesUnavailable, NotInFlight, ScreenLeft }

  /**
   * Includes an independent [confirmEffectsEmitted] counter so the safety check counts emitted navigation
   * effects independently of the reducer's own [navigated] flag.
   */
  data class BuyCore(
    val rate: Rate? = null,
    val inFlight: Boolean = false,
    val navigated: Boolean = false,
    val leftScreen: Boolean = false,
    val confirmEffectsEmitted: Int = 0,
  )

  private fun enabledInputs(s: BuyCore): List<BuyInput> = buildList {
    add(BuyInput.RateArrived(Rate.Low))
    add(BuyInput.RateArrived(Rate.High))
    add(BuyInput.Tap)
    add(BuyInput.LeaveScreen)
    if (s.inFlight) {
      add(BuyInput.ComputeSucceeded(if (s.rate == Rate.Low) 100 else 105))
      add(BuyInput.ComputeFailed)
      add(BuyInput.ComputeCancelled)
    }
  }

  private fun Raise<BuyRejected>.reduceSafe(s: BuyCore, input: BuyInput): Transition<BuyCore, BuyEffect> = when (input) {
    is BuyInput.RateArrived -> {
      ensure(!s.leftScreen) { BuyRejected.ScreenLeft }
      Transition(s.copy(rate = input.rate))
    }

    BuyInput.Tap -> {
      ensure(!s.leftScreen) { BuyRejected.ScreenLeft }
      ensure(!s.inFlight) { BuyRejected.AlreadySubmitting }
      ensure(!s.navigated) { BuyRejected.AlreadyNavigated }
      val r = ensureNotNull(s.rate) { BuyRejected.RatesUnavailable }
      Transition(s.copy(inFlight = true), listOf(BuyEffect.Compute(r)))
    }

    is BuyInput.ComputeSucceeded -> {
      ensure(s.inFlight) { BuyRejected.NotInFlight }
      ensure(!s.leftScreen) { BuyRejected.ScreenLeft }
      val effect = BuyEffect.NavigateToConfirm(input.amount)
      Transition(
        s.copy(
          inFlight = false,
          navigated = true,
          confirmEffectsEmitted = s.confirmEffectsEmitted + 1,
        ),
        listOf(effect),
      )
    }

    BuyInput.ComputeFailed, BuyInput.ComputeCancelled -> {
      ensure(s.inFlight) { BuyRejected.NotInFlight }
      Transition(s.copy(inFlight = false))
    }

    BuyInput.LeaveScreen -> Transition(s.copy(leftScreen = true, inFlight = false))
  }

  private fun checker(
    reducer: Raise<BuyRejected>.(BuyCore, BuyInput) -> Transition<BuyCore, BuyEffect>,
  ): CoreModelChecker<BuyCore, BuyInput, BuyEffect, BuyRejected> =
    CoreModelChecker.forReducer(BuyCore(), ::enabledInputs, reducer)
      .always("never in-flight without rates") { s -> assertTrue(!(s.inFlight && s.rate == null)) }
      .always("at most one confirmation per visit") { s ->
        assertTrue(s.confirmEffectsEmitted <= 1, "emitted=${s.confirmEffectsEmitted}")
      }
      .onStep("second tap while in-flight is rejected") { step ->
        if (step.from.inFlight && step.input == BuyInput.Tap && !step.from.leftScreen) {
          assertEquals(Either.Left(BuyRejected.AlreadySubmitting), step.outcome)
        }
      }
      .onStep("no navigation effect after leaving screen") { step ->
        if (step.from.leftScreen) {
          assertTrue(step.effects.none { it is BuyEffect.NavigateToConfirm })
        }
      }
      .build()

  @Test
  fun `safe Arrow Raise reducer exhausts finite model with zero violations`() {
    val result = checker { s, i -> reduceSafe(s, i) }.check()
    val exhausted = assertIs<CoreCheckResult.Exhausted<BuyCore, BuyInput, BuyEffect, BuyRejected>>(result)
    println("core safe: $exhausted")
    assertTrue(exhausted.statesExplored >= 6)
    assertTrue(exhausted.transitionsExplored >= exhausted.statesExplored)
  }

  @Test
  fun `broken variant without rates guard is caught on Tap at depth 1`() {
    val c = checker { s, i ->
      if (i == BuyInput.Tap) {
        ensure(!s.leftScreen) { BuyRejected.ScreenLeft }
        ensure(!s.inFlight) { BuyRejected.AlreadySubmitting }
        ensure(!s.navigated) { BuyRejected.AlreadyNavigated }
        // Bug: forgot ensureNotNull(s.rate)
        Transition(s.copy(inFlight = true))
      } else {
        reduceSafe(s, i)
      }
    }
    val violated = assertIs<CoreCheckResult.Violated<BuyCore, BuyInput, BuyEffect, BuyRejected>>(c.check())
    assertEquals("never in-flight without rates", violated.property)
    assertEquals(listOf<BuyInput>(BuyInput.Tap), violated.trace)
    assertThrows<PropertyViolation> { c.replay(*violated.trace.toTypedArray()) }
  }

  @Test
  fun `broken variant without already-navigated guard allows two confirmations in one visit`() {
    val c = checker { s, i ->
      if (i == BuyInput.Tap) {
        ensure(!s.leftScreen) { BuyRejected.ScreenLeft }
        ensure(!s.inFlight) { BuyRejected.AlreadySubmitting }
        // Bug: forgot ensure(!s.navigated)
        val r = ensureNotNull(s.rate) { BuyRejected.RatesUnavailable }
        Transition(s.copy(inFlight = true), listOf(BuyEffect.Compute(r)))
      } else {
        reduceSafe(s, i)
      }
    }
    val violated = assertIs<CoreCheckResult.Violated<BuyCore, BuyInput, BuyEffect, BuyRejected>>(c.check())
    assertEquals("at most one confirmation per visit", violated.property)
    assertEquals(5, violated.trace.size)
    assertThrows<PropertyViolation> { c.replay(*violated.trace.toTypedArray()) }
  }

  @Test
  fun `edge invariant distinguishes silent no-op from rejected self-loop`() {
    val c = checker { s, i ->
      if (s.inFlight && i == BuyInput.Tap && !s.leftScreen) {
        // Bug: silently returns same state as Right instead of raising AlreadySubmitting
        Transition(s)
      } else {
        reduceSafe(s, i)
      }
    }
    val violated = assertIs<CoreCheckResult.Violated<BuyCore, BuyInput, BuyEffect, BuyRejected>>(c.check())
    assertEquals("second tap while in-flight is rejected", violated.property)
    assertEquals(3, violated.trace.size)
  }

  @Test
  fun `exceeding state budget returns Inconclusive rather than passing`() {
    val result = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { s, d -> Transition(s + d) },
    )
      .maxStates(50)
      .build()
      .check()
    val inconclusive = assertIs<CoreCheckResult.Inconclusive<Int, Int, Unit, Nothing>>(result)
    assertEquals(50, inconclusive.statesExplored)
    assertTrue(inconclusive.reason.contains("maxStates"))
  }

  @Test
  fun `performance benchmark - 5000 state graph exhausts well under budget`() {
    val limit = 5_000
    val result = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
      initial = 0,
      inputs = { s -> if (s + 1 < limit) listOf(1, 2) else emptyList() },
      reduce = { s, d -> Transition(minOf(s + d, limit - 1)) },
    )
      .always("in bounds") { s -> assertTrue(s in 0 until limit) }
      .build()
      .check()
    val exhausted = assertIs<CoreCheckResult.Exhausted<Int, Int, Unit, Nothing>>(result)
    println("core benchmark: $exhausted")
    assertEquals(limit, exhausted.statesExplored)
    assertTrue(exhausted.durationMs < 2_000, "took ${exhausted.durationMs}ms")
    assertEquals(limit, result.assertExhausted().statesExplored)
  }

  @Test
  fun `assertExhausted throws on Violated and Inconclusive`() {
    val violated = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { s, d -> Transition(s + d) },
    )
      .always("zero") { assertEquals(0, it) }
      .build()
      .check()
    assertFailsWith<AssertionError> { violated.assertExhausted() }

    val inconclusive = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { s, d -> Transition(s + d) },
    )
      .maxStates(3)
      .build()
      .check()
    assertFailsWith<AssertionError> { inconclusive.assertExhausted() }
  }

  @Test
  fun `forEither and onRejected check Either-returning reducers directly`() {
    val rejectedInputs = mutableListOf<String>()
    val result = CoreModelChecker.forEither(
      initial = 0,
      inputs = { listOf(1, -1) },
      reduce = { s, d ->
        if (d < 0) Either.Left("negative") else Either.Right(Transition<Int, Unit>(minOf(s + d, 2)))
      },
    )
      .onRejected("negative rejected with reason") { _, input, reason ->
        assertEquals(-1, input)
        assertEquals("negative", reason)
        rejectedInputs += reason
      }
      .build()
      .check()
      .assertExhausted()
    assertEquals(3, result.statesExplored)
    assertTrue(rejectedInputs.isNotEmpty())
  }

  @Test
  fun `deadlockFree catches stuck states and respects allowTerminal`() {
    val stuck = CoreModelChecker.forEither(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { s, d ->
        if (s >= 2) Either.Left("stuck") else Either.Right(Transition<Int, Unit>(s + d))
      },
    )
      .deadlockFree()
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.Violated<Int, Int, Unit, String>>(stuck)
    assertEquals("deadlock-free", violated.property)
    assertEquals(2, violated.state)
    assertEquals(listOf(1, 1), violated.trace)

    CoreModelChecker.forEither(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { s, d ->
        if (s >= 2) Either.Left("done") else Either.Right(Transition<Int, Unit>(s + d))
      },
    )
      .deadlockFree(allowTerminal = { it == 2 })
      .build()
      .check()
      .assertExhausted()

    // Empty inputs list is also a deadlock, and an exception in allowTerminal returns Violated.
    val emptyInputs = CoreModelChecker.forEither<Int, Int, Unit, String>(
      initial = 0,
      inputs = { emptyList() },
      reduce = { s, _ -> Either.Right(Transition(s)) },
    )
      .deadlockFree()
      .build()
      .check()
    assertEquals("deadlock-free", assertIs<CoreCheckResult.Violated<Int, Int, Unit, String>>(emptyInputs).property)

    val throwingAllow = CoreModelChecker.forEither<Int, Int, Unit, String>(
      initial = 0,
      inputs = { emptyList() },
      reduce = { s, _ -> Either.Right(Transition(s)) },
    )
      .deadlockFree(allowTerminal = { error("predicate boom") })
      .build()
      .check()
    assertEquals("deadlock-free", assertIs<CoreCheckResult.Violated<Int, Int, Unit, String>>(throwingAllow).property)

    // replay() also checks deadlockFree at the final state (including initial-state deadlock).
    val initialDeadlockChecker = CoreModelChecker.forEither<Int, Int, Unit, String>(
      initial = 0,
      inputs = { listOf(1) },
      reduce = { _, _ -> Either.Left("blocked") },
    )
      .deadlockFree()
      .build()
    assertEquals("deadlock-free", assertIs<CoreCheckResult.Violated<Int, Int, Unit, String>>(initialDeadlockChecker.check()).property)
    assertEquals("deadlock-free", assertFailsWith<PropertyViolation> { initialDeadlockChecker.replay() }.property)
  }

  @Test
  fun `leadsTo handles nullable states where null disables weak fairness`() {
    val result = CoreModelChecker.forEither<Int?, String, Unit, Unit>(
      initial = null,
      inputs = { listOf("toggle", "finish") },
      reduce = { s, i ->
        when {
          i == "toggle" -> Either.Right(Transition(if (s == null) 1 else null))
          i == "finish" && s == 1 -> Either.Right(Transition(2))
          else -> Either.Left(Unit)
        }
      },
    )
      .fair(name = "finish", enabled = { it == 1 }, taken = { from, i, _ -> from == 1 && i == "finish" })
      .leadsTo(name = "reaches 2", trigger = { it == null }, goal = { it == 2 })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<Int?, String, Unit, Unit>>(result)
    assertEquals("reaches 2", violated.property)
    assertTrue(violated.cycle.isNotEmpty())
  }
}
