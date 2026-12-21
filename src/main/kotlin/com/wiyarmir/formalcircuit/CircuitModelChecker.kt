package com.wiyarmir.formalcircuit

import androidx.compose.runtime.snapshots.Snapshot
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One step the checker may take. [run] gets the per-path environment and the latest state, and can emit
 * to a fake flow, complete a fake suspend call, or call the state's event sink.
 */
class Action<Env, S : CircuitUiState>(
  val label: String,
  val run: suspend (env: Env, state: S) -> Unit,
  internal val leavesScreen: Boolean = false,
)

class Failure<S : CircuitUiState>(
  /** Shortest action sequence found that breaks a property. */
  val trace: List<String>,
  val property: String,
  val lastState: S?,
  val cause: Throwable,
) {
  /** A JUnit test body that replays [trace]. */
  fun replayTest(checkerExpr: String = "checker"): String =
    "@Test fun replay() = $checkerExpr.replay(${trace.joinToString { "\"$it\"" }})"

  override fun toString() = "'$property' violated after ${trace.ifEmpty { listOf("<start>") }.joinToString(" → ")}: " +
    "${((cause as? PropertyViolation)?.cause ?: cause).message}\nlast state: $lastState\n${replayTest()}"
}

class ExplorationResult<S : CircuitUiState>(
  val runs: Int,
  val completeOrderings: Int,
  val statesSeen: Int,
  val durationMs: Long,
  val failure: Failure<S>?,
)

class PropertyViolation(val property: String, cause: Throwable) :
  AssertionError("'$property' violated: ${cause.message}", cause)

/**
 * Runs a real Circuit presenter under Molecule on a [StepDispatcher] and explores every ordering of
 * the given actions, checking invariants on every state and after every step.
 *
 * Each run builds a fresh environment and presenter, so runs share nothing.
 */
class CircuitModelChecker<Env, S : CircuitUiState> private constructor(
  private val env: () -> Env,
  private val presenter: (Env) -> Presenter<S>,
  private val actions: List<Action<Env, S>>,
  private val invariants: List<Pair<String, (Env, S) -> Unit>>,
  private val eventually: List<Pair<String, (Env, List<S>) -> Unit>>,
  private val timeout: Duration,
) {
  class Builder<Env, S : CircuitUiState>(
    private val env: () -> Env,
    private val presenter: (Env) -> Presenter<S>,
  ) {
    private val actions = mutableListOf<Action<Env, S>>()
    private val invariants = mutableListOf<Pair<String, (Env, S) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env, List<S>) -> Unit>>()
    private var timeout = 10.seconds

    fun action(label: String, run: suspend (env: Env, state: S) -> Unit) = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, run)
    }

    /** Checked on every emitted state and after every action (for side effects recorded in [Env]). */
    fun invariant(name: String, check: (env: Env, state: S) -> Unit) = apply { invariants += name to check }

    /** Checked once all actions have run and the presenter has settled (see [settle]). */
    fun eventually(name: String, check: (env: Env, history: List<S>) -> Unit) = apply { eventually += name to check }

    /** Adds an action that disposes the presenter, as navigating away does. Later actions still run. */
    fun leaveScreen(label: String = "LeaveScreen") = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, { _, _ -> }, leavesScreen = true)
    }

    fun timeout(duration: Duration) = apply { timeout = duration }

    fun build() = CircuitModelChecker(env, presenter, actions.toList(), invariants.toList(), eventually.toList(), timeout)
  }

  /**
   * Breadth-first over action prefixes: every k-length ordering is run before any (k+1)-length one, so
   * the first failure is a shortest one. Total runs are the sum of n!/(n-k)!, about e·n!.
   */
  fun check(): ExplorationResult<S> {
    val start = System.nanoTime()
    var runs = 0
    var complete = 0
    var states = 0
    var frontier = listOf(emptyList<Int>())
    for (k in 0..actions.size) {
      val next = mutableListOf<List<Int>>()
      for (prefix in frontier) {
        val outcome = run(prefix.map { actions[it] }, checkEventually = k == actions.size)
        runs++
        states += outcome.history.size
        outcome.failure?.let { return ExplorationResult(runs, complete, states, elapsed(start), it) }
        if (k == actions.size) complete++
        actions.indices.filterNot { it in prefix }.forEach { next += prefix + it }
      }
      frontier = next
    }
    return ExplorationResult(runs, complete, states, elapsed(start), null)
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  fun replay(vararg labels: String) {
    val steps = labels.map { l -> actions.single { it.label == l } }
    run(steps, checkEventually = steps.size == actions.size).failure?.let { throw it.cause }
  }

  private class Outcome<S : CircuitUiState>(val history: List<S>, val failure: Failure<S>?)

  private fun run(steps: List<Action<Env, S>>, checkEventually: Boolean): Outcome<S> {
    val history = mutableListOf<S>()
    val trace = mutableListOf<String>()
    var failure: Failure<S>? = null
    var failedState: S? = null // the state an emission-time invariant rejected
    fun fail(t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "presenter runs without error"
      failure = Failure(trace.toList(), property, failedState ?: history.lastOrNull(), t)
    }
    val dispatcher = StepDispatcher()
    // The presenter and everything it launches run on [dispatcher], one task at a time, on this thread.
    var violation: Throwable? = null
    val screen = Job()
    val scope = CoroutineScope(dispatcher + screen + CoroutineExceptionHandler { _, t -> if (violation == null) violation = t })
    try {
      val e = env()
      // States are checked as they are emitted, against Env as it is at that moment.
      fun checkAll(s: S) = invariants.forEach { (name, c) -> guard(name) { c(e, s) } }
      fun settleAndCheck() {
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        history.lastOrNull()?.let(::checkAll) // side effects may change Env without a new state
      }
      val p = presenter(e)
      scope.launchMolecule(RecompositionMode.Immediate, emitter = { s ->
        history += s
        if (violation == null) {
          violation = runCatching { checkAll(s) }.exceptionOrNull()
          if (violation != null) failedState = s
        }
      }) { p.present() }
      settleAndCheck()
      for (step in steps) {
        val state = history.lastOrNull() ?: error("presenter produced no state")
        trace += step.label
        if (step.leavesScreen) screen.cancel() else runAction(step, e, state)
        settleAndCheck()
      }
      if (checkEventually) eventually.forEach { (name, c) -> guard(name) { c(e, history) } }
    } catch (t: Throwable) {
      fail(t)
    } finally {
      screen.cancel()
      dispatcher.drain()
    }
    return Outcome(history, failure)
  }

  /**
   * Runs queued work until a round finds nothing to run, or a violation is recorded. Writes made outside
   * composition (event sinks, fakes) only reach the recomposer once applied, hence the loop. A presenter that
   * never goes idle fails as 'settles' instead of hanging.
   */
  private fun settle(dispatcher: StepDispatcher, violated: () -> Boolean) {
    repeat(MAX_SETTLE_ROUNDS) {
      Snapshot.sendApplyNotifications()
      var tasks = 0
      while (!violated() && dispatcher.runOne()) {
        if (++tasks == MAX_TASKS_PER_ROUND) {
          throw PropertyViolation("settles", IllegalStateException("over $MAX_TASKS_PER_ROUND tasks in one round"))
        }
      }
      if (tasks == 0 || violated()) return
    }
    throw PropertyViolation("settles", IllegalStateException("still busy after $MAX_SETTLE_ROUNDS rounds"))
  }

  /** Presenter work only runs between actions, so an action that waits on the presenter can only time out. */
  private fun runAction(step: Action<Env, S>, env: Env, state: S) = try {
    runBlocking { withTimeout(timeout) { step.run(env, state) } }
  } catch (t: TimeoutCancellationException) {
    throw PropertyViolation("action '${step.label}' completes without waiting on the presenter", t)
  }

  private inline fun guard(name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      throw PropertyViolation(name, t)
    }
  }

  private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000

  companion object {
    private const val MAX_SETTLE_ROUNDS = 100
    private const val MAX_TASKS_PER_ROUND = 10_000

    fun <Env, S : CircuitUiState> forPresenter(env: () -> Env, presenter: (Env) -> Presenter<S>) =
      Builder(env, presenter)
  }
}

/** Queues every dispatch; the checker runs them one by one. Work that leaves it (IO, real delays) is not controlled. */
@OptIn(InternalCoroutinesApi::class)
internal class StepDispatcher : CoroutineDispatcher(), Delay {
  private val queue = ConcurrentLinkedQueue<Runnable>()

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    queue.add(block)
  }

  // Time never advances: delayed work, withTimeout and debounce inside the presenter never fire.
  override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) = Unit

  override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle =
    NonDisposableHandle

  fun runOne(): Boolean = queue.poll()?.run()?.let { true } ?: false

  /** Lets cancelled coroutines finish unwinding; bounded so a busy presenter can't hang teardown. */
  fun drain() {
    repeat(MAX_DRAIN) { if (!runOne()) return }
  }

  private companion object {
    const val MAX_DRAIN = 10_000
  }
}
