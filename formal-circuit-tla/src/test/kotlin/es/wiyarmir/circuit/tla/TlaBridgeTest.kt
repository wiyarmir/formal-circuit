package es.wiyarmir.circuit.tla

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import es.wiyarmir.circuit.Transition
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TlaBridgeTest {
  private val jar = Path.of(
    System.getProperty("formalCircuit.tla2toolsJar")
      ?: error("formalCircuit.tla2toolsJar system property not set"),
  )
  private val runner = TlcRunner(jar)
  private val specDir = Path.of(
    requireNotNull(javaClass.classLoader.getResource("tla/QuoteConfirm.tla")).toURI(),
  ).parent

  private data class QuoteState(
    val price: Int = 0,
    val submitting: Boolean = false,
    val done: Boolean = false,
    val latchedPrice: Int = 0,
    val orderPrice: Int = 0,
  )

  private sealed interface QuoteInput {
    data class EmitPrice(val value: Int) : QuoteInput
    data object TapBuy : QuoteInput
    data object OrderReturns : QuoteInput
  }

  private fun Raise<String>.safeReduce(s: QuoteState, input: QuoteInput): Transition<QuoteState, Unit> =
    when (input) {
      is QuoteInput.EmitPrice -> Transition(s.copy(price = input.value))

      QuoteInput.TapBuy -> {
        ensure(s.price > 0) { "no price" }
        ensure(!s.submitting && !s.done) { "already submitting or done" }
        Transition(s.copy(submitting = true, latchedPrice = s.price))
      }

      QuoteInput.OrderReturns -> {
        ensure(s.submitting && !s.done) { "not submitting" }
        Transition(s.copy(submitting = false, done = true, orderPrice = s.latchedPrice))
      }
    }

  private fun Raise<String>.buggyReduce(s: QuoteState, input: QuoteInput): Transition<QuoteState, Unit> =
    when (input) {
      is QuoteInput.EmitPrice -> Transition(s.copy(price = input.value))

      QuoteInput.TapBuy -> {
        ensure(s.price > 0) { "no price" }
        ensure(!s.submitting && !s.done) { "already submitting or done" }
        Transition(s.copy(submitting = true, latchedPrice = s.price))
      }

      // Bug: orders at latest price instead of the latched price at tap time.
      QuoteInput.OrderReturns -> {
        ensure(s.submitting && !s.done) { "not submitting" }
        Transition(s.copy(submitting = false, done = true, orderPrice = s.price))
      }
    }

  private fun observeQuote(s: QuoteState) = tlaRecord(
    "price" to TlaValue.Num(s.price),
    "submitting" to TlaValue.Bool(s.submitting),
    "done" to TlaValue.Bool(s.done),
    "orderPrice" to TlaValue.Num(s.orderPrice),
  )

  @Test
  fun `Kotlin Arrow Raise reducer trace is accepted by QuoteConfirm TLA+ spec and composes in either`() {
    val trace = recordCoreTrace(
      initial = QuoteState(),
      inputs = listOf(
        QuoteInput.EmitPrice(100),
        QuoteInput.TapBuy,
        QuoteInput.TapBuy, // rejected by Raise; skipped from trace by default
        QuoteInput.EmitPrice(105),
        QuoteInput.OrderReturns,
      ),
      reduce = { s, i -> safeReduce(s, i) },
      observe = ::observeQuote,
    )

    val composed = either {
      val specOk = runner.check(specDir.resolve("QuoteConfirm.tla"), specDir.resolve("QuoteConfirm.cfg"))
        .toEither()
        .mapLeft { "spec failed: $it" }
        .bind()
      val traceOk = runner.validateRecords(specDir, "QuoteConfirm", trace)
        .toEither()
        .mapLeft { "trace failed: $it" }
        .bind()
      specOk.distinctStates to traceOk.stepsMatched
    }
    val (states, steps) = assertIs<Either.Right<Pair<Long?, Int>>>(composed).value
    assertEquals(11L, states)
    assertEquals(5, steps)
  }

  @Test
  fun `buggy Kotlin reducer trace is rejected by QuoteConfirm TLA+ spec`() {
    val buggyTrace = recordCoreTrace(
      initial = QuoteState(),
      inputs = listOf(
        QuoteInput.EmitPrice(100),
        QuoteInput.TapBuy,
        QuoteInput.EmitPrice(105),
        QuoteInput.OrderReturns,
      ),
      reduce = { s, i -> buggyReduce(s, i) },
      observe = ::observeQuote,
    )

    val result = runner.validateRecords(specDir, "QuoteConfirm", buggyTrace)
    assertIs<TraceConformanceResult.Rejected>(result)
    assertFailsWith<AssertionError> { result.assertAccepted() }
  }

  @Test
  fun `TlaValue escapes strings and validates record identifiers`() {
    val input = listOf("a", "\"", "b", "\\", "c", "\n").joinToString("")
    assertEquals(""""a\"b\\c\n"""", TlaValue.Str(input).toTla())
    assertEquals("{ 1, 2 }", TlaValue.Set(listOf(TlaValue.Num(1), TlaValue.Num(2))).toTla())
    assertFailsWith<IllegalArgumentException> { TlaValue.Record(emptyMap()) }
    assertFailsWith<IllegalArgumentException> { tlaRecord("bad-key" to TlaValue.Bool(true)) }
    assertFailsWith<IllegalArgumentException> { TlaValue.Str("\u0000").toTla() }
  }
}
