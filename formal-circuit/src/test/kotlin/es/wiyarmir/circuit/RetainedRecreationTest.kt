package es.wiyarmir.circuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.slack.circuit.retained.rememberRetained
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RetainedRecreationTest {
  private data class FormState(
    val retainedCount: Int,
    val ephemeralCount: Int,
    val onIncrement: () -> Unit,
  ) : CircuitUiState

  @Test
  fun `recreateScreen preserves rememberRetained while resetting plain remember and restarting LaunchedEffect`() {
    class Env {
      var recreated = false
      var effectRuns = 0
    }

    val result = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<FormState> {
        @Composable
        override fun present(): FormState {
          var retained by rememberRetained { mutableIntStateOf(0) }
          var ephemeral by remember { mutableIntStateOf(0) }
          LaunchedEffect(Unit) { env.effectRuns++ }
          return FormState(retained, ephemeral) {
            retained++
            ephemeral++
          }
        }
      }
    }
      .action("Increment") { _, s -> s.onIncrement() }
      .recreateScreen { it.recreated = true }
      .invariant("retained count never drops below ephemeral count") { _, s ->
        assertTrue(s.retainedCount >= s.ephemeralCount)
      }
      .cover("retained survived recreation while ephemeral reset") { env, s ->
        env.recreated && s.retainedCount == 1 && s.ephemeralCount == 0 && env.effectRuns == 2
      }
      .build()
      .check()
      .assertPassed()

    assertEquals(2, result.completeOrderings)
  }

  private data class SubmitState(
    val inFlight: Boolean,
    val onSubmit: () -> Unit,
  ) : CircuitUiState

  @Test
  fun `recreateScreen catches double-submit bug when inFlight uses remember instead of rememberRetained`() {
    class Env {
      var submits = 0
      val call = DeferredCall<String, Unit>()
    }

    fun buildChecker(useRetained: Boolean) = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<SubmitState> {
        @Composable
        override fun present(): SubmitState {
          var inFlight by if (useRetained) {
            rememberRetained { mutableStateOf(false) }
          } else {
            remember { mutableStateOf(false) }
          }
          val scope = rememberCoroutineScope()
          return SubmitState(inFlight) {
            if (!inFlight) {
              inFlight = true
              env.submits++
              scope.launch {
                env.call.await()
                inFlight = false
              }
            }
          }
        }
      }
    }
      .action("Tap", repeat = 2) { _, s -> s.onSubmit() }
      .recreateScreen()
      .invariant("at most one submit starts while request is in flight") { env, _ ->
        assertTrue(env.submits <= 1, "expected <=1 submit, got ${env.submits}")
      }
      .build()

    val broken = buildChecker(useRetained = false).check()
    val violated = assertIs<ExplorationResult.Violated<SubmitState>>(broken)
    assertEquals(listOf("Tap#1", "RecreateScreen", "Tap#2"), violated.failure.trace)

    buildChecker(useRetained = true).check().assertPassed()
  }

  @Test
  fun `recreateScreen after leaveScreen does not resurrect a permanently left screen`() {
    class Env {
      var mounts = 0
      var left = false
      var mountsAfterLeave = 0
    }

    CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<SubmitState> {
        @Composable
        override fun present(): SubmitState {
          LaunchedEffect(Unit) {
            env.mounts++
            if (env.left) env.mountsAfterLeave++
          }
          return SubmitState(false) {}
        }
      }
    }
      .leaveScreen { it.left = true }
      .recreateScreen()
      .invariant("never remounts after permanently leaving") { env, _ ->
        assertEquals(0, env.mountsAfterLeave)
      }
      .cover("remounted when RecreateScreen ran before LeaveScreen") { env, _ -> env.mounts == 2 }
      .build()
      .check()
      .assertPassed()
  }

  private val localTenant = compositionLocalOf { "default" }

  @Test
  fun `provideLocals supplies custom CompositionLocals across mount and recreateScreen`() {
    class Env {
      val tenant = "acme"
      var providerCalls = 0
      val seen = mutableListOf<String>()
    }

    CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<SubmitState> {
        @Composable
        override fun present(): SubmitState {
          val tenant = localTenant.current
          LaunchedEffect(tenant) { env.seen += tenant }
          return SubmitState(tenant == "acme") {}
        }
      }
    }
      .provideLocals {
        it.providerCalls++
        listOf(localTenant provides it.tenant)
      }
      .recreateScreen()
      .invariant("presenter sees provided CompositionLocal and provider runs once per run") { env, s ->
        assertTrue(s.inFlight)
        assertEquals(1, env.providerCalls)
      }
      .cover("saw tenant across recreation") { env, _ -> env.seen == listOf("acme", "acme") }
      .build()
      .check()
      .assertPassed()
  }

  private data class LifecycleState(
    val saved: String,
    val retained: Int,
    val plain: Int,
    val setSaved: (String) -> Unit,
    val bumpAll: () -> Unit,
  ) : CircuitUiState

  @Test
  fun `recreateScreen keeps both rememberSaveable and rememberRetained while processDeath keeps only rememberSaveable`() {
    class Env {
      var edited = false
      var recreated = false
      var killed = false
      var stateAtRecreate: LifecycleState? = null
      var stateAtProcessDeath: LifecycleState? = null
    }

    CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<LifecycleState> {
        @Composable
        override fun present(): LifecycleState {
          var saved by rememberSaveable { mutableStateOf("init") }
          var retained by rememberRetained { mutableIntStateOf(0) }
          var plain by remember { mutableIntStateOf(0) }
          return LifecycleState(
            saved = saved,
            retained = retained,
            plain = plain,
            setSaved = { saved = it },
            bumpAll = {
              retained++
              plain++
            },
          )
        }
      }
    }
      .action("edit", enabledWhen = { env, _ -> !env.edited }) { env, state ->
        env.edited = true
        state.setSaved("typed")
        state.bumpAll()
      }
      .recreateScreen(
        label = "rotate",
        enabledWhen = { env, _ -> env.edited && !env.recreated && !env.killed },
        onRecreate = { env, state ->
          env.recreated = true
          env.stateAtRecreate = state
        },
      )
      .processDeath(
        label = "kill",
        enabledWhen = { env, _ -> env.edited && !env.killed },
        onProcessDeath = { env, state ->
          env.killed = true
          env.stateAtProcessDeath = state
        },
      )
      .invariant("rememberSaveable survives both recreateScreen and processDeath") { env, s ->
        if (env.edited) assertEquals("typed", s.saved)
      }
      .invariant("rememberRetained survives recreateScreen but resets on processDeath") { env, s ->
        if (env.recreated && !env.killed) {
          assertEquals(1, s.retained)
          assertEquals(0, s.plain)
          assertEquals("typed", env.stateAtRecreate?.saved)
          assertEquals(1, env.stateAtRecreate?.plain)
        }
        if (env.killed) {
          assertEquals(0, s.retained)
          assertEquals(0, s.plain)
          assertEquals("typed", env.stateAtProcessDeath?.saved)
        }
      }
      .cover("rotated then process-killed") { env, s ->
        env.recreated && env.killed && s.saved == "typed" && s.retained == 0
      }
      .build()
      .check()
      .assertPassed()
  }

  @Test
  fun `processDeath after leaveScreen is ignored`() {
    class Env {
      var mounts = 0
      var left = false
      var mountsAfterLeave = 0
    }

    CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<SubmitState> {
        @Composable
        override fun present(): SubmitState {
          LaunchedEffect(Unit) {
            env.mounts++
            if (env.left) env.mountsAfterLeave++
          }
          return SubmitState(false) {}
        }
      }
    }
      .leaveScreen { it.left = true }
      .processDeath()
      .requireAllActionsFired()
      .invariant("never remounts after permanently leaving") { env, _ ->
        assertEquals(0, env.mountsAfterLeave)
      }
      .cover("remounted when ProcessDeath ran before LeaveScreen") { env, _ -> env.mounts == 2 }
      .build()
      .check()
      .assertPassed()
  }

  @Test
  fun `provideLocals rejects overriding managed retained or saveable state registries`() {
    val result = CircuitModelChecker.forPresenter({ Unit }) {
      object : Presenter<SubmitState> {
        @Composable
        override fun present(): SubmitState = SubmitState(false) {}
      }
    }
      .provideLocals {
        listOf(
          androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides
            androidx.compose.runtime.saveable.SaveableStateRegistry(null) { true },
        )
      }
      .build()
      .check()

    assertIs<ExplorationResult.Violated<SubmitState>>(result)
    assertIs<IllegalArgumentException>(result.failure.cause)
  }
}
