package com.wiyarmir.formalcircuit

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
) {
  /** Builder for [SuspendModelChecker]. */
  public class Builder<Env>(private val env: (CoroutineScope) -> Env) {
    private val actions = mutableListOf<Pair<String, suspend (Env) -> Unit>>()
    private val invariants = mutableListOf<Pair<String, (Env) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env) -> Unit>>()

    /** Registers a step to launch in every explored ordering. Labels must be unique. */
    public fun action(label: String, run: suspend (env: Env) -> Unit): Builder<Env> = apply {
      require(actions.none { it.first == label }) { "duplicate action label $label" }
      actions += label to run
    }

    /** Registers a safety invariant checked at the start of each run and after every action. */
    public fun invariant(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      invariants += name to check
    }

    /** Registers an end-of-run property checked once after a full ordering completes. */
    public fun eventually(name: String, check: (env: Env) -> Unit): Builder<Env> = apply {
      eventually += name to check
    }

    /** Builds an immutable [SuspendModelChecker]. */
    public fun build(): SuspendModelChecker<Env> =
      SuspendModelChecker(env, actions.toList(), invariants.toList(), eventually.toList())
  }

  /**
   * Explores action prefixes breadth-first: every k-length ordering runs before any (k+1)-length one, so
   * the first failure has the fewest actions.
   */
  public fun check(): ExplorationResult<Env> = exploreBreadthFirst(actions.size) { prefix, full ->
    0 to run(prefix.map { actions[it] }, full)
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  public fun replay(vararg labels: String) {
    val steps = labels.map { l -> actions.single { it.first == l } }
    run(steps, checkEventually = steps.size == actions.size)?.let { throw it.cause }
  }

  private fun run(steps: List<Pair<String, suspend (Env) -> Unit>>, checkEventually: Boolean): Failure<Env>? {
    val trace = mutableListOf<String>()
    val dispatcher = StepDispatcher()
    var violation: Throwable? = null
    val scope = CoroutineScope(
      dispatcher + Job() + CoroutineExceptionHandler { _, t -> if (violation == null) violation = t },
    )
    var e: Env? = null
    try {
      val created = env(scope).also { e = it }
      fun settleAndCheck() {
        settle(dispatcher) { violation != null }
        violation?.let { throw it }
        invariants.forEach { (name, c) -> guard(name) { c(created) } }
      }
      settleAndCheck()
      for ((label, action) in steps) {
        trace += label
        scope.launch { action(created) }
        settleAndCheck()
      }
      if (checkEventually) eventually.forEach { (name, c) -> guard(name) { c(created) } }
      return null
    } catch (t: Throwable) {
      val property = (t as? PropertyViolation)?.property ?: "code runs without error"
      return Failure(trace.toList(), property, e, t)
    } finally {
      scope.cancel()
      dispatcher.drain()
    }
  }

  public companion object {
    /** Starts building a checker for plain suspend code wired through [env]. */
    public fun <Env> forCode(env: (CoroutineScope) -> Env): Builder<Env> = Builder(env)
  }
}
