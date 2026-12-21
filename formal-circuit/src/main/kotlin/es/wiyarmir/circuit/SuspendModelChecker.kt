package es.wiyarmir.circuit

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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
  private val actions: List<Pair<String, suspend (Env) -> Unit>>,
  private val invariants: List<Pair<String, (Env) -> Unit>>,
  private val eventually: List<Pair<String, (Env) -> Unit>>,
  private val fingerprint: ((Env) -> Any?)?,
  private val maxRuns: Int?,
) {
  /** Builder for [SuspendModelChecker]. */
  public class Builder<Env>(private val env: (CoroutineScope) -> Env) {
    private val actions = mutableListOf<Pair<String, suspend (Env) -> Unit>>()
    private val invariants = mutableListOf<Pair<String, (Env) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env) -> Unit>>()
    private var fingerprint: ((Env) -> Any?)? = null
    private var maxRuns: Int? = null

    /** Registers a step to launch in every explored ordering. Labels must be unique. */
    public fun action(label: String, run: suspend (env: Env) -> Unit): Builder<Env> = apply {
      require(actions.none { it.first == label }) { "duplicate action label $label" }
      actions += label to run
    }

    /**
     * Registers [repeat] copies of the same step (`label` when `repeat == 1`, or `"$label#1"` ..
     * `"$label#$repeat"` when `repeat > 1`).
     */
    public fun action(label: String, repeat: Int, run: suspend (env: Env) -> Unit): Builder<Env> = apply {
      require(repeat >= 1) { "repeat must be at least 1" }
      val labels = if (repeat == 1) listOf(label) else (1..repeat).map { "$label#$it" }
      labels.forEach { l -> require(actions.none { it.first == l }) { "duplicate action label $l" } }
      labels.forEach { l -> actions += l to run }
    }

    /** Registers a safety invariant checked at the start of each run and after every action. */
    public fun invariant(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      invariants += name to check
    }

    /** Registers an end-of-run property checked once after a full ordering completes. */
    public fun eventually(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      eventually += name to check
    }

    /**
     * Supplies a structural state fingerprint used to prune prefix branches that executed the same action
     * set and reached an equivalent [Env].
     */
    public fun fingerprint(compute: (env: Env) -> Any?): Builder<Env> = apply {
      fingerprint = compute
    }

    /**
     * Caps total prefix and full runs executed by [check]. When hit, [check] returns an
     * [ExplorationResult] with [ExplorationResult.truncated] set to `true` (never a silent pass).
     */
    public fun maxRuns(limit: Int): Builder<Env> = apply {
      require(limit > 0) { "maxRuns must be positive" }
      maxRuns = limit
    }

    /** Builds an immutable [SuspendModelChecker]. */
    public fun build(): SuspendModelChecker<Env> =
      SuspendModelChecker(env, actions.toList(), invariants.toList(), eventually.toList(), fingerprint, maxRuns)
  }

  /**
   * Explores action prefixes breadth-first: every k-length ordering runs before any (k+1)-length one, so
   * the first failure has the fewest actions.
   */
  public fun check(): ExplorationResult<Env> = exploreBreadthFirst(
    n = actions.size,
    deduplicate = fingerprint != null,
    maxRuns = maxRuns,
  ) { prefix, full ->
    val (failure, fp) = run(prefix.map { actions[it] }, full)
    PrefixOutcome(0, failure, fp)
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  public fun replay(vararg labels: String) {
    require(labels.toSet().size == labels.size) { "duplicate action label in replay" }
    val steps = labels.map { l -> actions.single { it.first == l } }
    run(steps, checkEventually = steps.size == actions.size).first?.let { throw it.cause }
  }

  private fun run(
    steps: List<Pair<String, suspend (Env) -> Unit>>,
    checkEventually: Boolean,
  ): Pair<Failure<Env>?, Any?> {
    val trace = mutableListOf<String>()
    val dispatcher = StepDispatcher()
    var violation: Throwable? = null
    val handler = CoroutineExceptionHandler { _, t -> if (violation == null) violation = t }
    // Separate scopes: cancelling the environment scope must not stop subsequent actions from launching.
    val driverScope = CoroutineScope(dispatcher + Job() + handler)
    val envScope = CoroutineScope(dispatcher + Job() + handler)
    var e: Env? = null
    var failure: Failure<Env>? = null
    var fp: Any? = null
    fun recordFailure(t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "code runs without error"
      failure = Failure(trace.toList(), property, e, t)
    }
    try {
      val created = env(envScope).also { e = it }
      fun settleAndCheck() {
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        invariants.forEach { (name, c) -> guard(name) { c(created) } }
      }
      settleAndCheck()
      for ((label, action) in steps) {
        trace += label
        driverScope.launch { action(created) }
        settleAndCheck()
      }
      if (checkEventually) eventually.forEach { (name, c) -> guard(name) { c(created) } }
      fp = fingerprint?.invoke(created)
    } catch (t: Throwable) {
      recordFailure(t)
    } finally {
      driverScope.cancel()
      envScope.cancel()
      dispatcher.drain()
      if (failure == null) violation?.let(::recordFailure)
    }
    return failure to fp
  }

  public companion object {
    /** Starts building a checker for plain suspend code wired through [env]. */
    public fun <Env> forCode(env: (CoroutineScope) -> Env): Builder<Env> = Builder(env)
  }
}
