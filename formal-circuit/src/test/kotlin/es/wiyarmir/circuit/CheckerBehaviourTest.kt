package es.wiyarmir.circuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import com.slack.circuit.runtime.screen.Screen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class CheckerBehaviourTest {
  data class Count(val n: Int, val sink: () -> Unit = {}) : CircuitUiState

  private sealed interface ActionState : CircuitUiState {
    data object Loading : ActionState
    data class Ready(val amount: Int) : ActionState
  }

  private data object Destination : Screen

  class Env {
    val go = CompletableDeferred<Unit>()
    var effect = 0
  }

  /** A tap emits 1 with the side effect set; an effect keyed on 1 then clears it and emits 2. */
  class Counter(private val env: Env) : Presenter<Count> {
    @Composable
    override fun present(): Count {
      var n by remember { mutableIntStateOf(0) }
      LaunchedEffect(n) {
        if (n == 1) {
          env.effect = 0
          n = 2
        }
      }
      return Count(n) {
        env.effect = 1
        n = 1
      }
    }
  }

  @Test
  fun `invariants see each state with Env as it was at emission`() {
    val result = CircuitModelChecker.forPresenter(::Env, ::Counter)
      .action("Tap") { _, s -> s.sink() }
      .invariant("effect only while counting") { env, s -> check(s.n != 1 || env.effect == 1) }
      .eventually("saw the middle state") { _, history ->
        assertEquals(listOf(0, 1, 2), history.map { it.n }.distinct())
      }
      .build().check()
    result.assertPassed()
  }

  @Test
  fun `a crash in a presenter coroutine fails the run`() {
    val result = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          LaunchedEffect(Unit) { env.go.await(); error("boom") }
          return Count(0)
        }
      }
    }
      .action("Go") { env, _ -> env.go.complete(Unit) }
      .build().check()
    val failure = assertIs<ExplorationResult.Violated<*>>(result).failure
    assertEquals(listOf("Go"), failure.trace)
    assertTrue(generateSequence(failure.cause) { it.cause }.any { it.message == "boom" }, failure.toString())
  }

  @Test
  fun `a presenter that never goes idle fails instead of hanging`() {
    val result = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          LaunchedEffect(Unit) { while (true) yield() }
          return Count(0)
        }
      }
    }
      .build().check()
    assertEquals("settles", assertIs<ExplorationResult.Violated<*>>(result).failure.property)
  }

  @Test
  fun `presenter delays never fire`() {
    val result = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          var n by remember { mutableIntStateOf(0) }
          LaunchedEffect(Unit) { delay(1); n = 1 }
          return Count(n)
        }
      }
    }
      .action("Wait") { _, _ -> Thread.sleep(50) }
      .invariant("still 0") { _, s -> assertEquals(0, s.n) }
      .build().check()
    result.assertPassed()
  }

  @Test
  fun `repeated actions expand with numbered labels and catch double-tap`() {
    class TapEnv {
      var taps = 0
    }
    val checker = SuspendModelChecker.forCode { TapEnv() }
      .action("Tap", repeat = 2) { it.taps++ }
      .invariant("at most one tap") { assertTrue(it.taps <= 1) }
      .build()
    val result = checker.check()
    val failure = assertIs<ExplorationResult.Violated<*>>(result).failure
    assertEquals(listOf("Tap#1", "Tap#2"), failure.trace)
    assertFailsWith<AssertionError> { result.assertPassed() }
  }

  @Test
  fun `actionOnState filters by subtype and typed guard and honors maxFirings`() {
    class TapEnv {
      var ready by mutableStateOf(false)
      var unlocked = false
      val taps = RecordingEventSink<Int>()
    }

    fun checker(maxFirings: Int) = CircuitModelChecker.forPresenter(::TapEnv) { env ->
      object : Presenter<ActionState> {
        @Composable
        override fun present(): ActionState = if (env.ready) ActionState.Ready(42) else ActionState.Loading
      }
    }
      .action("Load") { env, _ -> env.ready = true }
      .action("Unlock", enabledWhen = { _, state -> state is ActionState.Ready }) { env, _ -> env.unlocked = true }
      .actionOnState<ActionState.Ready>(
        "Tap",
        maxFirings,
        enabledWhen = { env, state -> env.unlocked && state.amount > 0 },
      ) { env, state -> env.taps(state.amount) }
      .invariant("one unlocked tap") { env, _ ->
        if (env.taps.events.isNotEmpty()) {
          assertTrue(env.unlocked)
          assertEquals(listOf(42), env.taps.events)
        }
      }
      .requireAllActionsFired()
      .build()

    val singleTap = checker(maxFirings = 1)
    assertEquals(mapOf("Load" to 1, "Unlock" to 1, "Tap" to 1), singleTap.check().assertPassed().actionCounts)
    assertFailsWith<IllegalArgumentException> { singleTap.replay("Tap") }

    val failure = assertIs<ExplorationResult.Violated<*>>(checker(maxFirings = 2).check()).failure
    assertEquals("one unlocked tap", failure.property)
    assertEquals(listOf("Load", "Unlock", "Tap#1", "Tap#2"), failure.trace)
  }

  @Test
  fun `maxRuns truncates exploration and assertPassed rejects truncation`() {
    val result = SuspendModelChecker.forCode { Unit }
      .action("Step", repeat = 4) { }
      .maxRuns(5)
      .build()
      .check()
    assertIs<ExplorationResult.Truncated<Unit>>(result)
    assertEquals(5, result.runs)
    assertFailsWith<AssertionError> { result.assertPassed() }
  }

  @Test
  fun `repeat and maxRuns reject non-positive values and keep duplicate checks atomic`() {
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }.action("Tap", repeat = 0) { }
    }
    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { Unit }.maxRuns(0)
    }

    // repeat == 1 uses exact label; clashing repeat leaves builder unmodified
    val builder = SuspendModelChecker.forCode { Unit }.action("Tap#2", repeat = 1) { }
    assertFailsWith<IllegalArgumentException> { builder.action("Tap", repeat = 3) { } }
    // Tap#1 was not partially registered
    builder.action("Tap#1") { }
    builder.build().check().assertPassed()

    // CircuitModelChecker.maxRuns truncates cleanly
    val circuitTruncated = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0)
      }
    }
      .action("Step", repeat = 4) { _, _ -> }
      .maxRuns(3)
      .build()
      .check()
    assertIs<ExplorationResult.Truncated<Count>>(circuitTruncated)
    assertEquals(3, circuitTruncated.runs)
    assertFailsWith<AssertionError> { circuitTruncated.assertPassed() }
  }

  @Test
  fun `leaveScreen onLeave callback runs when leaving so later actions and eventually can observe it`() {
    class LeaveEnv {
      var left = false
      var actionAfterLeave = false
    }
    var sawActionAfterLeave = false
    val result = CircuitModelChecker.forPresenter(::LeaveEnv) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0)
      }
    }
      .action("After") { env, _ -> if (env.left) env.actionAfterLeave = true }
      .leaveScreen { it.left = true }
      .eventually("tracks leave ordering") { env, _ ->
        assertTrue(env.left)
        if (env.actionAfterLeave) sawActionAfterLeave = true
      }
      .build()
      .check()
    result.assertPassed()
    assertTrue(sawActionAfterLeave)

    val failedLeave = CircuitModelChecker.forPresenter(::LeaveEnv) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0)
      }
    }
      .leaveScreen("Leave") { error("onLeave boom") }
      .build()
      .check()
    val failure = assertIs<ExplorationResult.Violated<*>>(failedLeave).failure
    assertEquals(listOf("Leave"), failure.trace)
  }

  @Test
  fun `assertNoNavigationAfterLeave allows earlier events but catches stale callbacks`() {
    class NavEnv {
      val navigator = RecordingNavigator(Destination)
      var left = false
    }

    fun checker(broken: Boolean) = CircuitModelChecker.forPresenter(::NavEnv) { env ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0) {
          if (!env.left || broken) env.navigator.pop()
        }
      }
    }
      .assertNoNavigationAfterLeave(NavEnv::navigator)
      .action("Tap") { _, state -> state.sink() }
      .leaveScreen { it.left = true }
      .requireAllActionsFired()
      .build()

    val safe = checker(broken = false)
    safe.check().assertPassed()
    assertEquals(
      listOf(emptyList(), listOf(NavEvent.Pop(null)), listOf(NavEvent.Pop(null))),
      safe.recordTrace("Tap", "LeaveScreen") { env, _ -> env.navigator.events.toList() },
    )

    val broken = checker(broken = true)
    val failure = assertIs<ExplorationResult.Violated<*>>(broken.check()).failure
    assertEquals("no navigation after leave", failure.property)
    assertEquals(listOf("LeaveScreen", "Tap"), failure.trace)
    assertEquals(failure.property, assertFailsWith<PropertyViolation> { broken.replay("LeaveScreen", "Tap") }.property)
  }

  @Test
  fun `assertNoNavigationAfterLeave observes cancellation on the leave step`() {
    val builder = CircuitModelChecker.forPresenter({ RecordingNavigator() }) { navigator ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          LaunchedEffect(Unit) {
            try {
              awaitCancellation()
            } finally {
              navigator.goTo(Destination)
            }
          }
          return Count(0)
        }
      }
    }.assertNoNavigationAfterLeave { it }
    assertFailsWith<IllegalArgumentException> { builder.build() }

    val failure = assertIs<ExplorationResult.Violated<*>>(builder.leaveScreen("Exit").build().check()).failure
    assertEquals("no navigation after leave", failure.property)
    assertEquals(listOf("Exit"), failure.trace)
  }

  @Test
  fun `assertNoNavigationAfterLeave checks all registered navigators and survives recreateScreen`() {
    class MultiNavEnv {
      val primary = RecordingNavigator(Destination)
      val secondary = RecordingNavigator(Destination)
    }

    val checker = CircuitModelChecker.forPresenter(::MultiNavEnv) { env ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0) { env.primary.pop() }
      }
    }
      .assertNoNavigationAfterLeave(MultiNavEnv::primary)
      .assertNoNavigationAfterLeave(MultiNavEnv::secondary)
      .action("Tap") { _, state -> state.sink() }
      .recreateScreen()
      .leaveScreen("LeaveA")
      .leaveScreen("LeaveB")
      .build()

    val failure = assertIs<ExplorationResult.Violated<*>>(checker.check()).failure
    assertEquals("no navigation after leave", failure.property)
    assertFailsWith<PropertyViolation> { checker.replay("RecreateScreen", "LeaveA", "Tap") }
  }

  @Test
  fun `enabledWhen skips disabled branches and cover rejects vacuous runs`() {
    class CallEnv {
      val call = DeferredCall<String, Int>()
      var result: Int? = null
    }
    val guarded = SuspendModelChecker.forCode { CallEnv() }
      .action("Start") { it.result = it.call.await().getOrNull() }
      .action("Reply", enabledWhen = { it.call.invocations > 0 }) { it.call.succeed(7) }
      .cover("received reply") { it.result == 7 }
      .build()
      .check()
      .assertPassed()
    assertEquals(3, guarded.runs)
    assertEquals(1, guarded.completeOrderings)

    val trace = SuspendModelChecker.forCode { CallEnv() }
      .action("Start") { it.result = it.call.await().getOrNull() }
      .action("Reply", enabledWhen = { it.call.invocations > 0 }) { it.call.succeed(7) }
      .build()
      .recordTrace("Start", "Reply") { it.result }
    assertEquals(listOf(null, null, 7), trace)

    val circuitTrace = CircuitModelChecker.forPresenter(::CallEnv) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          var n by remember { mutableIntStateOf(0) }
          LaunchedEffect(Unit) {
            delay(1.seconds)
            n = 1
          }
          return Count(n)
        }
      }
    }
      .advanceTime("1s", 1.seconds)
      .recreateScreen()
      .build()
      .recordTrace("1s", "RecreateScreen") { _, s -> s.n }
    assertEquals(listOf(0, 1, 0), circuitTrace)

    assertFailsWith<AssertionError> {
      SuspendModelChecker.forCode { CallEnv() }
        .action("Boom") { }
        .invariant("always fails") { assertTrue(false) }
        .build()
        .recordTrace("Boom") { it.result }
    }

    val uncovered = SuspendModelChecker.forCode { CallEnv() }
      .action("Reply", enabledWhen = { it.call.invocations > 0 }) { it.call.succeed(7) }
      .cover("received reply") { it.result == 7 }
      .build()
      .check()
    val u = assertIs<ExplorationResult.Uncovered<CallEnv>>(uncovered)
    assertEquals(listOf("received reply"), u.missingGoals)
    assertFailsWith<AssertionError> { uncovered.assertPassed() }
  }

  @Test
  fun `actionCounts and requireAllActionsFired catch dead enabledWhen guards`() {
    val passed = SuspendModelChecker.forCode { mutableListOf<String>() }
      .action("A", repeat = 2) { it += "A" }
      .action("B") { it += "B" }
      .requireAllActionsFired()
      .build()
      .check()
      .assertPassed()
    assertTrue((passed.actionCounts["A#1"] ?: 0) >= 1)
    assertTrue((passed.actionCounts["A#2"] ?: 0) >= 1)
    assertTrue((passed.actionCounts["B"] ?: 0) >= 1)

    val dead = SuspendModelChecker.forCode { mutableListOf<String>() }
      .action("Live") { it += "live" }
      .action("Dead", enabledWhen = { false }) { it += "dead" }
      .requireAllActionsFired()
      .build()
      .check()
    val uncovered = assertIs<ExplorationResult.Uncovered<MutableList<String>>>(dead)
    assertEquals(listOf("action never fired: Dead"), uncovered.missingGoals)

    val deadCircuit = CircuitModelChecker.forPresenter({ mutableListOf<String>() }) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(0)
      }
    }
      .action("Dead", enabledWhen = { _, _ -> false }) { _, _ -> }
      .requireAllActionsFired()
      .build()
      .check()
    val uncoveredCircuit = assertIs<ExplorationResult.Uncovered<Count>>(deadCircuit)
    assertEquals(listOf("action never fired: Dead"), uncoveredCircuit.missingGoals)
  }

  @Test
  fun `failOnPendingActions catches stranded driver jobs while ignoring envScope background jobs`() {
    class PendingEnv {
      val call = DeferredCall<String, Int>()
      var result = 0
    }
    val stranded = SuspendModelChecker.forCode { PendingEnv() }
      .action("WaitForever") { it.call.await() }
      .failOnPendingActions()
      .build()
      .check()
    val violated = assertIs<ExplorationResult.Violated<PendingEnv>>(stranded)
    assertEquals("no pending actions", violated.failure.property)
    assertTrue(violated.failure.toString().contains("WaitForever"))

    // Long-lived envScope job does not trigger failOnPendingActions once driver actions finish.
    SuspendModelChecker.forCode { scope ->
      val env = PendingEnv()
      scope.launch { env.call.await() }
      env
    }
      .action("Done") { it.result = 1 }
      .failOnPendingActions()
      .build()
      .check()
      .assertPassed()

    assertFailsWith<IllegalArgumentException> {
      SuspendModelChecker.forCode { PendingEnv() }
        .failOnPendingActions()
        .fingerprint { it.result }
        .build()
    }
  }

  @Test
  fun `setup runs suspending initialization before mount and initial invariants`() {
    class SeededEnv {
      var seeded = 0
      suspend fun seed() {
        kotlinx.coroutines.yield()
        seeded = 42
      }
    }

    val circuitPassed = CircuitModelChecker.forPresenter(::SeededEnv) { env ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count = Count(env.seeded) {}
      }
    }
      .setup { it.seed() }
      .invariant("mounted with seeded state") { _, s -> assertEquals(42, s.n) }
      .build()
      .check()
      .assertPassed()
    assertTrue(circuitPassed.statesSeen > 0)

    val suspendPassed = SuspendModelChecker.forCode { SeededEnv() }
      .setup { it.seed() }
      .action("Bump") { it.seeded++ }
      .invariant("seeded before first invariant") { assertTrue(it.seeded >= 42) }
      .build()
      .check()
      .assertPassed()
    assertTrue(suspendPassed.statesSeen > 0)
  }

  @Test
  fun `formatState customizes counterexample state and default truncates long states`() {
    class OpaqueEnv(var x: Int = 0)
    val violatedSuspend = SuspendModelChecker.forCode { OpaqueEnv() }
      .action("Fail") { it.x = 7 }
      .formatState { "OpaqueEnv(x=${it.x})" }
      .invariant("x < 5") { assertTrue(it.x < 5) }
      .build()
      .check()
    val suspendFailure = assertIs<ExplorationResult.Violated<OpaqueEnv>>(violatedSuspend)
    assertTrue(suspendFailure.statesSeen > 0)
    assertTrue(suspendFailure.failure.toString().contains("last state: OpaqueEnv(x=7)"))

    data class HugeState(val blob: String) : CircuitUiState
    val violatedHuge = CircuitModelChecker.forPresenter({ Unit }) {
      object : Presenter<HugeState> {
        @Composable
        override fun present(): HugeState = HugeState("x".repeat(800))
      }
    }
      .invariant("boom") { _, _ -> assertTrue(false) }
      .build()
      .check()
    val hugeFailure = assertIs<ExplorationResult.Violated<HugeState>>(violatedHuge)
    assertTrue(hugeFailure.failure.toString().contains("truncated; use formatState(...) to customize"))
  }

  @Test
  fun `continueOnViolation collects shortest failure per distinct violated property`() {
    class MultiEnv {
      var a = false
      var b = false
    }
    val res = SuspendModelChecker.forCode { MultiEnv() }
      .action("BreakA") { it.a = true }
      .action("BreakB") { it.b = true }
      .invariant("no A") { assertTrue(!it.a) }
      .invariant("no B") { assertTrue(!it.b) }
      .continueOnViolation()
      .build()
      .check()
    val violated = assertIs<ExplorationResult.Violated<MultiEnv>>(res)
    assertEquals(listOf("no A", "no B"), violated.allFailures.map { it.property })
    assertEquals(listOf("BreakA"), violated.allFailures[0].trace)
    assertEquals(listOf("BreakB"), violated.allFailures[1].trace)
    assertTrue(violated.toString().contains("[1/2]") && violated.toString().contains("[2/2]"))
  }
}
