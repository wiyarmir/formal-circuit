package es.wiyarmir.circuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiEvent
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An invented quote-then-confirm screen: a live price, a Buy tap, and a slow order call. */
class QuoteConfirmTest {
  data class State(val price: Double?, val submitting: Boolean, val done: Boolean, val sink: (Buy) -> Unit) : CircuitUiState

  data object Buy : CircuitUiEvent

  class Env {
    val prices = MutableStateFlow<Double?>(null)
    val orderCall = CompletableDeferred<Unit>()
    val pricesShownAtTap = mutableListOf<Double>()
    val orders = mutableListOf<Double>()
  }

  /** Latches the quoted price at tap and ignores taps while an order is in flight. */
  class SafePresenter(private val env: Env) : Presenter<State> {
    @Composable
    override fun present(): State {
      val price by env.prices.collectAsState()
      var submitting by remember { mutableStateOf(false) }
      var done by remember { mutableStateOf(false) }
      val scope = rememberCoroutineScope()
      return State(price, submitting, done) {
        val quoted = price
        if (quoted != null && !submitting && !done) {
          submitting = true
          scope.launch {
            env.orderCall.await()
            env.orders += quoted
            submitting = false
            done = true
          }
        }
      }
    }
  }

  /** Deliberate race: reads the price after the slow call returns, and lets a second tap through. */
  class RacyPresenter(private val env: Env) : Presenter<State> {
    @Composable
    override fun present(): State {
      val price by env.prices.collectAsState()
      val latest by rememberUpdatedState(price)
      var done by remember { mutableStateOf(false) }
      val scope = rememberCoroutineScope()
      return State(price, false, done) {
        if (price != null && !done) {
          scope.launch {
            env.orderCall.await()
            env.orders += latest!!
            done = true
          }
        }
      }
    }
  }

  private fun checker(presenter: (Env) -> Presenter<State>) =
    CircuitModelChecker.forPresenter(::Env, presenter)
      .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
      .action("Price(105)") { env, _ -> env.prices.value = 105.0 }
      .action("Tap#1") { env, s -> tap(env, s) }
      .action("Tap#2") { env, s -> tap(env, s) }
      .action("OrderReturns") { env, _ -> env.orderCall.complete(Unit) }
      .invariant("at most one order") { env, _ -> assertTrue(env.orders.size <= 1, "orders=${env.orders}") }
      .invariant("order at a price the user saw when tapping") { env, _ ->
        env.orders.forEach { assertTrue(it in env.pricesShownAtTap, "ordered at $it, saw ${env.pricesShownAtTap}") }
      }
      .eventually("a tap on a quote ends in exactly one order") { env, history ->
        if (env.pricesShownAtTap.isNotEmpty()) {
          assertEquals(1, env.orders.size)
          assertTrue(history.last().done)
        }
      }
      .build()

  private fun tap(env: Env, s: State) {
    s.price?.let { env.pricesShownAtTap += it }
    s.sink(Buy)
  }

  @Test
  fun `safe presenter holds every property over every ordering`() {
    val result = checker(::SafePresenter).check()
    println("safe: ${result.runs} runs, ${result.completeOrderings} full orderings, ${result.statesSeen} states, ${result.durationMs} ms")
    assertNull(result.failure, result.failure?.toString())
    assertEquals(120, result.completeOrderings)
  }

  @Test
  fun `racy presenter fails with a shortest replayable trace`() {
    val c = checker(::RacyPresenter)
    val result = c.check()
    val failure = assertNotNull(result.failure)
    println("racy: ${result.runs} runs, ${result.durationMs} ms\n$failure")
    assertEquals("order at a price the user saw when tapping", failure.property)
    assertEquals(listOf("Price(100)", "Tap#1", "Price(105)", "OrderReturns"), failure.trace)
    assertThrows<PropertyViolation> { c.replay(*failure.trace.toTypedArray()) }
  }

  @Test
  fun `state fingerprinting prunes duplicate branches while still catching the race`() {
    val safePruned = CircuitModelChecker.forPresenter(::Env, ::SafePresenter)
      .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
      .action("Price(105)") { env, _ -> env.prices.value = 105.0 }
      .action("Tap#1") { env, s -> tap(env, s) }
      .action("Tap#2") { env, s -> tap(env, s) }
      .action("OrderReturns") { env, _ -> env.orderCall.complete(Unit) }
      .fingerprint { env, s ->
        listOf(s?.price, s?.submitting, s?.done, env.orders.toList(), env.pricesShownAtTap.toList())
      }
      .invariant("at most one order") { env, _ -> assertTrue(env.orders.size <= 1) }
      .invariant("order at a price the user saw when tapping") { env, _ ->
        env.orders.forEach { assertTrue(it in env.pricesShownAtTap) }
      }
      .build()
      .check()
    assertNull(safePruned.failure, safePruned.failure?.toString())
    assertTrue(safePruned.prunedBranches > 0, "expected pruning")
    assertTrue(safePruned.runs < 326, "expected fewer than 326 runs, got ${safePruned.runs}")

    val racyPruned = CircuitModelChecker.forPresenter(::Env, ::RacyPresenter)
      .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
      .action("Price(105)") { env, _ -> env.prices.value = 105.0 }
      .action("Tap#1") { env, s -> tap(env, s) }
      .action("Tap#2") { env, s -> tap(env, s) }
      .action("OrderReturns") { env, _ -> env.orderCall.complete(Unit) }
      .fingerprint { env, s ->
        listOf(s?.price, s?.submitting, s?.done, env.orders.toList(), env.pricesShownAtTap.toList())
      }
      .invariant("order at a price the user saw when tapping") { env, _ ->
        env.orders.forEach { assertTrue(it in env.pricesShownAtTap) }
      }
      .build()
      .check()
    val failure = assertNotNull(racyPruned.failure)
    assertEquals("order at a price the user saw when tapping", failure.property)
    assertEquals(4, failure.trace.size)
  }

  @Test
  fun `combining fingerprint pruning with history-based eventually is rejected`() {
    assertThrows<IllegalArgumentException> {
      CircuitModelChecker.forPresenter(::Env, ::SafePresenter)
        .action("Price(100)") { env, _ -> env.prices.value = 100.0 }
        .fingerprint { _, s -> s?.price }
        .eventually("saw price") { _, history -> assertTrue(history.any { it.price != null }) }
        .build()
    }
  }
}
