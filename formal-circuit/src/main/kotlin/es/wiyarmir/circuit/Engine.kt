package es.wiyarmir.circuit

import androidx.compose.runtime.snapshots.Snapshot

private const val MAX_SETTLE_ROUNDS = 100
private const val MAX_TASKS_PER_ROUND = 10_000
private const val MAX_BITMASK_ACTIONS = 62

internal class PrefixOutcome<S>(
  val statesSeen: Int,
  val failure: Failure<S>?,
  val fingerprint: Any? = null,
)

/**
 * Breadth-first over action prefixes: every k-length ordering is run before any (k+1)-length one, so the
 * first failure is a shortest one. Total runs are at most the sum of n!/(n-k)!, about e·n!.
 *
 * When [deduplicate] is true, prefixes that executed the same set of actions and reached the same
 * caller-supplied fingerprint are not expanded further.
 */
internal fun <S> exploreBreadthFirst(
  n: Int,
  deduplicate: Boolean = false,
  maxRuns: Int? = null,
  run: (prefix: List<Int>, full: Boolean) -> PrefixOutcome<S>,
): ExplorationResult<S> {
  if (deduplicate) require(n <= MAX_BITMASK_ACTIONS) { "fingerprinting supports at most $MAX_BITMASK_ACTIONS actions" }
  if (maxRuns != null) require(maxRuns > 0) { "maxRuns must be positive" }
  val start = System.nanoTime()
  var runs = 0
  var complete = 0
  var states = 0
  var pruned = 0
  var frontier = listOf(emptyList<Int>())
  for (k in 0..n) {
    val next = mutableListOf<List<Int>>()
    val seen = if (deduplicate && k < n) HashSet<Pair<Long, Any?>>() else null
    for (prefix in frontier) {
      if (maxRuns != null && runs >= maxRuns) {
        return ExplorationResult(runs, complete, states, elapsed(start), null, pruned, truncated = true)
      }
      val outcome = run(prefix, k == n)
      runs++
      states += outcome.statesSeen
      if (outcome.failure != null) {
        return ExplorationResult(runs, complete, states, elapsed(start), outcome.failure, pruned)
      }
      if (k == n) {
        complete++
      } else {
        val shouldExpand = if (seen != null) {
          var mask = 0L
          for (idx in prefix) mask = mask or (1L shl idx)
          val added = seen.add(mask to outcome.fingerprint)
          if (!added) pruned++
          added
        } else {
          true
        }
        if (shouldExpand) {
          for (i in 0 until n) {
            if (i !in prefix) next += prefix + i
          }
        }
      }
    }
    frontier = next
  }
  return ExplorationResult(runs, complete, states, elapsed(start), null, pruned)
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
