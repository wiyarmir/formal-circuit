package es.wiyarmir.circuit

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Temporal liveness (`leadsTo` under weak fairness) tests, including deadlock, starvation,
 * goal-containing SCC traps, and per-request fairness.
 */
class CoreLivenessTest {
  enum class Phase { Idle, InFlight, Done, Stuck }
  enum class Event { Start, Tick, Finish, FailToStuck, Reset }

  @Test
  fun `inFlight leadsTo not-inFlight holds under weak fairness on Finish`() {
    val result = CoreModelChecker.forReducer<Phase, Event, Unit, Nothing>(
      initial = Phase.Idle,
      inputs = { s ->
        when (s) {
          Phase.Idle -> listOf(Event.Start, Event.Tick)
          Phase.InFlight -> listOf(Event.Tick, Event.Finish)
          Phase.Done -> listOf(Event.Reset)
          Phase.Stuck -> emptyList()
        }
      },
      reduce = { s, e ->
        val next = when (s) {
          Phase.Idle -> if (e == Event.Start) Phase.InFlight else Phase.Idle
          Phase.InFlight -> if (e == Event.Finish) Phase.Done else Phase.InFlight
          Phase.Done -> if (e == Event.Reset) Phase.Idle else Phase.Done
          Phase.Stuck -> Phase.Stuck
        }
        Transition(next)
      },
    )
      .fair("finish completes", enabled = { it == Phase.InFlight }, taken = { _, e, _ -> e == Event.Finish })
      .leadsTo("in-flight resolves", trigger = { it == Phase.InFlight }, goal = { it != Phase.InFlight })
      .build()
      .check()
    assertIs<CoreCheckResult.Exhausted<Phase, Event, Unit, Nothing>>(result)
  }

  @Test
  fun `without fairness, Tick self-loop starves InFlight and produces a lasso counterexample`() {
    val result = CoreModelChecker.forReducer<Phase, Event, Unit, Nothing>(
      initial = Phase.Idle,
      inputs = { s ->
        when (s) {
          Phase.Idle -> listOf(Event.Start)
          Phase.InFlight -> listOf(Event.Tick, Event.Finish)
          Phase.Done, Phase.Stuck -> emptyList()
        }
      },
      reduce = { s, e ->
        Transition(
          when (e) {
            Event.Start -> Phase.InFlight
            Event.Finish -> Phase.Done
            else -> s
          },
        )
      },
    )
      .leadsTo("in-flight resolves", trigger = { it == Phase.InFlight }, goal = { it != Phase.InFlight })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<Phase, Event, Unit, Nothing>>(result)
    assertEquals("in-flight resolves", violated.property)
    assertEquals(listOf(Event.Start), violated.prefix)
    assertEquals(listOf(Event.Tick), violated.cycle)
    assertEquals(Phase.InFlight, violated.cycleStartState)
  }

  @Test
  fun `deadlock (terminal state with no outgoing edges) violates leadsTo with empty cycle`() {
    val result = CoreModelChecker.forReducer<Phase, Event, Unit, Nothing>(
      initial = Phase.Idle,
      inputs = { s ->
        when (s) {
          Phase.Idle -> listOf(Event.Start)
          Phase.InFlight -> listOf(Event.FailToStuck, Event.Finish)
          Phase.Done, Phase.Stuck -> emptyList()
        }
      },
      reduce = { _, e ->
        Transition(
          when (e) {
            Event.Start -> Phase.InFlight
            Event.FailToStuck -> Phase.Stuck
            Event.Finish -> Phase.Done
            else -> Phase.Idle
          },
        )
      },
    )
      .fair("finish completes", enabled = { it == Phase.InFlight }, taken = { _, e, _ -> e == Event.Finish })
      .leadsTo("reaches Done", trigger = { it == Phase.InFlight }, goal = { it == Phase.Done })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<Phase, Event, Unit, Nothing>>(result)
    assertEquals(listOf(Event.Start, Event.FailToStuck), violated.prefix)
    assertTrue(violated.cycle.isEmpty(), "expected deadlock empty cycle, got ${violated.cycle}")
    assertEquals(Phase.Stuck, violated.cycleStartState)
  }

  @Test
  fun `goal-free sub-cycle inside a larger SCC that also contains a goal state is still caught`() {
    // Full graph is one single SCC: A <-> B <-> Goal <-> A.
    // Trigger = A, Goal = Goal. The A <-> B sub-cycle avoids Goal forever.
    val result = CoreModelChecker.forReducer<String, String, Unit, Nothing>(
      initial = "A",
      inputs = { s ->
        when (s) {
          "A" -> listOf("toB")
          "B" -> listOf("toA", "toGoal")
          "Goal" -> listOf("toA")
          else -> emptyList()
        }
      },
      reduce = { _, e ->
        Transition(
          when (e) {
            "toB" -> "B"
            "toGoal" -> "Goal"
            else -> "A"
          },
        )
      },
    )
      .leadsTo("A reaches Goal", trigger = { it == "A" }, goal = { it == "Goal" })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<String, String, Unit, Nothing>>(result)
    assertTrue(violated.cycle.isNotEmpty())
    assertTrue(violated.cycleStartState in setOf("A", "B"))
  }

  @Test
  fun `per-request fairness - fairness on request A alone does not hide starvation of request B`() {
    data class TwoPending(val aPending: Boolean, val bPending: Boolean)
    val result = CoreModelChecker.forReducer<TwoPending, String, Unit, Nothing>(
      initial = TwoPending(aPending = true, bPending = true),
      inputs = { s ->
        buildList {
          add("restartA")
          if (s.aPending) add("doneA")
          if (s.bPending) add("doneB")
        }
      },
      reduce = { s, e ->
        Transition(
          when (e) {
            "restartA" -> s.copy(aPending = true)
            "doneA" -> s.copy(aPending = false)
            "doneB" -> s.copy(bPending = false)
            else -> s
          },
        )
      },
    )
      // Only request A is fair; request B can still starve while A cycles restartA <-> doneA.
      .fair("A finishes", enabled = { it.aPending }, taken = { _, e, _ -> e == "doneA" })
      .leadsTo("B eventually finishes", trigger = { it.bPending }, goal = { !it.bPending })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<TwoPending, String, Unit, Nothing>>(result)
    assertTrue(violated.cycle.isNotEmpty())
    assertTrue(violated.cycleStartState.bPending)
  }

  @Test
  fun `deadlock is still caught even when a fairness enabled predicate returns true at the dead state`() {
    data class State(val stuck: Boolean, val bPending: Boolean)
    val result = CoreModelChecker.forReducer<State, String, Unit, Nothing>(
      initial = State(stuck = false, bPending = true),
      inputs = { s -> if (s.stuck) emptyList() else listOf("fail", "doneB") },
      reduce = { s, e ->
        Transition(
          when (e) {
            "fail" -> s.copy(stuck = true)
            "doneB" -> s.copy(bPending = false)
            else -> s
          },
        )
      },
    )
      .fair("B finishes", enabled = { it.bPending }, taken = { _, e, _ -> e == "doneB" })
      .leadsTo("B eventually finishes", trigger = { it.bPending }, goal = { !it.bPending })
      .build()
      .check()
    val violated = assertIs<CoreCheckResult.LivenessViolated<State, String, Unit, Nothing>>(result)
    assertEquals(listOf("fail"), violated.prefix)
    assertTrue(violated.cycle.isEmpty())
    assertEquals(State(stuck = true, bPending = true), violated.cycleStartState)
  }

  @Test
  fun `multi-state fair lasso replays to cycleStartState and loops back to it`() {
    val checker = CoreModelChecker.forReducer<String, String, Unit, Nothing>(
      initial = "S0",
      inputs = { s ->
        when (s) {
          "S0" -> listOf("go")
          "S1" -> listOf("to2")
          "S2" -> listOf("to3")
          "S3" -> listOf("to1")
          else -> emptyList()
        }
      },
      reduce = { _, e ->
        Transition(
          when (e) {
            "go", "to1" -> "S1"
            "to2" -> "S2"
            "to3" -> "S3"
            else -> "S0"
          },
        )
      },
    )
      .fair("step12", enabled = { it == "S1" }, taken = { _, e, _ -> e == "to2" })
      .fair("step23", enabled = { it == "S2" }, taken = { _, e, _ -> e == "to3" })
      .leadsTo("reaches Done", trigger = { it == "S1" }, goal = { it == "Done" })
      .build()
    val violated = assertIs<CoreCheckResult.LivenessViolated<String, String, Unit, Nothing>>(checker.check())
    assertEquals(violated.cycleStartState, checker.replay(*violated.prefix.toTypedArray()))
    assertEquals(violated.cycleStartState, checker.replay(*(violated.prefix + violated.cycle).toTypedArray()))
    assertTrue(violated.cycle.size >= 3)
  }
}
