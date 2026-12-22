package es.wiyarmir.circuit.tla

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import es.wiyarmir.circuit.CircuitModelChecker
import es.wiyarmir.circuit.DeferredCall
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TlcTraceConformanceTest {
  private val runner = TlcRunner.fromSystemProperty()
  private val specDir: Path = Path.of(
    checkNotNull(javaClass.getResource("/tla/QuoteConfirm.tla")).toURI(),
  ).parent

  @Test
  fun `QuoteConfirm TLA+ spec satisfies safety and fair liveness`() {
    val result = runner.check(
      specFile = specDir.resolve("QuoteConfirm.tla"),
      cfgFile = specDir.resolve("QuoteConfirm.cfg"),
    )
    val passed = assertIs<TlcResult.Passed>(result, result.output)
    println("TLC QuoteConfirm: distinctStates=${passed.distinctStates}")
    assertTrue((passed.distinctStates ?: 0L) > 0L)
  }

  @Test
  fun `SignOutStore TLA+ spec satisfies safety and fair liveness`() {
    val result = runner.check(
      specFile = specDir.resolve("SignOutStore.tla"),
      cfgFile = specDir.resolve("SignOutStore.cfg"),
    )
    val passed = assertIs<TlcResult.Passed>(result, result.output)
    println("TLC SignOutStore: distinctStates=${passed.distinctStates}")
    assertTrue((passed.distinctStates ?: 0L) > 0L)
  }

  @Test
  fun `valid QuoteConfirm trace is accepted with explicit reachability witness`() {
    val trace = """
      <<
        [price |-> 0, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> FALSE, done |-> TRUE, orderPrice |-> 100]
      >>
    """.trimIndent()
    val result = runner.validateTrace(
      specDir = specDir,
      baseModule = "QuoteConfirm",
      traceLiteral = trace,
      traceLength = 5,
      observationExpr = "[price |-> price, submitting |-> submitting, done |-> done, orderPrice |-> orderPrice]",
    )
    val accepted = assertIs<TraceConformanceResult.Accepted>(result, result.output)
    assertTrue(accepted.stepsMatched == 5)
  }

  @Test
  fun `impossible QuoteConfirm trace (order at unshown price 105) is rejected`() {
    val impossibleTrace = """
      <<
        [price |-> 0, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> FALSE, done |-> TRUE, orderPrice |-> 105]
      >>
    """.trimIndent()
    val result = runner.validateTrace(
      specDir = specDir,
      baseModule = "QuoteConfirm",
      traceLiteral = impossibleTrace,
      traceLength = 5,
      observationExpr = "[price |-> price, submitting |-> submitting, done |-> done, orderPrice |-> orderPrice]",
    )
    assertIs<TraceConformanceResult.Rejected>(result, result.output)
  }

  @Test
  fun `valid SignOutStore trace is accepted and late-write-after-signout trace is rejected`() {
    val validTrace = """
      <<
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-2", signedOut |-> FALSE],
        [stored |-> "none", signedOut |-> TRUE]
      >>
    """.trimIndent()
    val obs = "[stored |-> stored, signedOut |-> signedOut]"
    assertIs<TraceConformanceResult.Accepted>(
      runner.validateTrace(specDir, "SignOutStore", validTrace, 5, obs),
    )

    val impossibleLateWrite = """
      <<
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "none", signedOut |-> TRUE],
        [stored |-> "token-2", signedOut |-> TRUE]
      >>
    """.trimIndent()
    assertIs<TraceConformanceResult.Rejected>(
      runner.validateTrace(specDir, "SignOutStore", impossibleLateWrite, 4, obs),
    )
  }

  @Test
  fun `singleton initial-state trace is accepted and mismatched traceLength returns Error`() {
    val singleObs = """<< [stored |-> "token-1", signedOut |-> FALSE] >>"""
    val obs = "[stored |-> stored, signedOut |-> signedOut]"
    val accepted = assertIs<TraceConformanceResult.Accepted>(
      runner.validateTrace(specDir, "SignOutStore", singleObs, 1, obs),
    )
    assertTrue(accepted.stepsMatched == 1)

    assertIs<TraceConformanceResult.Error>(
      runner.validateTrace(specDir, "SignOutStore", singleObs, 5, obs),
    )
  }

  private data class QuoteUiState(
    val price: Int,
    val submitting: Boolean,
    val done: Boolean,
    val onBuy: () -> Unit,
  ) : CircuitUiState

  @Test
  fun `level A CircuitModelChecker recordTrace conforms to QuoteConfirm TLA+ spec and rejects racy trace`() {
    class Env {
      val prices = MutableStateFlow(0)
      val orderCall = DeferredCall<String, Unit>()
      var orderPrice = 0
    }

    fun buildChecker(latchPrice: Boolean) = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<QuoteUiState> {
        @Composable
        override fun present(): QuoteUiState {
          val price by env.prices.collectAsState()
          var submitting by remember { mutableStateOf(false) }
          var done by remember { mutableStateOf(false) }
          val scope = rememberCoroutineScope()
          return QuoteUiState(price, submitting, done) {
            if (price > 0 && !submitting && !done) {
              val latched = price
              submitting = true
              scope.launch {
                env.orderCall.await()
                env.orderPrice = if (latchPrice) latched else env.prices.value
                submitting = false
                done = true
              }
            }
          }
        }
      }
    }
      .action("Price(100)") { env, _ -> env.prices.value = 100 }
      .action("Price(105)") { env, _ -> env.prices.value = 105 }
      .action("TapBuy") { _, s -> s.onBuy() }
      .action("OrderReturns") { env, _ -> env.orderCall.succeed(Unit) }
      .build()

    val observe: (Env, QuoteUiState) -> TlaValue.Record = { env, s ->
      tlaRecord(
        "price" to TlaValue.Num(s.price),
        "submitting" to TlaValue.Bool(s.submitting),
        "done" to TlaValue.Bool(s.done),
        "orderPrice" to TlaValue.Num(env.orderPrice),
      )
    }

    val safeTrace = buildChecker(latchPrice = true)
      .recordTrace("Price(100)", "TapBuy", "Price(105)", "OrderReturns", observe = observe)
      .dedupStuttering()
    assertEquals(5, safeTrace.size)
    runner.validateRecords(specDir, "QuoteConfirm", safeTrace).assertAccepted()

    val racyTrace = buildChecker(latchPrice = false)
      .recordTrace("Price(100)", "TapBuy", "Price(105)", "OrderReturns", observe = observe)
      .dedupStuttering()
    assertIs<TraceConformanceResult.Rejected>(
      runner.validateRecords(specDir, "QuoteConfirm", racyTrace),
    )

    val a = tlaRecord("x" to TlaValue.Num(1))
    val b = tlaRecord("x" to TlaValue.Num(2))
    assertEquals(emptyList(), emptyList<TlaValue.Record>().dedupStuttering())
    assertEquals(listOf(a), listOf(a).dedupStuttering())
    assertEquals(listOf(a, b, a), listOf(a, a, b, a).dedupStuttering())
  }
}
