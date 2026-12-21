package es.wiyarmir.circuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RefinementTest {
  private enum class AbsPhase { IDLE, SUBMITTING, DONE }
  private enum class AbsInput { START, FINISH }

  private val singleFlightSpec = CoreModelChecker.forReducer<AbsPhase, AbsInput, Unit, String>(
    initial = AbsPhase.IDLE,
    inputs = { AbsInput.entries },
  ) { state, input ->
    when (input) {
      AbsInput.START -> {
        if (state != AbsPhase.IDLE) raise("already active")
        Transition(AbsPhase.SUBMITTING)
      }

      AbsInput.FINISH -> {
        if (state != AbsPhase.SUBMITTING) raise("not submitting")
        Transition(AbsPhase.DONE)
      }
    }
  }.build()

  private data class UiState(
    val phase: AbsPhase,
    val taps: Int,
    val onTap: () -> Unit,
  ) : CircuitUiState

  @Test
  fun `CircuitModelChecker refines passes when presenter stutters and follows spec transitions`() {
    class Env {
      val call = DeferredCall<String, Unit>()
    }

    val result = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<UiState> {
        @Composable
        override fun present(): UiState {
          var phase by remember { mutableStateOf(AbsPhase.IDLE) }
          var taps by remember { mutableStateOf(0) }
          val scope = rememberCoroutineScope()
          return UiState(phase, taps) {
            taps++
            if (phase == AbsPhase.IDLE) {
              phase = AbsPhase.SUBMITTING
              scope.launch {
                env.call.await()
                phase = AbsPhase.DONE
              }
            }
          }
        }
      }
    }
      .action("Tap", repeat = 2) { _, s -> s.onTap() }
      .action("Reply", enabledWhen = { e, _ -> e.call.invocations > 0 }) { e, _ -> e.call.succeed(Unit) }
      .refines(singleFlightSpec, name = "single-flight refinement") { _, s -> s.phase }
      .cover("reached DONE") { _, s -> s.phase == AbsPhase.DONE }
      .build()
      .check()
      .assertPassed()

    assertTrue(result.completeOrderings > 0)
  }

  @Test
  fun `CircuitModelChecker refines catches illegal abstract jump directly from IDLE to DONE`() {
    class Env

    val result = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<UiState> {
        @Composable
        override fun present(): UiState {
          var phase by remember { mutableStateOf(AbsPhase.IDLE) }
          return UiState(phase, 0) { phase = AbsPhase.DONE }
        }
      }
    }
      .action("SkipSubmit") { _, s -> s.onTap() }
      .refines(singleFlightSpec, name = "single-flight refinement") { _, s -> s.phase }
      .build()
      .check()

    val violated = assertIs<ExplorationResult.Violated<UiState>>(result)
    assertEquals("single-flight refinement", violated.failure.property)
    assertEquals(listOf("SkipSubmit"), violated.failure.trace)
  }

  @Test
  fun `SuspendModelChecker refines catches wrong initial state and illegal step`() {
    class Env {
      var phase: AbsPhase = AbsPhase.IDLE
    }

    val illegalStep = SuspendModelChecker.forCode { Env() }
      .action("Jump") { it.phase = AbsPhase.DONE }
      .refines(singleFlightSpec) { it.phase }
      .build()
      .check()
    assertIs<ExplorationResult.Violated<Env>>(illegalStep)

    val wrongInit = SuspendModelChecker.forCode { Env().apply { phase = AbsPhase.DONE } }
      .action("Noop") { }
      .refines(singleFlightSpec) { it.phase }
      .build()
      .check()
    val violatedInit = assertIs<ExplorationResult.Violated<Env>>(wrongInit)
    assertEquals(emptyList(), violatedInit.failure.trace)
  }

  @Test
  fun `CircuitModelChecker refines checks intermediate emissions on multi-step and transient jumps`() {
    class Env

    CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<UiState> {
        @Composable
        override fun present(): UiState {
          var phase by remember { mutableStateOf(AbsPhase.IDLE) }
          val scope = rememberCoroutineScope()
          return UiState(phase, 0) {
            scope.launch {
              phase = AbsPhase.SUBMITTING
              delay(1.milliseconds)
              phase = AbsPhase.DONE
            }
          }
        }
      }
    }
      .action("SubmitAndComplete") { _, s -> s.onTap() }
      .advanceTime("Finish", 1.milliseconds)
      .refines(singleFlightSpec) { _, s -> s.phase }
      .cover("done") { _, s -> s.phase == AbsPhase.DONE }
      .build()
      .check()
      .assertPassed()

    val transientIllegal = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<UiState> {
        @Composable
        override fun present(): UiState {
          var phase by remember { mutableStateOf(AbsPhase.IDLE) }
          val scope = rememberCoroutineScope()
          return UiState(phase, 0) {
            scope.launch {
              phase = AbsPhase.DONE
              delay(1.milliseconds)
              phase = AbsPhase.SUBMITTING
            }
          }
        }
      }
    }
      .action("TransientIllegal") { _, s -> s.onTap() }
      .advanceTime("Recover", 1.milliseconds)
      .refines(singleFlightSpec, name = "no transient jump") { _, s -> s.phase }
      .build()
      .check()

    val violated = assertIs<ExplorationResult.Violated<UiState>>(transientIllegal)
    assertEquals("no transient jump", violated.failure.property)
    assertEquals(AbsPhase.DONE, violated.failure.lastState?.phase)
  }
}
