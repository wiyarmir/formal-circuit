package es.wiyarmir.circuit

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Bounded ordering explorer for plain suspend code: use cases, repositories, and SDK wrappers.
 *
 * Each action is launched as a coroutine on the checker's stepped dispatcher and may stay suspended
 * (for example, a refresh waiting on a fake HTTP reply) while later actions run. Invariants are checked
 * at startup and after every action once all ready work has settled.
 *
 * [env] receives a [CoroutineScope] bound to the stepped dispatcher; pass it to the code under test as
 * its IO scope or context so its coroutines are controlled by the checker.
 */
public class SuspendModelChecker<Env> private constructor(
  private val env: (CoroutineScope) -> Env,
  private val actions: List<SuspendAction<Env>>,
  private val invariants: List<Pair<String, (Env) -> Unit>>,
  private val eventually: List<Pair<String, (Env) -> Unit>>,
  private val coverageGoals: List<Pair<String, (Env) -> Boolean>>,
  private val refinements: List<Refinement<Env, *>>,
  private val setup: (suspend (Env) -> Unit)?,
  private val formatState: ((Env) -> String)?,
  private val failOnPendingTimers: Boolean,
  private val failOnPendingActions: Boolean,
  private val requireAllActionsFired: Boolean,
  private val fingerprint: ((Env) -> Any?)?,
  private val maxRuns: Int?,
  private val maxViolations: Int,
) {
  private class Refinement<Env, Abs>(
    val name: String,
    val spec: CoreModelChecker<Abs, *, *, *>,
    val project: (Env) -> Abs,
  ) {
    fun checkInitial(env: Env): Abs {
      val abs = project(env)
      if (abs != spec.initialState) {
        throw AssertionError("initial abstract state $abs does not match spec initial ${spec.initialState}")
      }
      return abs
    }

    fun checkStep(prev: Abs, env: Env): Abs {
      val next = project(env)
      if (!spec.allowsStep(prev, next)) {
        throw AssertionError("abstract transition $prev -> $next is not permitted by spec")
      }
      return next
    }
  }
  private class SuspendAction<Env>(
    val label: String,
    val enabledWhen: (Env) -> Boolean,
    val run: suspend (Env) -> Unit,
    val advanceTimeMs: Long? = null,
  )

  /** Builder for [SuspendModelChecker]. */
  @Suppress("TooManyFunctions")
  public class Builder<Env>(private val env: (CoroutineScope) -> Env) {
    private val actions = mutableListOf<SuspendAction<Env>>()
    private val invariants = mutableListOf<Pair<String, (Env) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env) -> Unit>>()
    private val coverageGoals = mutableListOf<Pair<String, (Env) -> Boolean>>()
    private val refinements = mutableListOf<Refinement<Env, *>>()
    private var setup: (suspend (Env) -> Unit)? = null
    private var formatState: ((Env) -> String)? = null
    private var failOnPendingTimers = false
    private var failOnPendingActions = false
    private var requireAllActionsFired = false
    private var fingerprint: ((Env) -> Any?)? = null
    private var maxRuns: Int? = null
    private var maxViolations: Int = 1

    /**
     * Registers a step to launch in explored orderings. Labels must be unique.
     *
     * When [enabledWhen] returns `false` on the settled [Env], this action is skipped as the next step
     * from that prefix.
     */
    public fun action(
      label: String,
      enabledWhen: (env: Env) -> Boolean = { true },
      run: suspend (env: Env) -> Unit,
    ): Builder<Env> = apply {
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += SuspendAction(label, enabledWhen, run)
    }

    /**
     * Registers [repeat] copies of the same step (`label` when `repeat == 1`, or `"$label#1"` ..
     * `"$label#$repeat"` when `repeat > 1`).
     */
    public fun action(
      label: String,
      repeat: Int,
      enabledWhen: (env: Env) -> Boolean = { true },
      run: suspend (env: Env) -> Unit,
    ): Builder<Env> = apply {
      require(repeat >= 1) { "repeat must be at least 1" }
      val labels = if (repeat == 1) listOf(label) else (1..repeat).map { "$label#$it" }
      labels.forEach { l -> require(actions.none { it.label == l }) { "duplicate action label $l" } }
      labels.forEach { l -> actions += SuspendAction(l, enabledWhen, run) }
    }

    /**
     * Adds an action that advances the checker's virtual clock by [duration], firing any scheduled
     * `delay` or `withTimeout` timers up to the new time in chronological order (settling between
     * deadlines). Without any `advanceTime` action, virtual time stays at `0` and delays never fire.
     */
    public fun advanceTime(
      label: String,
      duration: Duration,
      enabledWhen: (env: Env) -> Boolean = { true },
    ): Builder<Env> = apply {
      require(!duration.isNegative()) { "duration must be non-negative" }
      require(duration.isFinite()) { "duration must be finite" }
      require(duration == duration.inWholeMilliseconds.milliseconds) {
        "advanceTime requires whole-millisecond precision (got $duration)"
      }
      require(actions.none { it.label == label }) { "duplicate action label $label" }
      actions += SuspendAction(label, enabledWhen, { }, advanceTimeMs = duration.inWholeMilliseconds)
    }

    /** Registers a safety invariant checked at the start of each run and after every action. */
    public fun invariant(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      invariants += name to check
    }

    /** Registers an end-of-run property checked once a terminal ordering completes. */
    public fun eventually(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      eventually += name to check
    }

    /**
     * Declares a reachability witness goal that must hold on at least one settled [Env] across the
     * exploration. If never reached, [check] returns [ExplorationResult.Uncovered].
     */
    public fun cover(name: String, predicate: (env: Env) -> Boolean): Builder<Env> = apply {
      require(coverageGoals.none { it.first == name }) { "duplicate coverage goal $name" }
      coverageGoals += name to predicate
    }

    /**
     * Checks TLA+-style stuttering refinement against a Level A [CoreModelChecker] specification:
     * the initial settled [Env] must project to [spec]'s initial state, and every subsequent settled
     * step (after each action or virtual-time deadline batch) must either stutter (`prev == next`)
     * or match an accepted single-step transition of [spec]. Because [SuspendModelChecker] observes
     * settled checkpoints only, each action should advance at most one abstract spec step.
     */
    public fun <Abs> refines(
      spec: CoreModelChecker<Abs, *, *, *>,
      name: String = "refines spec",
      project: (env: Env) -> Abs,
    ): Builder<Env> = apply {
      refinements += Refinement(name, spec, project)
    }

    /**
     * Fails any complete ordering that finishes with an uncancelled `delay` or `withTimeout` still
     * pending on the virtual clock, catching forgotten [advanceTime] actions or leaked timers.
     * Cannot be combined with [fingerprint] pruning.
     */
    public fun failOnPendingTimers(): Builder<Env> = apply {
      failOnPendingTimers = true
    }

    /**
     * Fails any complete ordering (with no further enabled actions) that finishes with an
     * unfinished driver action job still active (for example, awaiting an unresolved deferred),
     * excluding long-lived jobs launched on the environment scope. Cannot be combined with
     * [fingerprint] pruning.
     */
    public fun failOnPendingActions(): Builder<Env> = apply {
      failOnPendingActions = true
    }

    /**
     * Returns [ExplorationResult.Uncovered] if any declared action label never fired across all
     * explored prefixes (catching dead `enabledWhen` guards).
     */
    public fun requireAllActionsFired(): Builder<Env> = apply {
      requireAllActionsFired = true
    }

    /**
     * Supplies a structural state fingerprint used to prune prefix branches that executed the same action
     * set and reached an equivalent [Env].
     */
    public fun fingerprint(compute: (env: Env) -> Any?): Builder<Env> = apply {
      fingerprint = compute
    }

    /**
     * Caps total prefix and full runs executed by [check]. When hit, [check] returns
     * [ExplorationResult.Truncated] (never a silent pass).
     */
    public fun maxRuns(limit: Int): Builder<Env> = apply {
      require(limit > 0) { "maxRuns must be positive" }
      maxRuns = limit
    }

    /**
     * Registers a suspending setup hook run once per trace on the checker's dispatcher before the
     * initial invariant check (for seeding suspend repositories without `runBlocking`).
     */
    public fun setup(block: suspend (env: Env) -> Unit): Builder<Env> = apply {
      val prev = setup
      setup = if (prev == null) block else { env -> prev(env); block(env) }
    }

    /** Customizes how [Failure.lastState] (the [Env]) is formatted in counterexample messages. */
    public fun formatState(format: (env: Env) -> String): Builder<Env> = apply {
      formatState = format
    }

    /**
     * Continues exploring after a violation to collect the shortest failure per distinct violated
     * property (up to [maxViolations]), reported in [ExplorationResult.Violated.allFailures].
     */
    public fun continueOnViolation(maxViolations: Int = Int.MAX_VALUE): Builder<Env> = apply {
      require(maxViolations > 0) { "maxViolations must be positive" }
      this.maxViolations = maxViolations
    }

    /** Builds an immutable [SuspendModelChecker]. */
    public fun build(): SuspendModelChecker<Env> {
      require(fingerprint == null || actions.none { it.advanceTimeMs != null }) {
        "fingerprint pruning cannot be combined with advanceTime actions"
      }
      require(fingerprint == null || !failOnPendingTimers) {
        "fingerprint pruning cannot be combined with failOnPendingTimers"
      }
      require(fingerprint == null || !failOnPendingActions) {
        "fingerprint pruning cannot be combined with failOnPendingActions"
      }
      return SuspendModelChecker(
        env = env,
        actions = actions.toList(),
        invariants = invariants.toList(),
        eventually = eventually.toList(),
        coverageGoals = coverageGoals.toList(),
        refinements = refinements.toList(),
        setup = setup,
        formatState = formatState,
        failOnPendingTimers = failOnPendingTimers,
        failOnPendingActions = failOnPendingActions,
        requireAllActionsFired = requireAllActionsFired,
        fingerprint = fingerprint,
        maxRuns = maxRuns,
        maxViolations = maxViolations,
      )
    }
  }

  /**
   * Explores action prefixes breadth-first: every k-length ordering runs before any (k+1)-length one, so
   * the first failure has the fewest actions.
   */
  public fun check(): ExplorationResult<Env> {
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
        statesSeen = outcome.statesSeen,
        failure = outcome.failure,
        fingerprint = outcome.fingerprint,
        enabledNext = outcome.enabledNext,
        terminal = outcome.enabledNext.isEmpty(),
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
   * evaluated at the initial settled [Env] and after every step (including virtual-time deadline
   * batches). Throws the first violation if any check fails.
   */
  public fun <T> recordTrace(
    vararg labels: String,
    observe: (env: Env) -> T,
  ): List<T> {
    val observations = mutableListOf<T>()
    run(resolveLabels(labels), covered = null) { env ->
      observations += observe(env)
    }.failure?.let { throw it.cause }
    return observations.toList()
  }

  private class Outcome<Env>(
    val statesSeen: Int,
    val failure: Failure<Env>?,
    val fingerprint: Any?,
    val enabledNext: List<Int>,
  )

  private fun run(
    prefix: List<Int>,
    covered: MutableSet<String>?,
    onSettled: ((Env) -> Unit)? = null,
  ): Outcome<Env> {
    val steps = prefix.map { actions[it] }
    val trace = mutableListOf<String>()
    val dispatcher = StepDispatcher()
    var violation: Throwable? = null
    val handler = CoroutineExceptionHandler { _, t -> if (violation == null) violation = t }
    // Separate scopes: cancelling the environment scope must not stop subsequent actions from launching.
    val driverScope = CoroutineScope(dispatcher + Job() + handler)
    val envScope = CoroutineScope(dispatcher + Job() + handler)
    var e: Env? = null
    var statesSeen = 0
    var failure: Failure<Env>? = null
    var fp: Any? = null
    var enabledNext: List<Int> = emptyList()
    fun recordFailure(t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "code runs without error"
      val summary = e?.let { envNow -> formatState?.invoke(envNow) }
      failure = Failure(trace.toList(), property, e, t, summary)
    }
    try {
      val created = env(envScope).also { e = it }
      setup?.let { setupFn ->
        val setupJob = driverScope.launch { setupFn(created) }
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        if (!setupJob.isCompleted || setupJob.isCancelled) {
          throw PropertyViolation("setup", IllegalStateException("setup did not complete normally"))
        }
      }
      val prevAbstract = arrayOfNulls<Any?>(refinements.size)
      var refinementsInitialized = false

      fun checkRefinements(envNow: Env) {
        if (refinements.isEmpty()) return
        if (!refinementsInitialized) {
          refinements.forEachIndexed { idx, ref ->
            guard(ref.name) { prevAbstract[idx] = ref.checkInitial(envNow) }
          }
          refinementsInitialized = true
        } else {
          refinements.forEachIndexed { idx, ref ->
            @Suppress("UNCHECKED_CAST")
            val typed = ref as Refinement<Env, Any?>
            guard(ref.name) { prevAbstract[idx] = typed.checkStep(prevAbstract[idx], envNow) }
          }
        }
      }

      fun settleAndCheck(record: Boolean = true) {
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        if (record) statesSeen++
        invariants.forEach { (name, c) -> guard(name) { c(created) } }
        checkRefinements(created)
        if (covered != null) {
          for ((name, pred) in coverageGoals) {
            if (name !in covered && pred(created)) covered += name
          }
        }
        if (record) onSettled?.invoke(created)
      }
      settleAndCheck()
      val launchedJobs = mutableListOf<Pair<String, Job>>()
      for (step in steps) {
        trace += step.label
        val deltaMs = step.advanceTimeMs
        val recordAfterStep = if (deltaMs != null) {
          !dispatcher.advanceTimeBy(deltaMs) { settleAndCheck(record = true) }
        } else {
          launchedJobs += step.label to driverScope.launch { step.run(created) }
          true
        }
        settleAndCheck(record = recordAfterStep)
      }
      enabledNext = actions.indices.filter { idx -> idx !in prefix && actions[idx].enabledWhen(created) }
      if (enabledNext.isEmpty()) {
        eventually.forEach { (name, c) -> guard(name) { c(created) } }
        if (failOnPendingTimers) {
          dispatcher.nextPendingTimerDelayMs()?.let { remainingMs ->
            throw PropertyViolation(
              "no pending timers",
              AssertionError("run ended with pending timer due in ${remainingMs}ms"),
            )
          }
        }
        if (failOnPendingActions) {
          val stranded = launchedJobs.filter { (_, job) -> !job.isCompleted }.map { (label, _) -> label }
          if (stranded.isNotEmpty()) {
            throw PropertyViolation(
              "no pending actions",
              AssertionError("run ended with unfinished action(s): ${stranded.joinToString()}"),
            )
          }
        }
      }
      fp = fingerprint?.invoke(created)
    } catch (t: Throwable) {
      recordFailure(t)
    } finally {
      driverScope.cancel()
      envScope.cancel()
      dispatcher.drain()
      if (failure == null) violation?.let(::recordFailure)
    }
    return Outcome(statesSeen, failure, fp, enabledNext)
  }

  public companion object {
    /** Starts building a checker for plain suspend code wired through a per-run [Env]. */
    public fun <Env> forCode(env: (CoroutineScope) -> Env): Builder<Env> = Builder(env)
  }
}
