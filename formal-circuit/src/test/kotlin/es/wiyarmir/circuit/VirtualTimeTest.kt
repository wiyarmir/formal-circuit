package es.wiyarmir.circuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class VirtualTimeTest {
  private data class CountdownState(val remaining: Int) : CircuitUiState

  @Test
  fun `advanceTime drives chained presenter delays and cancels timers on leaveScreen`() {
    class Env {
      var ticksAfterLeave = 0
      var left = false
    }

    val result = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<CountdownState> {
        @Composable
        override fun present(): CountdownState {
          var remaining by remember { mutableIntStateOf(3) }
          LaunchedEffect(Unit) {
            while (remaining > 0) {
              delay(1.seconds)
              if (env.left) env.ticksAfterLeave++
              remaining--
            }
          }
          return CountdownState(remaining)
        }
      }
    }
      .advanceTime("Tick3s", 3.seconds)
      .leaveScreen { it.left = true }
      .invariant("no timer fires after leaving") { env, _ -> assertEquals(0, env.ticksAfterLeave) }
      .cover("countdown reached zero") { _, s -> s.remaining == 0 }
      .build()
      .check()
      .assertPassed()

    assertEquals(2, result.completeOrderings)
  }

  @Test
  fun `advanceTime explores withTimeout before and after reply in SuspendModelChecker`() {
    class TimeoutEnv {
      val call = DeferredCall<String, Int>()
      var timedOut = false
      var value: Int? = null
    }

    val result = SuspendModelChecker.forCode { TimeoutEnv() }
      .action("Start") { env ->
        try {
          withTimeout(5.seconds) {
            env.value = env.call.await().getOrNull()
          }
        } catch (_: TimeoutCancellationException) {
          env.timedOut = true
        }
      }
      .action("Reply", enabledWhen = { it.call.invocations > 0 }) { it.call.succeed(99) }
      .advanceTime("Expire5s", 5.seconds)
      .invariant("never both timed out and succeeded") { env ->
        assertTrue(!(env.timedOut && env.value != null))
      }
      .cover("reply arrived in time") { it.value == 99 }
      .cover("request timed out") { it.timedOut }
      .build()
      .check()
      .assertPassed()

    assertTrue(result.completeOrderings >= 2)
  }

  @Test
  fun `advanceTime rejects negative, infinite, sub-millisecond, or fingerprinted configs`() {
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }.advanceTime("Neg", (-1).milliseconds)
    }
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }.advanceTime("Inf", Duration.INFINITE)
    }
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }.advanceTime("SubMs", 500.microseconds)
    }
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }
        .advanceTime("1s", 1.seconds)
        .fingerprint { it }
        .build()
    }
  }

  @Test
  fun `same-deadline cancellation prevents second timer from firing and infinite delay never fires`() {
    class SameDeadlineEnv(val scope: CoroutineScope) {
      var secondFired = false
      var infiniteFired = false
    }

    val result = SuspendModelChecker.forCode { SameDeadlineEnv(it) }
      .action("ScheduleBoth") { env ->
        var job2: Job? = null
        env.scope.launch {
          delay(1.seconds)
          job2?.cancel()
        }
        job2 = env.scope.launch {
          delay(1.seconds)
          env.secondFired = true
        }
        env.scope.launch {
          delay(Long.MAX_VALUE)
          env.infiniteFired = true
        }
      }
      .advanceTime("1s", 1.seconds)
      .invariant("same-deadline cancelled timer does not fire") { assertTrue(!it.secondFired) }
      .invariant("infinite delay never fires") { assertTrue(!it.infiniteFired) }
      .build()
      .check()
      .assertPassed()
    assertTrue(result.runs > 0)
  }

  @Test
  fun `advanceTime catches stale-quote race when timer expires before confirmation`() {
    class QuoteEnv {
      val call = DeferredCall<String, Unit>()
      var expired = false
      var orderedAfterExpiry = false
    }

    val result = SuspendModelChecker.forCode { QuoteEnv() }
      .action("Submit") { env ->
        env.call.await()
        if (env.expired) env.orderedAfterExpiry = true
      }
      .action("StartExpiryTimer") { env ->
        delay(30.seconds)
        env.expired = true
      }
      .action("ServerReplies", enabledWhen = { it.call.invocations > 0 }) { it.call.succeed(Unit) }
      .advanceTime("30s", 30.seconds)
      .invariant("never orders after quote expires") { assertTrue(!it.orderedAfterExpiry) }
      .build()
      .check()

    val violated = assertIs<ExplorationResult.Violated<QuoteEnv>>(result)
    assertEquals("never orders after quote expires", violated.failure.property)
  }

  @Test
  fun `forPresenterWithDispatcher drives injected IO dispatcher delays with advanceTime`() {
    class PollEnv(val ioDispatcher: CoroutineDispatcher) {
      val bgScope = CoroutineScope(ioDispatcher)
      var polls = 0
    }

    CircuitModelChecker.forPresenterWithDispatcher(::PollEnv) { env ->
      object : Presenter<CountdownState> {
        @Composable
        override fun present(): CountdownState {
          LaunchedEffect(Unit) {
            val job = env.bgScope.launch(env.ioDispatcher) {
              while (true) {
                env.polls++
                delay(5.seconds)
              }
            }
            try {
              kotlinx.coroutines.awaitCancellation()
            } finally {
              job.cancel()
            }
          }
          return CountdownState(env.polls)
        }
      }
    }
      .advanceTime("Poll10s", 10.seconds)
      .leaveScreen()
      .invariant("polls bounded to 3 within 10s") { env, _ -> assertTrue(env.polls <= 3) }
      .cover("polled 3 times at 0s, 5s, 10s before leaving") { env, _ -> env.polls == 3 }
      .build()
      .check()
      .assertPassed()
  }

  @Test
  fun `failOnPendingTimers catches forgotten advanceTime and passes once timers fire or cancel`() {
    class TimerEnv

    val forgotten = SuspendModelChecker.forCode { TimerEnv() }
      .action("Schedule") { delay(5.seconds) }
      .failOnPendingTimers()
      .build()
      .check()
    val violated = assertIs<ExplorationResult.Violated<TimerEnv>>(forgotten)
    assertEquals("no pending timers", violated.failure.property)

    // Advancing past the timer clears it.
    SuspendModelChecker.forCode { TimerEnv() }
      .action("Schedule") { delay(5.seconds) }
      .advanceTime("5s", 5.seconds, enabledWhen = { true })
      .failOnPendingTimers()
      .build()
      .check()
      .also { assertIs<ExplorationResult.Violated<TimerEnv>>(it) } // fails on 5s -> Schedule ordering

    SuspendModelChecker.forCode { TimerEnv() }
      .action("Schedule") { delay(5.seconds) }
      .advanceTime("5s", 5.seconds)
      .failOnPendingTimers()
      .build()
      .replay("Schedule", "5s")

    val circuitForgotten = CircuitModelChecker.forPresenter(::TimerEnv) {
      object : Presenter<CountdownState> {
        @Composable
        override fun present(): CountdownState {
          LaunchedEffect(Unit) { delay(5.seconds) }
          return CountdownState(0)
        }
      }
    }
      .failOnPendingTimers()
      .build()
      .check()
    assertEquals("no pending timers", assertIs<ExplorationResult.Violated<CountdownState>>(circuitForgotten).failure.property)

    CircuitModelChecker.forPresenter(::TimerEnv) {
      object : Presenter<CountdownState> {
        @Composable
        override fun present(): CountdownState {
          LaunchedEffect(Unit) { delay(5.seconds) }
          return CountdownState(0)
        }
      }
    }
      .leaveScreen()
      .failOnPendingTimers()
      .build()
      .check()
      .assertPassed()

    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }
        .failOnPendingTimers()
        .fingerprint { it }
        .build()
    }
  }

  @Test
  fun `virtual timer deadline overflow fails instead of silently dropping the timer`() {
    val overflow = SuspendModelChecker.forCode { mutableListOf<String>() }
      .advanceTime("jump 1", 3_000_000_000_000_000_000L.milliseconds)
      .advanceTime("jump 2", 3_000_000_000_000_000_000L.milliseconds)
      .advanceTime("jump 3", 3_000_000_000_000_000_000L.milliseconds)
      .action("schedule overflowing delay") {
        delay(300_000_000_000_000_000L.milliseconds)
      }
      .build()
      .check()
    assertEquals("virtual clock", assertIs<ExplorationResult.Violated<MutableList<String>>>(overflow).failure.property)
  }
}
