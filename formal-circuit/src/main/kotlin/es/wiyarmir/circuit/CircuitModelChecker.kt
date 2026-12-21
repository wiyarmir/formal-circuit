package es.wiyarmir.circuit

import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.TimeoutCancellationException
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
public class Action<Env, S : CircuitUiState> internal constructor(
  /** Human-readable name shown in counterexample traces and passed to `replay`. */
  public val label: String,
  /** The step body executed against the fresh [Env] and latest [CircuitUiState]. */
  public val run: suspend (env: Env, state: S) -> Unit,
  internal val leavesScreen: Boolean = false,
) {
  /** Creates a user-declared action with [label] and [run]. */
  public constructor(
    label: String,
    run: suspend (env: Env, state: S) -> Unit,
  ) : this(label, run, leavesScreen = false)
}

/**
 * A property violation discovered during exploration.
 *
 * @property trace Shortest action sequence found that breaks [property].
 * @property property Name of the invariant, eventuality, or runtime check that failed.
 * @property lastState The state at which the violation occurred, or `null` if none was emitted yet.
 * @property cause Underlying exception or [PropertyViolation].
 */
public class Failure<S>(
  public val trace: List<String>,
  public val property: String,
  public val lastState: S?,
  public val cause: Throwable,
) {
  /** Formats a one-line JUnit test body that replays [trace]. */
  public fun replayTest(checkerExpr: String = "checker"): String =
    "@Test fun replay() = $checkerExpr.replay(${trace.joinToString { "\"$it\"" }})"

  override fun toString(): String =
    "'$property' violated after ${trace.ifEmpty { listOf("<start>") }.joinToString(" → ")}: " +
      "${((cause as? PropertyViolation)?.cause ?: cause).message}\nlast state: $lastState\n${replayTest()}"
}

/**
 * Summary of a bounded exploration run.
 *
 * A `null` [failure] means no ordering of the declared actions broke a property under the checker's FIFO
 * dispatcher; it proves nothing beyond that bound.
 *
 * @property runs Total prefix and full runs executed.
 * @property completeOrderings Number of full-length action permutations that completed without violation.
 * @property statesSeen Total states emitted across all runs.
 * @property durationMs Wall-clock time spent in milliseconds.
 * @property failure The shortest failing trace found, or `null` if all explored runs passed.
 * @property prunedBranches Number of prefix branches pruned because an earlier prefix with the same
 *   executed action set reached an equal state fingerprint.
 * @property truncated `true` if exploration stopped early because `maxRuns` was reached before all
 *   prefixes were explored.
 */
public class ExplorationResult<S>(
  public val runs: Int,
  public val completeOrderings: Int,
  public val statesSeen: Int,
  public val durationMs: Long,
  public val failure: Failure<S>?,
  public val prunedBranches: Int = 0,
  public val truncated: Boolean = false,
) {
  /** Binary-compatible constructor for callers compiled against 0.1.0. */
  public constructor(
    runs: Int,
    completeOrderings: Int,
    statesSeen: Int,
    durationMs: Long,
    failure: Failure<S>?,
    prunedBranches: Int = 0,
  ) : this(runs, completeOrderings, statesSeen, durationMs, failure, prunedBranches, truncated = false)

  /**
   * Throws an [AssertionError] with the formatted counterexample if [failure] is non-null, or if
   * exploration was [truncated] before finishing all orderings. Returns `this` on a complete pass.
   */
  public fun assertPassed(): ExplorationResult<S> {
    failure?.let { throw AssertionError(it.toString(), it.cause) }
    if (truncated) {
      throw AssertionError(
        "Exploration stopped early after $runs runs (maxRuns reached) before finishing all orderings",
      )
    }
    return this
  }
}

/**
 * Thrown when a declared invariant, eventuality, or settling check fails.
 *
 * @property property Name of the property that failed.
 */
public class PropertyViolation(
  public val property: String,
  cause: Throwable,
) : AssertionError("'$property' violated: ${cause.message}", cause)

/**
 * Bounded model checker for real Slack Circuit presenters.
 *
 * Runs the presenter under Molecule (`RecompositionMode.Immediate`) on a single-threaded stepped dispatcher,
 * explores every ordering of declared actions breadth-first, and checks invariants on each emitted state and
 * after every step. Each run builds a fresh [Env] and [Presenter], so runs share nothing.
 */
public class CircuitModelChecker<Env, S : CircuitUiState> private constructor(
  private val env: () -> Env,
  private val presenter: (Env) -> Presenter<S>,
  private val actions: List<Action<Env, S>>,
  private val invariants: List<Pair<String, (Env, S) -> Unit>>,
  private val eventually: List<Pair<String, (Env, List<S>) -> Unit>>,
  private val timeout: Duration,
  private val fingerprint: ((Env, S?) -> Any?)?,
  private val maxRuns: Int?,
) {
  /** Builder for [CircuitModelChecker]. */
  public class Builder<Env, S : CircuitUiState>(
    private val env: () -> Env,
    private val presenter: (Env) -> Presenter<S>,
  ) {
    private val actions = mutableListOf<Action<Env, S>>()
    private val invariants = mutableListOf<Pair<String, (Env, S) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env, List<S>) -> Unit>>()
    private var timeout = 10.seconds
    private var fingerprint: ((Env, S?) -> Any?)? = null
    private var maxRuns: Int? = null

    /** Registers a step to include in every explored ordering. Labels must be unique. */
    public fun action(label: String, run: suspend (env: Env, state: S) -> Unit): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, run)
    }

    /**
     * Registers [repeat] copies of the same step (`label` when `repeat == 1`, or `"$label#1"` ..
     * `"$label#$repeat"` when `repeat > 1`). Useful for double-taps and retries.
     */
    public fun action(label: String, repeat: Int, run: suspend (env: Env, state: S) -> Unit): Builder<Env, S> = apply {
      require(repeat >= 1) { "repeat must be at least 1" }
      val labels = if (repeat == 1) listOf(label) else (1..repeat).map { "$label#$it" }
      labels.forEach { l -> require(actions.none { it.label == l }) { "duplicate action label $l" } }
      labels.forEach { l -> actions += Action(l, run) }
    }

    /** Registers a safety invariant checked on every emitted state and after every action. */
    public fun invariant(name: String, check: (env: Env, state: S) -> Unit): Builder<Env, S> = apply {
      invariants += name to check
    }

    /** Registers an end-of-run property checked once all actions have run and the presenter has settled. */
    public fun eventually(name: String, check: (env: Env, history: List<S>) -> Unit): Builder<Env, S> = apply {
      eventually += name to check
    }

    /** Adds an action that disposes the presenter, as navigating away does. Later actions still run. */
    public fun leaveScreen(label: String = "LeaveScreen"): Builder<Env, S> =
      leaveScreen(label) { }

    /**
     * Adds an action that requests cancellation of the presenter (as navigating away does), then
     * invokes [onLeave] on the per-run [Env] before settling. Later actions still run and can observe
     * state set in [onLeave].
     */
    public fun leaveScreen(label: String = "LeaveScreen", onLeave: (env: Env) -> Unit): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, { e, _ -> onLeave(e) }, leavesScreen = true)
    }

    /**
     * Supplies a structural state fingerprint (immutable value without lambdas) used to prune prefix
     * branches that executed the same action set and reached an equivalent `(Env, State)`.
     *
     * Must capture all observable state relevant to future actions and invariants. Cannot be combined
     * with history-based [eventually] checks.
     */
    public fun fingerprint(compute: (env: Env, state: S?) -> Any?): Builder<Env, S> = apply {
      fingerprint = compute
    }

    /** Sets the per-action timeout. Defaults to 10 seconds. */
    public fun timeout(duration: Duration): Builder<Env, S> = apply { timeout = duration }

    /**
     * Caps total prefix and full runs executed by [check]. When hit, [check] returns an
     * [ExplorationResult] with [ExplorationResult.truncated] set to `true` (never a silent pass).
     */
    public fun maxRuns(limit: Int): Builder<Env, S> = apply {
      require(limit > 0) { "maxRuns must be positive" }
      maxRuns = limit
    }

    /** Builds an immutable [CircuitModelChecker]. */
    public fun build(): CircuitModelChecker<Env, S> {
      require(fingerprint == null || eventually.isEmpty()) {
        "fingerprint pruning cannot be combined with history-based eventually checks"
      }
      return CircuitModelChecker(
        env = env,
        presenter = presenter,
        actions = actions.toList(),
        invariants = invariants.toList(),
        eventually = eventually.toList(),
        timeout = timeout,
        fingerprint = fingerprint,
        maxRuns = maxRuns,
      )
    }
  }

  /**
   * Explores action prefixes breadth-first: every k-length ordering runs before any (k+1)-length one, so
   * the first failure has the fewest actions. Total runs are at most the sum of n!/(n-k)!, about e·n!.
   */
  public fun check(): ExplorationResult<S> = exploreBreadthFirst(
    n = actions.size,
    deduplicate = fingerprint != null,
    maxRuns = maxRuns,
  ) { prefix, full ->
    val outcome = run(prefix.map { actions[it] }, checkEventually = full)
    PrefixOutcome(outcome.history.size, outcome.failure, outcome.fingerprint)
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  public fun replay(vararg labels: String) {
    require(labels.toSet().size == labels.size) { "duplicate action label in replay" }
    val steps = labels.map { l -> actions.single { it.label == l } }
    run(steps, checkEventually = steps.size == actions.size).failure?.let { throw it.cause }
  }

  private class Outcome<S : CircuitUiState>(
    val history: List<S>,
    val failure: Failure<S>?,
    val fingerprint: Any?,
  )

  private fun run(steps: List<Action<Env, S>>, checkEventually: Boolean): Outcome<S> {
    val history = mutableListOf<S>()
    val trace = mutableListOf<String>()
    var failure: Failure<S>? = null
    var failedState: S? = null // the state an emission-time invariant rejected
    var fp: Any? = null
    fun fail(t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "presenter runs without error"
      failure = Failure(trace.toList(), property, failedState ?: history.lastOrNull(), t)
    }
    val dispatcher = StepDispatcher()
    // The presenter and everything it launches run on [dispatcher], one task at a time, on this thread.
    var violation: Throwable? = null
    val screen = Job()
    val scope = CoroutineScope(
      dispatcher + screen + CoroutineExceptionHandler { _, t -> if (violation == null) violation = t },
    )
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
        if (step.leavesScreen) screen.cancel()
        runAction(step, e, state)
        settleAndCheck()
      }
      if (checkEventually) eventually.forEach { (name, c) -> guard(name) { c(e, history) } }
      fp = fingerprint?.invoke(e, history.lastOrNull())
    } catch (t: Throwable) {
      fail(t)
    } finally {
      screen.cancel()
      dispatcher.drain()
      if (failure == null) violation?.let(::fail)
    }
    return Outcome(history, failure, fp)
  }

  /** Presenter work only runs between actions, so an action that waits on the presenter can only time out. */
  private fun runAction(step: Action<Env, S>, env: Env, state: S) = try {
    runBlocking { withTimeout(timeout) { step.run(env, state) } }
  } catch (t: TimeoutCancellationException) {
    throw PropertyViolation("action '${step.label}' completes without waiting on the presenter", t)
  }

  public companion object {
    /** Starts building a checker for a Circuit [Presenter] paired with a fresh per-run [Env]. */
    public fun <Env, S : CircuitUiState> forPresenter(
      env: () -> Env,
      presenter: (Env) -> Presenter<S>,
    ): Builder<Env, S> = Builder(env, presenter)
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
