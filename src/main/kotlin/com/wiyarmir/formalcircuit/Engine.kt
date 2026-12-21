package com.wiyarmir.formalcircuit

import androidx.compose.runtime.snapshots.Snapshot

private const val MAX_SETTLE_ROUNDS = 100
private const val MAX_TASKS_PER_ROUND = 10_000

/**
 * Breadth-first over action prefixes: every k-length ordering is run before any (k+1)-length one, so the
 * first failure is a shortest one. Total runs are the sum of n!/(n-k)!, about e·n!. [run] gets the prefix (as
 * action indices) and whether it is a full ordering, and returns the states it saw and any failure.
 */
internal fun <S> exploreBreadthFirst(n: Int, run: (prefix: List<Int>, full: Boolean) -> Pair<Int, Failure<S>?>): ExplorationResult<S> {
  val start = System.nanoTime()
  var runs = 0
  var complete = 0
  var states = 0
  var frontier = listOf(emptyList<Int>())
  for (k in 0..n) {
    val next = mutableListOf<List<Int>>()
    for (prefix in frontier) {
      val (seen, failure) = run(prefix, k == n)
      runs++
      states += seen
      if (failure != null) return ExplorationResult(runs, complete, states, elapsed(start), failure)
      if (k == n) complete++
      for (i in 0 until n) {
        if (i !in prefix) next += prefix + i
      }
    }
    frontier = next
  }
  return ExplorationResult(runs, complete, states, elapsed(start), null)
}

/**
 * Runs queued work until a round finds nothing to run, or a violation is recorded. Writes made outside
 * composition (event sinks, fakes) only reach the recomposer once applied, hence the loop. Code that never
 * goes idle fails as 'settles' instead of hanging.
 */
internal fun settle(dispatcher: StepDispatcher, violated: () -> Boolean) {
  repeat(MAX_SETTLE_ROUNDS) {
    Snapshot.sendApplyNotifications()
    var tasks = 0
    while (!violated() && dispatcher.runOne()) {
      tasks++
      if (tasks > MAX_TASKS_PER_ROUND) {
        throw PropertyViolation("settles", IllegalStateException("over $MAX_TASKS_PER_ROUND tasks in one round"))
      }
    }
    if (tasks == 0 || violated()) return
  }
  throw PropertyViolation("settles", IllegalStateException("still busy after $MAX_SETTLE_ROUNDS rounds"))
}

internal inline fun guard(name: String, block: () -> Unit) {
  try {
    block()
  } catch (t: Throwable) {
    throw PropertyViolation(name, t)
  }
}

private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000
