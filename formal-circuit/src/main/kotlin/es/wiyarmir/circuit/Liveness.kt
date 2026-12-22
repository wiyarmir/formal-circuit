package es.wiyarmir.circuit

internal class WeakFairness<State, Input>(
  val name: String,
  val enabled: (State) -> Boolean,
  val taken: (from: State, input: Input, to: State) -> Boolean,
)

internal class LeadsToSpec<State>(
  val name: String,
  val trigger: (State) -> Boolean,
  val goal: (State) -> Boolean,
)

internal sealed interface LivenessOutcome<out State, out Input> {
  data object Holds : LivenessOutcome<Nothing, Nothing>
  data object TimedOut : LivenessOutcome<Nothing, Nothing>
  class Violated<State, Input>(
    val property: String,
    val prefix: List<Input>,
    val cycle: List<Input>,
    val cycleStartState: State,
  ) : LivenessOutcome<State, Input>
}

/**
 * Checks `trigger ~> goal` under weak fairness on the finite transition graph.
 *
 * Searches only the goal-free subgraph reachable from trigger states where `goal` is false, so an SCC in
 * the full graph that happens to contain a goal state cannot mask a goal-free cycle.
 *
 * A fairness constraint `f` is truly enabled at state `s` only when `f.enabled(s)` is true AND at least
 * one outgoing transition from `s` in the full graph satisfies `f.taken`. Therefore every goal-free
 * terminal state (no outgoing edges) is a valid deadlock counterexample regardless of `f.enabled`.
 */
internal fun <State, Input> checkLeadsTo(
  spec: LeadsToSpec<State>,
  allStates: Set<State>,
  edges: Map<State, List<Pair<Input, State>>>,
  fairness: List<WeakFairness<State, Input>>,
  isTimedOut: () -> Boolean,
  reconstructInitialPrefix: (State) -> List<Input>,
): LivenessOutcome<State, Input> {
  val triggers = allStates.filter { spec.trigger(it) && !spec.goal(it) }
  if (triggers.isEmpty()) return LivenessOutcome.Holds

  // BFS in the goal-free subgraph from all trigger states.
  val parentInSubgraph = HashMap<State, Pair<State, Input>?>()
  val queue = ArrayDeque<State>()
  for (t in triggers) {
    parentInSubgraph[t] = null
    queue.addLast(t)
  }
  while (queue.isNotEmpty()) {
    if (isTimedOut()) return LivenessOutcome.TimedOut
    val u = queue.removeFirst()
    for ((input, v) in edges[u].orEmpty()) {
      if (!spec.goal(v) && v !in parentInSubgraph) {
        parentInSubgraph[v] = u to input
        queue.addLast(v)
      }
    }
  }
  val reachable = parentInSubgraph.keys

  fun prefixTo(target: State): List<Input> {
    val suffix = mutableListOf<Input>()
    var cur = target
    while (true) {
      val p = parentInSubgraph[cur] ?: break
      suffix += p.second
      cur = p.first
    }
    suffix.reverse()
    return reconstructInitialPrefix(cur) + suffix
  }

  // 1. Every reachable goal-free terminal state is a deadlock (no action is actually enabled there).
  for (s in reachable) {
    if (edges[s].orEmpty().isEmpty()) {
      return LivenessOutcome.Violated(
        property = spec.name,
        prefix = prefixTo(s),
        cycle = emptyList(),
        cycleStartState = s,
      )
    }
  }

  fun isActuallyEnabled(f: WeakFairness<State, Input>, s: State): Boolean =
    f.enabled(s) && edges[s].orEmpty().any { (input, v) -> f.taken(s, input, v) }

  // 2. Tarjan SCC on the goal-free reachable subgraph.
  val sccs = tarjanSccs(reachable, edges, isTimedOut) ?: return LivenessOutcome.TimedOut
  for (scc in sccs) {
    if (isTimedOut()) return LivenessOutcome.TimedOut
    val sccSet = scc.toHashSet()
    val sccEdges = HashMap<State, List<Pair<Input, State>>>()
    var hasInternalEdge = false
    for (u in scc) {
      val internal = edges[u].orEmpty().filter { (_, v) -> v in sccSet }
      if (internal.isNotEmpty()) hasInternalEdge = true
      sccEdges[u] = internal
    }
    val isFair = hasInternalEdge && fairness.all { f ->
      scc.any { s -> !isActuallyEnabled(f, s) } ||
        scc.any { u -> sccEdges[u].orEmpty().any { (input, v) -> f.taken(u, input, v) } }
    }
    if (!isFair) continue

    val cycleStart = scc.first()
    val cycle = buildFairCycle(cycleStart, scc, sccEdges, fairness, ::isActuallyEnabled)
    return LivenessOutcome.Violated(
      property = spec.name,
      prefix = prefixTo(cycleStart),
      cycle = cycle,
      cycleStartState = cycleStart,
    )
  }

  return LivenessOutcome.Holds
}

private fun <State, Input> tarjanSccs(
  nodes: Set<State>,
  edges: Map<State, List<Pair<Input, State>>>,
  isTimedOut: () -> Boolean,
): List<List<State>>? {
  var nextIndex = 0
  val index = HashMap<State, Int>()
  val lowlink = HashMap<State, Int>()
  val onStack = HashSet<State>()
  val stack = ArrayDeque<State>()
  val result = mutableListOf<List<State>>()

  // Iterative Tarjan avoids JVM stack overflow on deep finite graphs.
  class Frame(val v: State, val neighbors: List<State>, var cursor: Int = 0)

  for (root in nodes) {
    if (isTimedOut()) return null
    if (root in index) continue
    val callStack = ArrayDeque<Frame>()
    index[root] = nextIndex
    lowlink[root] = nextIndex++
    stack.addLast(root)
    onStack += root
    callStack.addLast(Frame(root, edges[root].orEmpty().map { it.second }.filter { it in nodes }))

    while (callStack.isNotEmpty()) {
      if (isTimedOut()) return null
      val frame = callStack.last()
      if (frame.cursor < frame.neighbors.size) {
        val w = frame.neighbors[frame.cursor++]
        if (w !in index) {
          index[w] = nextIndex
          lowlink[w] = nextIndex++
          stack.addLast(w)
          onStack += w
          callStack.addLast(Frame(w, edges[w].orEmpty().map { it.second }.filter { it in nodes }))
        } else if (w in onStack) {
          lowlink[frame.v] = minOf(lowlink.getValue(frame.v), index.getValue(w))
        }
      } else {
        callStack.removeLast()
        if (callStack.isNotEmpty()) {
          val parent = callStack.last().v
          lowlink[parent] = minOf(lowlink.getValue(parent), lowlink.getValue(frame.v))
        }
        if (lowlink.getValue(frame.v) == index.getValue(frame.v)) {
          val scc = mutableListOf<State>()
          while (true) {
            val w = stack.removeLast()
            onStack -= w
            scc += w
            if (w == frame.v) break
          }
          result += scc
        }
      }
    }
  }
  return result
}

private fun <State, Input> buildFairCycle(
  start: State,
  scc: List<State>,
  sccEdges: Map<State, List<Pair<Input, State>>>,
  fairness: List<WeakFairness<State, Input>>,
  isActuallyEnabled: (WeakFairness<State, Input>, State) -> Boolean,
): List<Input> {
  fun shortestPath(from: State, to: State, requireNonEmpty: Boolean = false): List<Input> {
    if (!requireNonEmpty && from == to) return emptyList()
    val parent = HashMap<State, Pair<State, Input>>()
    val q = ArrayDeque<State>()
    for ((input, v) in sccEdges[from].orEmpty()) {
      if (v == to) return listOf(input)
      if (v !in parent && v != from) {
        parent[v] = from to input
        q.addLast(v)
      }
    }
    while (q.isNotEmpty()) {
      val u = q.removeFirst()
      for ((input, v) in sccEdges[u].orEmpty()) {
        if (v == to) {
          val path = mutableListOf(input)
          var cur = u
          while (cur != from) {
            val p = parent.getValue(cur)
            path += p.second
            cur = p.first
          }
          path.reverse()
          return path
        }
        if (v !in parent && v != from) {
          parent[v] = u to input
          q.addLast(v)
        }
      }
    }
    error("SCC is not strongly connected")
  }

  val cycle = mutableListOf<Input>()
  var cursor = start
  for (f in fairness) {
    val disabledIdx = scc.indexOfFirst { !isActuallyEnabled(f, it) }
    if (disabledIdx >= 0) {
      val disabledState = scc[disabledIdx]
      cycle += shortestPath(cursor, disabledState)
      cursor = disabledState
    } else {
      var witness: Triple<State, Input, State>? = null
      for (u in scc) {
        val edge = sccEdges[u].orEmpty().firstOrNull { (input, v) -> f.taken(u, input, v) }
        if (edge != null) {
          witness = Triple(u, edge.first, edge.second)
          break
        }
      }
      val (u, input, v) = checkNotNull(witness)
      cycle += shortestPath(cursor, u)
      cycle += input
      cursor = v
    }
  }
  cycle += shortestPath(cursor, start, requireNonEmpty = cycle.isEmpty())
  return cycle
}
