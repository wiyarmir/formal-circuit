package com.wiyarmir.formalcircuit

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The same search for plain suspend code: use cases, repositories, SDK wrappers. Each action is launched as a
 * coroutine on the checker's dispatcher and may stay suspended (a refresh waiting on a fake HTTP reply) while
 * later actions run. Invariants are checked after every action once everything that can run has run.
 *
 * [env] gets a scope on that dispatcher; give it to the code under test as its IO scope or context, so its
 * coroutines are stepped too.
 */
class SuspendModelChecker<Env> private constructor(
  private val env: (CoroutineScope) -> Env,
  private val actions: List<Pair<String, suspend (Env) -> Unit>>,
  private val invariants: List<Pair<String, (Env) -> Unit>>,
  private val eventually: List<Pair<String, (Env) -> Unit>>,
) {
  class Builder<Env>(private val env: (CoroutineScope) -> Env) {
    private val actions = mutableListOf<Pair<String, suspend (Env) -> Unit>>()
    private val invariants = mutableListOf<Pair<String, (Env) -> Unit>>()
    private val eventually = mutableListOf<Pair<String, (Env) -> Unit>>()

    fun action(label: String, run: suspend (env: Env) -> Unit) = apply {
      require(actions.none { it.first == label }) { "duplicate action label $label" }
      actions += label to run
    }

    /** Checked at the start and after every action. */
    fun invariant(name: String, check: (env: Env) -> Unit) = apply { invariants += name to check }

    /** Checked once after a full ordering. */
    fun eventually(name: String, check: (env: Env) -> Unit) = apply { eventually += name to check }

    fun build() = SuspendModelChecker(env, actions.toList(), invariants.toList(), eventually.toList())
  }

  fun check(): ExplorationResult<Env> = exploreBreadthFirst(actions.size) { prefix, full ->
    0 to run(prefix.map { actions[it] }, full)
  }

  /** Runs exactly [labels] in order and throws the first violation. */
  fun replay(vararg labels: String) {
    val steps = labels.map { l -> actions.single { it.first == l } }
    run(steps, checkEventually = steps.size == actions.size)?.let { throw it.cause }
  }

  private fun run(steps: List<Pair<String, suspend (Env) -> Unit>>, checkEventually: Boolean): Failure<Env>? {
    val trace = mutableListOf<String>()
    val dispatcher = StepDispatcher()
    var violation: Throwable? = null
    val scope = CoroutineScope(dispatcher + Job() + CoroutineExceptionHandler { _, t -> if (violation == null) violation = t })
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

  companion object {
    fun <Env> forCode(env: (CoroutineScope) -> Env) = Builder(env)
  }
}
