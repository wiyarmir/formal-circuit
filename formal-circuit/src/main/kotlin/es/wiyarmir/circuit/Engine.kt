package es.wiyarmir.circuit

import androidx.compose.runtime.snapshots.Snapshot

private const val MAX_SETTLE_ROUNDS = 100
private const val MAX_TASKS_PER_ROUND = 10_000
private const val MAX_BITMASK_ACTIONS = 62

internal class PrefixOutcome<S>(
  val statesSeen: Int,
  val failure: Failure<S>?,
  val fingerprint: Any? = null,
  val enabledNext: List<Int> = emptyList(),
  val terminal: Boolean = false,
  val lastActionExecuted: Boolean = true,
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
  maxViolations: Int = 1,
  actionLabels: List<String> = emptyList(),
  requireAllActionsFired: Boolean = false,
  missingCoverage: () -> List<String> = { emptyList() },
  run: (prefix: List<Int>) -> PrefixOutcome<S>,
): ExplorationResult<S> {
  if (deduplicate) require(n <= MAX_BITMASK_ACTIONS) { "fingerprinting supports at most $MAX_BITMASK_ACTIONS actions" }
  if (maxRuns != null) require(maxRuns > 0) { "maxRuns must be positive" }
  require(maxViolations > 0) { "maxViolations must be positive" }
  val start = System.nanoTime()
  var runs = 0
  var complete = 0
  var states = 0
  var pruned = 0
  val firedByIndex = IntArray(n)
  val failuresByProperty = LinkedHashMap<String, Failure<S>>()
  var frontier = listOf(emptyList<Int>())
  while (frontier.isNotEmpty()) {
    val next = mutableListOf<List<Int>>()
    val seen = if (deduplicate) HashSet<Pair<Long, Any?>>() else null
    for (prefix in frontier) {
      if (maxRuns != null && runs >= maxRuns) {
        if (failuresByProperty.isNotEmpty()) {
          val all = failuresByProperty.values.toList()
          return ExplorationResult.Violated(all.first(), runs, complete, states, elapsed(start), pruned, all)
        }
        return ExplorationResult.Truncated(runs, complete, states, elapsed(start), pruned)
      }
      val outcome = run(prefix)
      if (prefix.isNotEmpty() && outcome.lastActionExecuted) firedByIndex[prefix.last()]++
      runs++
      states += outcome.statesSeen
      if (outcome.failure != null) {
        failuresByProperty.putIfAbsent(outcome.failure.property, outcome.failure)
        if (failuresByProperty.size >= maxViolations) {
          val all = failuresByProperty.values.toList()
          return ExplorationResult.Violated(all.first(), runs, complete, states, elapsed(start), pruned, all)
        }
        continue
      }
      if (outcome.terminal || outcome.enabledNext.isEmpty()) {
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
          for (i in outcome.enabledNext) {
            next += prefix + i
          }
        }
      }
    }
    frontier = next
  }
  if (failuresByProperty.isNotEmpty()) {
    val all = failuresByProperty.values.toList()
    return ExplorationResult.Violated(all.first(), runs, complete, states, elapsed(start), pruned, all)
  }
  val actionCounts = LinkedHashMap<String, Int>()
  for (i in 0 until minOf(n, actionLabels.size)) {
    val label = actionLabels[i]
    actionCounts[label] = (actionCounts[label] ?: 0) + firedByIndex[i]
  }
  val missing = buildList {
    addAll(missingCoverage())
    if (requireAllActionsFired) {
      for ((label, count) in actionCounts) {
        if (count == 0) add("action never fired: $label")
      }
    }
  }
  if (missing.isNotEmpty()) {
    return ExplorationResult.Uncovered(missing, runs, complete, states, elapsed(start), pruned)
  }
  return ExplorationResult.Passed(runs, complete, states, elapsed(start), pruned, actionCounts)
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
