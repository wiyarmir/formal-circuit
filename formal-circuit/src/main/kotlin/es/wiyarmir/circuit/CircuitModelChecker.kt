package es.wiyarmir.circuit

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import arrow.core.Either
import com.slack.circuit.retained.CanRetainChecker
import com.slack.circuit.retained.LocalRetainedStateRegistry
import com.slack.circuit.retained.RetainedStateRegistry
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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
  internal val enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
  internal val leavesScreen: Boolean = false,
  internal val recreatesScreen: Boolean = false,
  internal val simulatesProcessDeath: Boolean = false,
  internal val advanceTimeMs: Long? = null,
) {
  /** Creates a user-declared action with [label] and [run]. */
  public constructor(
    label: String,
    run: suspend (env: Env, state: S) -> Unit,
  ) : this(
    label,
    run,
    enabledWhen = { _, _ -> true },
    leavesScreen = false,
    recreatesScreen = false,
    simulatesProcessDeath = false,
    advanceTimeMs = null,
  )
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
  private val stateSummary: String? = null,
) {
  /** Binary-compatible constructor without a custom formatted state summary. */
  public constructor(
    trace: List<String>,
    property: String,
    lastState: S?,
    cause: Throwable,
  ) : this(trace, property, lastState, cause, stateSummary = null)

  /** Formats a one-line JUnit test body that replays [trace]. */
  public fun replayTest(checkerExpr: String = "checker"): String =
    "@Test fun replay() = $checkerExpr.replay(${trace.joinToString { "\"$it\"" }})"

  override fun toString(): String =
    "'$property' violated after ${trace.ifEmpty { listOf("<start>") }.joinToString(" → ")}: " +
      "${((cause as? PropertyViolation)?.cause ?: cause).message}\n" +
      "last state: ${stateSummary ?: formatDefaultState(lastState)}\n${replayTest()}"
}

private const val MAX_DEFAULT_STATE_CHARS = 500

internal fun formatDefaultState(state: Any?): String {
  val raw = state.toString()
  return if (raw.length <= MAX_DEFAULT_STATE_CHARS) {
    raw
  } else {
    raw.take(MAX_DEFAULT_STATE_CHARS) + "… (truncated; use formatState(...) to customize)"
  }
}

/**
 * Result of a bounded exploration run ([CircuitModelChecker] or [SuspendModelChecker]).
 *
 * A [Passed] result means every explored ordering of the declared actions satisfied all properties and
 * reached every declared coverage goal under the checker's single-threaded FIFO dispatcher; it proves
 * nothing beyond that bound.
 */
public sealed interface ExplorationResult<S> {
  /** Total prefix and full runs executed. */
  public val runs: Int

  /** Number of terminal action orderings that completed without violation. */
  public val completeOrderings: Int

  /** Total states emitted across all runs. */
  public val statesSeen: Int

  /** Wall-clock time spent in milliseconds. */
  public val durationMs: Long

  /**
   * Number of prefix branches pruned because an earlier prefix with the same executed action set
   * reached an equal state fingerprint.
   */
  public val prunedBranches: Int

  /** Non-passing exploration result ([Violated], [Truncated], or [Uncovered]). */
  public sealed interface Failed<S> : ExplorationResult<S>

  /** Converts this result into an Arrow [Either]: [Either.Right] on [Passed], [Either.Left] otherwise. */
  public fun toEither(): Either<Failed<S>, Passed<S>> = when (this) {
    is Passed -> Either.Right(this)
    is Failed -> Either.Left(this)
  }

  /**
   * Returns this result as [Passed], or throws an [AssertionError] with the formatted counterexample,
   * truncation notice, or list of unreached coverage goals.
   */
  public fun assertPassed(): Passed<S> = when (this) {
    is Passed -> this

    is Violated -> throw AssertionError(toString(), failure.cause)

    is Truncated -> throw AssertionError(
      "Exploration stopped early after $runs runs (maxRuns reached) before finishing all orderings",
    )

    is Uncovered -> throw AssertionError(
      "Required coverage goals were never reached across $runs runs: ${missingGoals.joinToString()}",
    )
  }

  /**
   * All explored orderings passed and every declared coverage goal was witnessed at least once.
   *
   * @property actionCounts Number of explored prefix steps where each declared action label fired
   *   (aggregated across repeated slots with the same label).
   */
  public class Passed<S>(
    override val runs: Int,
    override val completeOrderings: Int,
    override val statesSeen: Int,
    override val durationMs: Long,
    override val prunedBranches: Int = 0,
    public val actionCounts: Map<String, Int> = emptyMap(),
  ) : ExplorationResult<S> {
    public constructor(
      runs: Int,
      completeOrderings: Int,
      statesSeen: Int,
      durationMs: Long,
      prunedBranches: Int = 0,
    ) : this(runs, completeOrderings, statesSeen, durationMs, prunedBranches, emptyMap())
    override fun toString(): String =
      "Passed(runs=$runs, completeOrderings=$completeOrderings, statesSeen=$statesSeen, durationMs=$durationMs)"
  }

  /**
   * One or more properties were violated. [failure] is the first shortest failure; when
   * `continueOnViolation(...)` is enabled, [allFailures] contains the shortest failure per distinct
   * violated property.
   */
  public class Violated<S>(
    public val failure: Failure<S>,
    override val runs: Int,
    override val completeOrderings: Int,
    override val statesSeen: Int,
    override val durationMs: Long,
    override val prunedBranches: Int = 0,
    public val allFailures: List<Failure<S>> = listOf(failure),
  ) : Failed<S> {
    public constructor(
      failure: Failure<S>,
      runs: Int,
      completeOrderings: Int,
      statesSeen: Int,
      durationMs: Long,
      prunedBranches: Int = 0,
    ) : this(failure, runs, completeOrderings, statesSeen, durationMs, prunedBranches, listOf(failure))

    override fun toString(): String =
      if (allFailures.size <= 1) {
        failure.toString()
      } else {
        allFailures.mapIndexed { idx, f -> "[${idx + 1}/${allFailures.size}] $f" }.joinToString("\n\n")
      }
  }

  /** Exploration stopped early because `maxRuns` was hit before all prefixes were explored. */
  public class Truncated<S>(
    override val runs: Int,
    override val completeOrderings: Int,
    override val statesSeen: Int,
    override val durationMs: Long,
    override val prunedBranches: Int = 0,
  ) : Failed<S> {
    override fun toString(): String =
      "Truncated(runs=$runs, completeOrderings=$completeOrderings, statesSeen=$statesSeen, durationMs=$durationMs)"
  }

  /** No property failed, but one or more `.cover(...)` witness goals were never reached. */
  public class Uncovered<S>(
    public val missingGoals: List<String>,
    override val runs: Int,
    override val completeOrderings: Int,
    override val statesSeen: Int,
    override val durationMs: Long,
    override val prunedBranches: Int = 0,
  ) : Failed<S> {
    override fun toString(): String =
      "Uncovered(missingGoals=$missingGoals, runs=$runs, completeOrderings=$completeOrderings)"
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
  private val env: (CoroutineDispatcher) -> Env,
  private val presenter: (Env) -> Presenter<S>,
  private val actions: List<Action<Env, S>>,
  private val invariants: List<Pair<String, (Env, S) -> Unit>>,
  private val eventually: List<Pair<String, (Env, List<S>) -> Unit>>,
  private val coverageGoals: List<Pair<String, (Env, S) -> Boolean>>,
  private val refinements: List<Refinement<Env, S, *>>,
  private val localProviders: List<(Env) -> List<ProvidedValue<*>>>,
  private val setup: (suspend (Env) -> Unit)?,
  private val formatState: ((S) -> String)?,
  private val failOnPendingTimers: Boolean,
  private val noNavigationAfterLeave: List<(Env) -> RecordingNavigator>,
  private val requireAllActionsFired: Boolean,
  private val timeout: Duration,
  private val fingerprint: ((Env, S?) -> Any?)?,
  private val maxRuns: Int?,
  private val maxViolations: Int,
) {
  private class Refinement<Env, S, Abs>(
    val name: String,
    val spec: CoreModelChecker<Abs, *, *, *>,
    val project: (Env, S) -> Abs,
  ) {
    fun checkInitial(env: Env, state: S): Abs {
      val abs = project(env, state)
      if (abs != spec.initialState) {
        throw AssertionError("initial abstract state $abs does not match spec initial ${spec.initialState}")
      }
      return abs
    }

    fun checkStep(prev: Abs, env: Env, state: S): Abs {
      val next = project(env, state)
      if (!spec.allowsStep(prev, next)) {
        throw AssertionError("abstract transition $prev -> $next is not permitted by spec")
      }
      return next
    }
  }

  /** Builder for [CircuitModelChecker]. */
  @Suppress("TooManyFunctions")
  public class Builder<Env, S : CircuitUiState>(
    private val env: (CoroutineDispatcher) -> Env,
    private val presenter: (Env) -> Presenter<S>,
  ) {
    /** Creates a builder whose [env] factory does not need the checker's dispatcher. */
    public constructor(
      env: () -> Env,
      presenter: (Env) -> Presenter<S>,
    ) : this({ _ -> env() }, presenter)
    private val actions = mutableListOf<Action<Env, S>>()
    private val invariants = mutableListOf<Pair<String, (Env, S) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env, List<S>) -> Unit>>()
    private val coverageGoals = mutableListOf<Pair<String, (Env, S) -> Boolean>>()
    private val refinements = mutableListOf<Refinement<Env, S, *>>()
    private val localProviders = mutableListOf<(Env) -> List<ProvidedValue<*>>>()
    private var setup: (suspend (Env) -> Unit)? = null
    private var formatState: ((S) -> String)? = null
    private var failOnPendingTimers = false
    private val noNavigationAfterLeave = mutableListOf<(Env) -> RecordingNavigator>()
    private var requireAllActionsFired = false
    private var timeout = 10.seconds
    private var fingerprint: ((Env, S?) -> Any?)? = null
    private var maxRuns: Int? = null
    private var maxViolations: Int = 1

    /**
     * Registers a step to include in explored orderings. Labels must be unique.
     *
     * When [enabledWhen] returns `false` on the settled `(env, state)`, this action is not scheduled
     * as the next step from that prefix, avoiding unreachable runs and cutting factorial blowup.
     */
    public fun action(
      label: String,
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
      run: suspend (env: Env, state: S) -> Unit,
    ): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, run, enabledWhen = enabledWhen)
    }

    /**
     * Registers [repeat] copies of the same step (`label` when `repeat == 1`, or `"$label#1"` ..
     * `"$label#$repeat"` when `repeat > 1`). Useful for double-taps and retries.
     */
    public fun action(
      label: String,
      repeat: Int,
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
      run: suspend (env: Env, state: S) -> Unit,
    ): Builder<Env, S> = apply {
      require(repeat >= 1) { "repeat must be at least 1" }
      val labels = if (repeat == 1) listOf(label) else (1..repeat).map { "$label#$it" }
      labels.forEach { l -> require(actions.none { it.label == l }) { "duplicate action label $l" } }
      labels.forEach { l -> actions += Action(l, run, enabledWhen = enabledWhen) }
    }

    /**
     * Registers an action enabled only when the settled state is [SubState] and [enabledWhen] passes.
     * Both [enabledWhen] and [run] receive the typed state. [maxFirings] uses [action]'s repeat bounds
     * and numbered labels; an explicit replay of this action on the wrong subtype fails.
     */
    public inline fun <reified SubState : S> actionOnState(
      label: String,
      maxFirings: Int = 1,
      crossinline enabledWhen: (env: Env, state: SubState) -> Boolean = { _, _ -> true },
      crossinline run: suspend (env: Env, state: SubState) -> Unit,
    ): Builder<Env, S> = action(
      label,
      repeat = maxFirings,
      enabledWhen = { env, state -> state is SubState && enabledWhen(env, state) },
    ) { env, state ->
      require(state is SubState) { "action '$label' requires state ${SubState::class.simpleName}" }
      run(env, state)
    }

    /** Registers a safety invariant checked on every emitted state and after every action. */
    public fun invariant(name: String, check: (env: Env, state: S) -> Unit): Builder<Env, S> = apply {
      invariants += name to check
    }

    /** Registers an end-of-run property checked once a terminal ordering has settled. */
    public fun eventually(name: String, check: (env: Env, history: List<S>) -> Unit): Builder<Env, S> = apply {
      eventually += name to check
    }

    /**
     * Declares a reachability witness goal that must hold on at least one emitted or settled state across
     * the exploration. If never reached, [check] returns [ExplorationResult.Uncovered] (preventing vacuous passes).
     */
    public fun cover(name: String, predicate: (env: Env, state: S) -> Boolean): Builder<Env, S> = apply {
      require(coverageGoals.none { it.first == name }) { "duplicate coverage goal $name" }
      coverageGoals += name to predicate
    }

    /**
     * Adds an action that advances the checker's virtual clock by [duration], firing any scheduled
     * `delay` or `withTimeout` timers up to the new time in chronological order (settling between
     * deadlines). Without any `advanceTime` action, virtual time stays at `0` and delays never fire.
     */
    public fun advanceTime(
      label: String,
      duration: Duration,
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
    ): Builder<Env, S> = apply {
      require(!duration.isNegative()) { "duration must be non-negative" }
      require(duration.isFinite()) { "duration must be finite" }
      require(duration == duration.inWholeMilliseconds.milliseconds) {
        "advanceTime requires whole-millisecond precision (got $duration)"
      }
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(
        label = label,
        run = { _, _ -> },
        enabledWhen = enabledWhen,
        advanceTimeMs = duration.inWholeMilliseconds,
      )
    }

    /**
     * Adds an action that simulates a configuration change / screen recreation: saves both
     * `rememberRetained` state in the active [RetainedStateRegistry] and `rememberSaveable` state
     * in the active [SaveableStateRegistry], cancels the current presenter composition (resetting
     * plain `remember` state and cancelling `LaunchedEffect` / `rememberCoroutineScope`), runs
     * [onRecreate], and mounts a fresh presenter composition backed by the restored registries.
     * Has no effect if [leaveScreen] has already permanently left the screen.
     *
     * Note: on the JVM, [SaveableStateRegistry] accepts all values (`canBeSaved = { true }`)
     * without Android `Bundle`/`Parcelable` serialization checks.
     */
    public fun recreateScreen(
      label: String = "RecreateScreen",
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
      onRecreate: suspend (env: Env) -> Unit = {},
    ): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(
        label = label,
        run = { env, _ -> onRecreate(env) },
        enabledWhen = enabledWhen,
        recreatesScreen = true,
      )
    }

    /**
     * Overload of [recreateScreen] whose [onRecreate] callback also receives the latest emitted
     * [CircuitUiState] before recreation.
     */
    public fun recreateScreen(
      label: String = "RecreateScreen",
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
      onRecreate: suspend (env: Env, state: S) -> Unit,
    ): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(
        label = label,
        run = onRecreate,
        enabledWhen = enabledWhen,
        recreatesScreen = true,
      )
    }

    /**
     * Adds an action that simulates Android process death and restoration: saves `rememberSaveable`
     * state via the active [SaveableStateRegistry], drops all `rememberRetained` state (creating a
     * fresh empty [RetainedStateRegistry]), cancels the current presenter composition, runs
     * [onProcessDeath], and mounts a fresh presenter composition with the restored saved state.
     * Has no effect if [leaveScreen] has already permanently left the screen.
     */
    public fun processDeath(
      label: String = "ProcessDeath",
      enabledWhen: (env: Env, state: S) -> Boolean = { _, _ -> true },
      onProcessDeath: suspend (env: Env, state: S) -> Unit = { _, _ -> },
    ): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(
        label = label,
        run = onProcessDeath,
        enabledWhen = enabledWhen,
        simulatesProcessDeath = true,
      )
    }

    /**
     * Adds an action that requests cancellation of the presenter (as navigating away does), then
     * invokes [onLeave] on the per-run [Env] before settling. Later actions still run and can observe
     * state set in [onLeave].
     */
    public fun leaveScreen(
      label: String = "LeaveScreen",
      onLeave: (env: Env) -> Unit = {},
    ): Builder<Env, S> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += Action(label, { e, _ -> onLeave(e) }, leavesScreen = true)
    }

    /**
     * Checks that the per-run [navigator] records no new calls from the first [leaveScreen] action
     * onward, including cancellation and [leaveScreen]'s callback. Requires a [leaveScreen] action.
     */
    public fun assertNoNavigationAfterLeave(navigator: (Env) -> RecordingNavigator): Builder<Env, S> = apply {
      noNavigationAfterLeave += navigator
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

    /**
     * Checks TLA+-style stuttering refinement against a Level A [CoreModelChecker] specification:
     * the first emitted state must project to [spec]'s initial state, and every subsequent emitted
     * or settled state must either stutter (`prev == next`) or match an accepted single-step
     * transition of [spec].
     */
    public fun <Abs> refines(
      spec: CoreModelChecker<Abs, *, *, *>,
      name: String = "refines spec",
      project: (env: Env, state: S) -> Abs,
    ): Builder<Env, S> = apply {
      refinements += Refinement(name, spec, project)
    }

    /**
     * Provides extra Compose [ProvidedValue]s (such as `LocalLifecycleOwner` or app-specific
     * `CompositionLocal`s) to the presenter composition, computed per run from [Env] and preserved
     * across [recreateScreen].
     */
    public fun provideLocals(
      values: (env: Env) -> List<ProvidedValue<*>>,
    ): Builder<Env, S> = apply {
      localProviders += values
    }

    /**
     * Fails any complete ordering that finishes with an uncancelled `delay` or `withTimeout` still
     * pending on the virtual clock, catching forgotten [advanceTime] actions or leaked timers.
     * Cannot be combined with [fingerprint] pruning.
     */
    public fun failOnPendingTimers(): Builder<Env, S> = apply {
      failOnPendingTimers = true
    }

    /**
     * Returns [ExplorationResult.Uncovered] if any declared action label never fired across all
     * explored prefixes (catching dead `enabledWhen` guards).
     */
    public fun requireAllActionsFired(): Builder<Env, S> = apply {
      requireAllActionsFired = true
    }

    /** Sets the per-action timeout. Defaults to 10 seconds. */
    public fun timeout(duration: Duration): Builder<Env, S> = apply { timeout = duration }

    /**
     * Registers a suspending setup hook run once per trace on the checker's dispatcher before the
     * presenter is mounted (for seeding suspend repositories without `runBlocking`).
     */
    public fun setup(block: suspend (env: Env) -> Unit): Builder<Env, S> = apply {
      val prev = setup
      setup = if (prev == null) block else { env -> prev(env); block(env) }
    }

    /**
     * Customizes how [Failure.lastState] is formatted in counterexample messages (handy for large
     * presenter UI state models).
     */
    public fun formatState(format: (state: S) -> String): Builder<Env, S> = apply {
      formatState = format
    }

    /**
     * Continues exploring after a violation to collect the shortest failure per distinct violated
     * property (up to [maxViolations]), reported in [ExplorationResult.Violated.allFailures].
     */
    public fun continueOnViolation(maxViolations: Int = Int.MAX_VALUE): Builder<Env, S> = apply {
      require(maxViolations > 0) { "maxViolations must be positive" }
      this.maxViolations = maxViolations
    }

    /**
     * Caps total prefix and full runs executed by [check]. When hit with no violations recorded,
     * [check] returns [ExplorationResult.Truncated] (never a silent pass); if [continueOnViolation]
     * already collected violations before the cap, [check] returns [ExplorationResult.Violated].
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
      require(fingerprint == null || actions.none { it.advanceTimeMs != null }) {
        "fingerprint pruning cannot be combined with advanceTime actions"
      }
      require(fingerprint == null || !failOnPendingTimers) {
        "fingerprint pruning cannot be combined with failOnPendingTimers"
      }
      require(noNavigationAfterLeave.isEmpty() || actions.any { it.leavesScreen }) {
        "assertNoNavigationAfterLeave requires a leaveScreen action"
      }
      return CircuitModelChecker(
        env = env,
        presenter = presenter,
        actions = actions.toList(),
        invariants = invariants.toList(),
        eventually = eventually.toList(),
        coverageGoals = coverageGoals.toList(),
        refinements = refinements.toList(),
        localProviders = localProviders.toList(),
        setup = setup,
        formatState = formatState,
        failOnPendingTimers = failOnPendingTimers,
        noNavigationAfterLeave = noNavigationAfterLeave.toList(),
        requireAllActionsFired = requireAllActionsFired,
        timeout = timeout,
        fingerprint = fingerprint,
        maxRuns = maxRuns,
        maxViolations = maxViolations,
      )
    }
  }

  /**
   * Explores action prefixes breadth-first: every k-length ordering runs before any (k+1)-length one, so
   * the first failure has the fewest actions. Total runs are at most the sum of n!/(n-k)!, about e·n!.
   */
  public fun check(): ExplorationResult<S> {
    val covered = HashSet<String>()
    return exploreBreadthFirst(
      n = actions.size,
      deduplicate = fingerprint != null,
      maxRuns = maxRuns,
      maxViolations = maxViolations,
      actionLabels = actions.map { it.label },
      requireAllActionsFired = requireAllActionsFired,
      missingCoverage = { coverageGoals.map { it.first }.filter { it !in covered } },
    ) { prefix ->
      val outcome = run(prefix, covered)
      PrefixOutcome(
        statesSeen = outcome.history.size,
        failure = outcome.failure,
        fingerprint = outcome.fingerprint,
        enabledNext = outcome.enabledNext,
        terminal = outcome.enabledNext.isEmpty(),
        lastActionExecuted = outcome.lastStepExecuted,
      )
    }
  }

  private fun resolveLabels(labels: Array<out String>): List<Int> {
    require(labels.toSet().size == labels.size) { "duplicate action label in replay" }
    return labels.map { l ->
      val idx = actions.indexOfFirst { it.label == l }
      require(idx >= 0) { "unknown action $l" }
      idx
    }
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  public fun replay(vararg labels: String) {
    run(resolveLabels(labels), covered = null).failure?.let { throw it.cause }
  }

  /**
   * Replays [labels] in order, checks all invariants and refinements, and returns [observe]
   * evaluated at the initial settled state and after every step (including virtual-time deadline
   * batches). Throws the first violation if any check fails.
   */
  public fun <T> recordTrace(
    vararg labels: String,
    observe: (env: Env, state: S) -> T,
  ): List<T> {
    val observations = mutableListOf<T>()
    run(resolveLabels(labels), covered = null) { env, state ->
      observations += observe(env, state)
    }.failure?.let { throw it.cause }
    return observations.toList()
  }

  private class Outcome<S : CircuitUiState>(
    val history: List<S>,
    val failure: Failure<S>?,
    val fingerprint: Any?,
    val enabledNext: List<Int>,
    val lastStepExecuted: Boolean,
  )

  private fun run(
    prefix: List<Int>,
    covered: MutableSet<String>?,
    onSettled: ((Env, S) -> Unit)? = null,
  ): Outcome<S> {
    val steps = prefix.map { actions[it] }
    val history = mutableListOf<S>()
    val trace = mutableListOf<String>()
    var failure: Failure<S>? = null
    var failedState: S? = null // the state an emission-time invariant rejected
    var fp: Any? = null
    var enabledNext: List<Int> = emptyList()
    var lastStepExecuted = true
    fun fail(t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "presenter runs without error"
      val state = failedState ?: history.lastOrNull()
      val summary = state?.let { s -> formatState?.invoke(s) }
      failure = Failure(trace.toList(), property, state, t, summary)
    }
    val dispatcher = StepDispatcher()
    // The presenter and everything it launches run on [dispatcher], one task at a time, on this thread.
    var violation: Throwable? = null
    val exceptionHandler = CoroutineExceptionHandler { _, t -> if (violation == null) violation = t }
    var screen = Job()
    var scope = CoroutineScope(dispatcher + screen + exceptionHandler)
    var retaining = false
    var leftScreen = false
    var navigationAtLeave: List<Pair<RecordingNavigator, Int>> = emptyList()
    var retainedRegistry = RetainedStateRegistry(CanRetainChecker { retaining })
    var saveableRegistry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
    try {
      val e = env(dispatcher)
      setup?.let { setupFn ->
        val setupScope = CoroutineScope(dispatcher + Job() + exceptionHandler)
        val setupJob = setupScope.launch { setupFn(e) }
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        if (!setupJob.isCompleted || setupJob.isCancelled) {
          throw PropertyViolation("setup", IllegalStateException("setup did not complete normally"))
        }
      }

      val prevAbstract = arrayOfNulls<Any?>(refinements.size)
      var refinementsInitialized = false

      fun checkRefinements(s: S) {
        if (refinements.isEmpty()) return
        if (!refinementsInitialized) {
          refinements.forEachIndexed { idx, ref ->
            guard(ref.name) { prevAbstract[idx] = ref.checkInitial(e, s) }
          }
          refinementsInitialized = true
        } else {
          refinements.forEachIndexed { idx, ref ->
            @Suppress("UNCHECKED_CAST")
            val typed = ref as Refinement<Env, S, Any?>
            guard(ref.name) { prevAbstract[idx] = typed.checkStep(prevAbstract[idx], e, s) }
          }
        }
      }

      // States are checked as they are emitted, against Env as it is at that moment.
      fun checkAll(s: S) {
        invariants.forEach { (name, c) -> guard(name) { c(e, s) } }
        checkRefinements(s)
        if (covered != null) {
          for ((name, pred) in coverageGoals) {
            if (name !in covered && pred(e, s)) covered += name
          }
        }
      }

      fun settleAndCheck(record: Boolean = true) {
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        for ((navigator, eventCount) in navigationAtLeave) {
          navigator.events.getOrNull(eventCount)?.let { event ->
            throw PropertyViolation("no navigation after leave", AssertionError("recorded $event"))
          }
        }
        history.lastOrNull()?.let { s ->
          checkAll(s) // side effects may change Env without a new state
          if (record) onSettled?.invoke(e, s)
        }
      }

      val extraLocals = if (localProviders.isEmpty()) emptyList() else localProviders.flatMap { it(e) }
      require(
        extraLocals.none {
          it.compositionLocal === LocalRetainedStateRegistry || it.compositionLocal === LocalSaveableStateRegistry
        },
      ) {
        "LocalRetainedStateRegistry and LocalSaveableStateRegistry are managed by CircuitModelChecker " +
          "and cannot be overridden via provideLocals"
      }

      fun mountPresenter() {
        val p = presenter(e)
        val provided = Array<ProvidedValue<*>>(2 + extraLocals.size) { idx ->
          when (idx) {
            0 -> LocalRetainedStateRegistry provides retainedRegistry
            1 -> LocalSaveableStateRegistry provides saveableRegistry
            else -> extraLocals[idx - 2]
          }
        }
        scope.launchMolecule(RecompositionMode.Immediate, emitter = {}) {
          CompositionLocalProvider(*provided) {
            val s = p.present()
            history += s
            if (violation == null) {
              violation = runCatching { checkAll(s) }.exceptionOrNull()
              if (violation != null) failedState = s
            }
          }
        }
      }

      mountPresenter()
      settleAndCheck()
      for (step in steps) {
        val state = history.lastOrNull() ?: error("presenter produced no state")
        trace += step.label
        val deltaMs = step.advanceTimeMs
        var recordAfterStep = true
        when {
          deltaMs != null -> {
            val firedAtTarget = dispatcher.advanceTimeBy(deltaMs) { settleAndCheck(record = true) }
            recordAfterStep = !firedAtTarget
          }

          step.recreatesScreen -> {
            if (!leftScreen) {
              lastStepExecuted = true
              retaining = true
              val savedRetained = retainedRegistry.saveAll()
              val savedSaveable = saveableRegistry.performSave()
              screen.cancel()
              settle(dispatcher) { violation != null }
              violation?.let { throw it }
              retaining = false
              runAction(step, e, state)
              retainedRegistry = RetainedStateRegistry(CanRetainChecker { retaining }, values = savedRetained)
              saveableRegistry = SaveableStateRegistry(restoredValues = savedSaveable, canBeSaved = { true })
              screen = Job()
              scope = CoroutineScope(dispatcher + screen + exceptionHandler)
              mountPresenter()
              settleAndCheck(record = false)
              retainedRegistry.forgetUnclaimedValues()
            } else {
              lastStepExecuted = false
            }
          }

          step.simulatesProcessDeath -> {
            if (!leftScreen) {
              lastStepExecuted = true
              retaining = false
              val savedSaveable = saveableRegistry.performSave()
              screen.cancel()
              settle(dispatcher) { violation != null }
              violation?.let { throw it }
              runAction(step, e, state)
              retainedRegistry = RetainedStateRegistry(CanRetainChecker { retaining })
              saveableRegistry = SaveableStateRegistry(restoredValues = savedSaveable, canBeSaved = { true })
              screen = Job()
              scope = CoroutineScope(dispatcher + screen + exceptionHandler)
              mountPresenter()
              settleAndCheck(record = false)
            } else {
              lastStepExecuted = false
            }
          }

          else -> {
            lastStepExecuted = true
            if (step.leavesScreen) {
              if (!leftScreen) {
                navigationAtLeave = noNavigationAfterLeave.map { selector ->
                  val nav = selector(e)
                  nav to nav.events.size
                }
              }
              retaining = false
              leftScreen = true
              screen.cancel()
            }
            runAction(step, e, state)
          }
        }
        settleAndCheck(record = recordAfterStep)
      }
      val lastState = history.lastOrNull()
      enabledNext = if (lastState == null) {
        emptyList()
      } else {
        actions.indices.filter { idx -> idx !in prefix && actions[idx].enabledWhen(e, lastState) }
      }
      if (enabledNext.isEmpty()) {
        eventually.forEach { (name, c) -> guard(name) { c(e, history) } }
        if (failOnPendingTimers) {
          dispatcher.nextPendingTimerDelayMs()?.let { remainingMs ->
            throw PropertyViolation(
              "no pending timers",
              AssertionError("run ended with pending timer due in ${remainingMs}ms"),
            )
          }
        }
      }
      fp = fingerprint?.invoke(e, lastState)
    } catch (t: Throwable) {
      fail(t)
    } finally {
      screen.cancel()
      dispatcher.drain()
      if (failure == null) violation?.let(::fail)
    }
    return Outcome(history, failure, fp, enabledNext, lastStepExecuted)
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
    ): Builder<Env, S> = Builder({ _ -> env() }, presenter)

    /**
     * Starts building a checker for a Circuit [Presenter] whose [Env] receives the checker's
     * deterministic stepped [CoroutineDispatcher] (e.g. to pass as an injected IO dispatcher or
     * build a background `CoroutineScope` governed by [Builder.advanceTime]). Note: custom scopes
     * created from this dispatcher do not inherit the checker's `CoroutineExceptionHandler`.
     */
    public fun <Env, S : CircuitUiState> forPresenterWithDispatcher(
      env: (CoroutineDispatcher) -> Env,
      presenter: (Env) -> Presenter<S>,
    ): Builder<Env, S> = Builder(env, presenter)
  }
}

/**
 * Queues every dispatch and tracks a deterministic virtual clock for `delay` and `withTimeout`.
 * Work that leaves this dispatcher (IO, real threads) is not controlled.
 */
@OptIn(InternalCoroutinesApi::class)
internal class StepDispatcher : CoroutineDispatcher(), Delay {
  private class ScheduledTimer(
    val deadlineMs: Long,
    val seq: Long,
    val fire: () -> Unit,
  ) : Comparable<ScheduledTimer> {
    @Volatile
    var cancelled: Boolean = false
    override fun compareTo(other: ScheduledTimer): Int {
      val cmp = deadlineMs.compareTo(other.deadlineMs)
      return if (cmp != 0) cmp else seq.compareTo(other.seq)
    }
  }

  private val queue = ConcurrentLinkedQueue<Runnable>()
  private val timers = PriorityQueue<ScheduledTimer>()
  private var nowMs: Long = 0L
  private var nextSeq: Long = 0L

  override fun dispatch(context: CoroutineContext, block: Runnable) {
    queue.add(block)
  }

  private fun computeDeadlineOrNull(delayMs: Long): Long? {
    val clamped = delayMs.coerceAtLeast(0L)
    return if (Long.MAX_VALUE - nowMs < clamped) null else nowMs + clamped
  }

  override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
    if (timeMillis == Long.MAX_VALUE) return
    val deadline = computeDeadlineOrNull(timeMillis)
      ?: throw PropertyViolation(
        "virtual clock",
        IllegalStateException("virtual timer deadline overflow scheduling ${timeMillis}ms from ${nowMs}ms"),
      )
    val timer = ScheduledTimer(deadline, nextSeq++) {
      if (continuation.isActive) {
        with(continuation) { resumeUndispatched(Unit) }
      }
    }
    timers.add(timer)
    continuation.invokeOnCancellation { timer.cancelled = true }
  }

  override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
    if (timeMillis == Long.MAX_VALUE) return DisposableHandle {}
    val deadline = computeDeadlineOrNull(timeMillis)
      ?: throw PropertyViolation(
        "virtual clock",
        IllegalStateException("virtual timer deadline overflow scheduling ${timeMillis}ms from ${nowMs}ms"),
      )
    val timer = ScheduledTimer(deadline, nextSeq++) { block.run() }
    timers.add(timer)
    return DisposableHandle { timer.cancelled = true }
  }

  /**
   * Advances virtual time by [deltaMs], firing every uncancelled timer due at or before the target
   * timestamp in chronological order and invoking [settleStep] after each deadline batch.
   * Returns `true` iff a timer batch fired exactly at the target timestamp.
   */
  fun advanceTimeBy(deltaMs: Long, settleStep: () -> Unit): Boolean {
    val target = computeDeadlineOrNull(deltaMs)
      ?: throw IllegalStateException("virtual clock overflow advancing by ${deltaMs}ms from ${nowMs}ms")
    var ticks = 0
    var firedAtTarget = false
    while (true) {
      while (timers.peek()?.cancelled == true) timers.poll()
      val next = timers.peek()
      if (next == null || next.deadlineMs > target) break
      ticks++
      if (ticks > MAX_TIMER_TICKS) {
        throw PropertyViolation("settles", IllegalStateException("over $MAX_TIMER_TICKS timer ticks in advanceTime"))
      }
      val currentDeadline = next.deadlineMs
      nowMs = currentDeadline
      while (timers.peek()?.deadlineMs == currentDeadline) {
        val t = timers.poll()
        if (!t.cancelled) {
          queue.add(Runnable { if (!t.cancelled) t.fire() })
        }
      }
      settleStep()
      if (currentDeadline == target) firedAtTarget = true
    }
    nowMs = target
    return firedAtTarget
  }

  fun nextPendingTimerDelayMs(): Long? {
    while (timers.peek()?.cancelled == true) timers.poll()
    val next = timers.peek() ?: return null
    return next.deadlineMs - nowMs
  }

  fun runOne(): Boolean = queue.poll()?.run()?.let { true } ?: false

  /** Lets cancelled coroutines finish unwinding; bounded so a busy presenter can't hang teardown. */
  fun drain() {
    for (i in 0 until MAX_DRAIN) {
      if (!runOne()) break
    }
    timers.clear()
  }

  private companion object {
    const val MAX_DRAIN = 10_000
    const val MAX_TIMER_TICKS = 10_000
  }
}
