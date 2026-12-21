package com.wiyarmir.formalcircuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiEvent
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.jupiter.api.Test
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An invented sign-out race: a callback SDK saves refreshed credentials itself before calling back, so
 * cancelling the coroutine that waits for it does not stop the save.
 */
class LogoutRefreshTest {
  data class State(val signedIn: Boolean, val sink: (Event) -> Unit) : CircuitUiState

  sealed interface Event : CircuitUiEvent {
    data object Refresh : Event
    data object SignOut : Event
  }

  class FakeSdk {
    var stored: String? = "token-1"
    private var pending: ((String) -> Unit)? = null
    fun refresh(callback: (String) -> Unit) { pending = callback }
    fun abort() { pending = null }
    fun complete() {
      val cb = pending ?: return
      pending = null
      stored = "token-2" // the SDK writes before it calls back
      cb("token-2")
    }
  }

  class Env {
    val sdk = FakeSdk()
    var signedOut = false
  }

  class SessionPresenter(private val env: Env, private val abortOnCancel: Boolean) : Presenter<State> {
    @Composable
    override fun present(): State {
      val scope = rememberCoroutineScope()
      var refresh by remember { mutableStateOf<Job?>(null) }
      var signedIn by remember { mutableStateOf(true) }
      return State(signedIn) { event ->
        when (event) {
          Event.Refresh -> if (signedIn && refresh?.isActive != true) refresh = scope.launch {
            suspendCancellableCoroutine<String> { c ->
              if (abortOnCancel) c.invokeOnCancellation { env.sdk.abort() }
              env.sdk.refresh { c.resume(it) }
            }
          }

          Event.SignOut -> {
            refresh?.cancel()
            env.sdk.stored = null
            env.signedOut = true
            signedIn = false
          }
        }
      }
    }
  }

  private fun checker(abortOnCancel: Boolean) =
    CircuitModelChecker.forPresenter(::Env) { SessionPresenter(it, abortOnCancel) }
      .action("TapRefresh") { _, s -> s.sink(Event.Refresh) }
      .action("TapSignOut") { _, s -> s.sink(Event.SignOut) }
      .action("SdkReturns") { env, _ -> env.sdk.complete() }
      .leaveScreen()
      .invariant("no credentials after sign-out") { env, _ ->
        if (env.signedOut) assertNull(env.sdk.stored)
      }
      .build()

  @Test
  fun `cancelling the waiting coroutine does not stop the SDK write`() {
    val result = checker(abortOnCancel = false).check()
    val failure = assertNotNull(result.failure)
    println("logout race: ${result.runs} runs, ${result.durationMs} ms\n$failure")
    assertEquals(listOf("TapRefresh", "TapSignOut", "SdkReturns"), failure.trace)
  }

  @Test
  fun `aborting the SDK call on cancellation holds over every ordering`() {
    val result = checker(abortOnCancel = true).check()
    println("logout fixed: ${result.runs} runs, ${result.completeOrderings} full orderings, ${result.durationMs} ms")
    assertNull(result.failure, result.failure?.toString())
    assertTrue(result.completeOrderings == 24)
  }
}
