package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Output of a pure transition: the next [state] and any [effects] requested by the step.
 *
 * [State] and [Effect] should be immutable value types with structural `equals`/`hashCode` and no lambdas.
 */
public data class Transition<State, Effect>(
  public val state: State,
  public val effects: List<Effect> = emptyList(),
)

/**
 * Record of one transition evaluated by [CoreModelChecker].
 *
 * Distinguishes accepted transitions (`Either.Right`) from rejected inputs (`Either.Left`), and carries
 * all emitted effects so edge properties can check rejections and effects independently of the reducer.
 */
public data class StepOutcome<State, Input, Effect, Rejection>(
  public val from: State,
  public val input: Input,
  public val outcome: Either<Rejection, Transition<State, Effect>>,
) {
  /** The state after this step: the new state if accepted, or [from] if rejected. */
  public val nextState: State
    get() = when (outcome) {
      is Either.Right -> outcome.value.state
      is Either.Left -> from
    }

  /** Effects emitted by this step, or empty if rejected. */
  public val effects: List<Effect>
    get() = when (outcome) {
      is Either.Right -> outcome.value.effects
      is Either.Left -> emptyList()
    }
}

/**
 * Result of an explicit-state safety check over a finite transition core.
 */
public sealed interface CoreCheckResult<State, Input, Effect, Rejection> {
  /** Number of distinct reachable states visited. */
  public val statesExplored: Int

  /** Number of transitions evaluated. */
  public val transitionsExplored: Int

  /** Wall-clock time spent in milliseconds. */
  public val durationMs: Long

  /**
   * Non-exhausted result ([Violated], [LivenessViolated], or [Inconclusive]).
   *
   * Used as the left type of [toEither] so Arrow `either { ... }` blocks can compose finite-state
   * checks with `.bind()`.
   */
  public sealed interface Incomplete<State, Input, Effect, Rejection> :
    CoreCheckResult<State, Input, Effect, Rejection>

  /** Converts this result into an Arrow [Either]: [Either.Right] on [Exhausted], [Either.Left] otherwise. */
  public fun toEither(): Either<Incomplete<State, Input, Effect, Rejection>, Exhausted<State, Input, Effect, Rejection>> =
    when (this) {
      is Exhausted -> Either.Right(this)
      is Incomplete -> Either.Left(this)
    }

  /**
   * Returns this result as [Exhausted], or throws an [AssertionError] with the formatted counterexample
   * or inconclusive reason.
   */
  public fun assertExhausted(): Exhausted<State, Input, Effect, Rejection> = when (this) {
    is Exhausted -> this
    is Violated -> throw AssertionError(toString(), cause)
    is LivenessViolated -> throw AssertionError(toString())
    is Inconclusive -> throw AssertionError(toString())
  }

  /**
   * Every reachable state and edge in the declared finite model satisfied all safety invariants.
   *
   * This proves nothing outside the declared input alphabet, domain bounds, or the effect interpreter/shell.
   */
  public class Exhausted<State, Input, Effect, Rejection>(
    override val statesExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : CoreCheckResult<State, Input, Effect, Rejection> {
    override fun toString(): String =
      "Exhausted(states=$statesExplored, transitions=$transitionsExplored, durationMs=$durationMs)"
  }

  /**
   * A safety invariant was violated on a reachable state or transition.
   *
   * @property trace Shortest input sequence from the initial state to the violation.
   * @property property Name of the violated invariant or `"reducer runs without error"`.
   * @property state The state at which the violation occurred.
   * @property lastStep The transition that caused the violation, or `null` if the initial state failed.
   * @property cause Underlying exception or [PropertyViolation].
   */
  public class Violated<State, Input, Effect, Rejection>(
    public val trace: List<Input>,
    public val property: String,
    public val state: State,
    public val lastStep: StepOutcome<State, Input, Effect, Rejection>?,
    public val cause: Throwable,
    override val statesExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : Incomplete<State, Input, Effect, Rejection> {
    /** Formats a human-readable replay summary for [trace]. */
    public fun replayCall(checkerExpr: String = "checker"): String =
      "$checkerExpr.replay(${trace.joinToString()})"

    override fun toString(): String = buildString {
      append("'$property' violated after ${trace.ifEmpty { listOf("<start>") }.joinToString(" → ")}: ")
      appendLine(((cause as? PropertyViolation)?.cause ?: cause).message)
      appendLine("state: $state")
      appendLine("step: $lastStep")
      append(replayCall())
    }
  }

  /**
   * A liveness (`leadsTo`) property was violated under the declared weak-fairness assumptions.
   *
   * An empty [cycle] means the system deadlocked at [cycleStartState] (no outgoing transitions).
   * A non-empty [cycle] is a repeating loop starting and ending at [cycleStartState] that satisfies
   * every declared weak-fairness constraint while avoiding the goal. Non-terminal states are assumed
   * to keep taking transitions (no arbitrary stuttering at states with outgoing edges).
   */
  public class LivenessViolated<State, Input, Effect, Rejection>(
    public val property: String,
    public val prefix: List<Input>,
    public val cycle: List<Input>,
    public val cycleStartState: State,
    override val statesExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : Incomplete<State, Input, Effect, Rejection> {
    override fun toString(): String = buildString {
      appendLine("'$property' liveness violated:")
      appendLine("prefix: ${prefix.ifEmpty { listOf("<start>") }.joinToString(" → ")}")
      if (cycle.isEmpty()) {
        appendLine("cycle: <deadlock / terminal stutter>")
      } else {
        appendLine("cycle: ${cycle.joinToString(" → ")} (repeats)")
      }
      append("cycle start state: $cycleStartState")
    }
  }

  /**
   * Exploration stopped because a configured state, transition, or time budget was exceeded.
   *
   * An inconclusive result is never a pass.
   */
  public class Inconclusive<State, Input, Effect, Rejection>(
    public val reason: String,
    override val statesExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : Incomplete<State, Input, Effect, Rejection> {
    override fun toString(): String =
      "Inconclusive($reason; states=$statesExplored, transitions=$transitionsExplored, durationMs=$durationMs)"
  }
}

/**
 * Exhaustive finite-state breadth-first safety checker for pure Arrow `Raise`/`Either` reducers.
 *
 * Explores every reachable state from [initial] under [inputs] and [reduce], deduplicating states by
 * structural equality (`equals`/`hashCode`). Every transition (including rejected inputs and transitions
 * leading to already-visited states) is checked against [edgeInvariants] before deduplication.
 */
public class CoreModelChecker<State, Input, Effect, Rejection> private constructor(
  private val initial: State,
  private val inputs: (State) -> Iterable<Input>,
  private val reduce: Raise<Rejection>.(State, Input) -> Transition<State, Effect>,
  private val stateInvariants: List<Pair<String, (State) -> Unit>>,
  private val edgeInvariants: List<Pair<String, (StepOutcome<State, Input, Effect, Rejection>) -> Unit>>,
  private val livenessSpecs: List<LeadsToSpec<State>>,
  private val fairness: List<WeakFairness<State, Input>>,
  private val checkDeadlock: Boolean,
  private val allowTerminal: (State) -> Boolean,
  private val maxStates: Int,
  private val maxTransitions: Int,
  private val timeout: Duration,
) {
  internal val initialState: State
    get() = initial

  /**
   * Returns true iff [from] -> [to] is either a stuttering step (`from == to`) or an accepted
   * single-step transition of this core (`reduce(from, input)` returns `Either.Right` with state [to]).
   */
  internal fun allowsStep(from: State, to: State): Boolean {
    if (from == to) return true
    for (input in inputs(from)) {
      val outcome = either { reduce(from, input) }
      if (outcome is Either.Right && outcome.value.state == to) return true
    }
    return false
  }

  /** Builder for [CoreModelChecker]. */
  public class Builder<State, Input, Effect, Rejection>(
    private val initial: State,
    private val inputs: (State) -> Iterable<Input>,
    private val reduce: Raise<Rejection>.(State, Input) -> Transition<State, Effect>,
  ) {
    private val stateInvariants = mutableListOf<Pair<String, (State) -> Unit>>()
    private val edgeInvariants = mutableListOf<Pair<String, (StepOutcome<State, Input, Effect, Rejection>) -> Unit>>()
    private val livenessSpecs = mutableListOf<LeadsToSpec<State>>()
    private val fairness = mutableListOf<WeakFairness<State, Input>>()
    private var checkDeadlock: Boolean = false
    private var allowTerminal: (State) -> Boolean = { false }
    private var maxStates: Int = DEFAULT_MAX_STATES
    private var maxTransitions: Int = DEFAULT_MAX_TRANSITIONS
    private var timeout: Duration = DEFAULT_TIMEOUT

    /** Registers a safety invariant checked on the initial state and every newly discovered state. */
    public fun always(
      name: String,
      check: (State) -> Unit,
    ): Builder<State, Input, Effect, Rejection> = apply {
      stateInvariants += name to check
    }

    /**
     * Registers a transition invariant checked on every evaluated `(state, input) -> outcome` edge before
     * state deduplication, including rejected inputs (`Either.Left`) and emitted effects.
     */
    public fun onStep(
      name: String,
      check: (StepOutcome<State, Input, Effect, Rejection>) -> Unit,
    ): Builder<State, Input, Effect, Rejection> = apply {
      edgeInvariants += name to check
    }

    /**
     * Registers a transition invariant checked only on rejected edges (`Either.Left`), giving direct
     * typed access to the `from` state, `input`, and `rejection`.
     */
    public fun onRejected(
      name: String,
      check: (from: State, input: Input, rejection: Rejection) -> Unit,
    ): Builder<State, Input, Effect, Rejection> = onStep(name) { step ->
      if (step.outcome is Either.Left) check(step.from, step.input, step.outcome.value)
    }

    /**
     * Registers a weak-fairness assumption: whenever [enabled] stays true continuously on a cycle,
     * some edge on that cycle must satisfy [taken]. Define one constraint per outstanding request
     * when checking concurrent progress.
     */
    public fun fair(
      name: String,
      enabled: (State) -> Boolean,
      taken: (from: State, input: Input, to: State) -> Boolean,
    ): Builder<State, Input, Effect, Rejection> = apply {
      fairness += WeakFairness(name, enabled, taken)
    }

    /**
     * Registers a temporal liveness property (`trigger ~> goal`): from every reachable state where
     * [trigger] holds, every weakly-fair execution must eventually reach a state where [goal] holds.
     *
     * Assumes progress at non-terminal states (states with outgoing edges do not stutter forever;
     * only terminal states with no outgoing edges are treated as deadlocks).
     */
    public fun leadsTo(
      name: String,
      trigger: (State) -> Boolean,
      goal: (State) -> Boolean,
    ): Builder<State, Input, Effect, Rejection> = apply {
      livenessSpecs += LeadsToSpec(name, trigger, goal)
    }

    /**
     * Fails with [CoreCheckResult.Violated] (`property = "deadlock-free"`) if any reachable state
     * not matching [allowTerminal] has zero accepted transitions (`inputs(state)` is empty or every
     * input is rejected via `Either.Left`).
     */
    public fun deadlockFree(
      allowTerminal: (State) -> Boolean = { false },
    ): Builder<State, Input, Effect, Rejection> = apply {
      checkDeadlock = true
      this.allowTerminal = allowTerminal
    }

    /** Sets the maximum number of distinct states before returning [CoreCheckResult.Inconclusive]. */
    public fun maxStates(limit: Int): Builder<State, Input, Effect, Rejection> = apply {
      require(limit > 0) { "maxStates must be positive" }
      maxStates = limit
    }

    /** Sets the maximum number of transitions before returning [CoreCheckResult.Inconclusive]. */
    public fun maxTransitions(limit: Int): Builder<State, Input, Effect, Rejection> = apply {
      require(limit > 0) { "maxTransitions must be positive" }
      maxTransitions = limit
    }

    /** Sets the wall-clock budget before returning [CoreCheckResult.Inconclusive]. */
    public fun timeout(duration: Duration): Builder<State, Input, Effect, Rejection> = apply {
      require(duration.isPositive()) { "timeout must be positive" }
      timeout = duration
    }

    /** Builds an immutable [CoreModelChecker]. */
    public fun build(): CoreModelChecker<State, Input, Effect, Rejection> = CoreModelChecker(
      initial = initial,
      inputs = inputs,
      reduce = reduce,
      stateInvariants = stateInvariants.toList(),
      edgeInvariants = edgeInvariants.toList(),
      livenessSpecs = livenessSpecs.toList(),
      fairness = fairness.toList(),
      checkDeadlock = checkDeadlock,
      allowTerminal = allowTerminal,
      maxStates = maxStates,
      maxTransitions = maxTransitions,
      timeout = timeout,
    )
  }

  /**
   * Runs breadth-first exploration over all reachable states until the graph is exhausted, a safety
   * invariant fails, or a budget is exceeded.
   */
  public fun check(): CoreCheckResult<State, Input, Effect, Rejection> {
    val startNs = System.nanoTime()
    val timeoutNs = if (timeout.isInfinite()) Long.MAX_VALUE else timeout.inWholeNanoseconds
    val visited = HashMap<State, Pair<State, Input>?>()
    val edges = if (livenessSpecs.isNotEmpty()) HashMap<State, MutableList<Pair<Input, State>>>() else null
    val queue = ArrayDeque<State>()
    var transitions = 0

    fun elapsedMs() = (System.nanoTime() - startNs) / NANOS_PER_MS

    fun reconstructTrace(target: State): List<Input> {
      val reversed = mutableListOf<Input>()
      var current = target
      while (true) {
        val parent = visited[current] ?: break
        reversed += parent.second
        current = parent.first
      }
      reversed.reverse()
      return reversed
    }

    fun checkState(state: State, step: StepOutcome<State, Input, Effect, Rejection>?):
      CoreCheckResult.Violated<State, Input, Effect, Rejection>? {
      for ((name, check) in stateInvariants) {
        try {
          guard(name) { check(state) }
        } catch (t: Throwable) {
          return CoreCheckResult.Violated(
            trace = reconstructTrace(state),
            property = (t as? PropertyViolation)?.property ?: "reducer runs without error",
            state = state,
            lastStep = step,
            cause = t,
            statesExplored = visited.size,
            transitionsExplored = transitions,
            durationMs = elapsedMs(),
          )
        }
      }
      return null
    }

    visited[initial] = null
    queue.addLast(initial)
    checkState(initial, null)?.let { return it }

    while (queue.isNotEmpty()) {
      if (!timeout.isInfinite() && System.nanoTime() - startNs >= timeoutNs) {
        return CoreCheckResult.Inconclusive("timeout ($timeout) exceeded", visited.size, transitions, elapsedMs())
      }
      val current = queue.removeFirst()
      val enabled = try {
        inputs(current)
      } catch (t: Throwable) {
        return CoreCheckResult.Violated(
          trace = reconstructTrace(current),
          property = "inputs generator runs without error",
          state = current,
          lastStep = null,
          cause = t,
          statesExplored = visited.size,
          transitionsExplored = transitions,
          durationMs = elapsedMs(),
        )
      }

      var acceptedCount = 0
      for (input in enabled) {
        if (transitions >= maxTransitions) {
          return CoreCheckResult.Inconclusive("maxTransitions ($maxTransitions) exceeded", visited.size, transitions, elapsedMs())
        }
        transitions++
        val outcome = try {
          either<Rejection, Transition<State, Effect>> { reduce(current, input) }
        } catch (t: Throwable) {
          return CoreCheckResult.Violated(
            trace = reconstructTrace(current) + input,
            property = "reducer runs without error",
            state = current,
            lastStep = null,
            cause = t,
            statesExplored = visited.size,
            transitionsExplored = transitions,
            durationMs = elapsedMs(),
          )
        }
        if (outcome is Either.Right) acceptedCount++
        val step = StepOutcome(current, input, outcome)
        for ((name, check) in edgeInvariants) {
          try {
            guard(name) { check(step) }
          } catch (t: Throwable) {
            return CoreCheckResult.Violated(
              trace = reconstructTrace(current) + input,
              property = (t as? PropertyViolation)?.property ?: "edge check runs without error",
              state = step.nextState,
              lastStep = step,
              cause = t,
              statesExplored = visited.size,
              transitionsExplored = transitions,
              durationMs = elapsedMs(),
            )
          }
        }

        val next = step.nextState
        edges?.getOrPut(current) { mutableListOf() }?.add(input to next)
        if (next !in visited) {
          if (visited.size >= maxStates) {
            return CoreCheckResult.Inconclusive("maxStates ($maxStates) exceeded", visited.size, transitions, elapsedMs())
          }
          visited[next] = current to input
          checkState(next, step)?.let { return it }
          queue.addLast(next)
        }
      }
      if (checkDeadlock && acceptedCount == 0) {
        val allowed = try {
          allowTerminal(current)
        } catch (t: Throwable) {
          return CoreCheckResult.Violated(
            trace = reconstructTrace(current),
            property = "deadlock-free",
            state = current,
            lastStep = null,
            cause = t,
            statesExplored = visited.size,
            transitionsExplored = transitions,
            durationMs = elapsedMs(),
          )
        }
        if (!allowed) {
          val cause = AssertionError("deadlock: no enabled input accepted from state $current")
          return CoreCheckResult.Violated(
            trace = reconstructTrace(current),
            property = "deadlock-free",
            state = current,
            lastStep = null,
            cause = cause,
            statesExplored = visited.size,
            transitionsExplored = transitions,
            durationMs = elapsedMs(),
          )
        }
      }
    }

    if (edges != null) {
      val isTimedOut = { !timeout.isInfinite() && System.nanoTime() - startNs >= timeoutNs }
      for (spec in livenessSpecs) {
        when (val outcome = checkLeadsTo(spec, visited.keys, edges, fairness, isTimedOut, ::reconstructTrace)) {
          LivenessOutcome.Holds -> Unit

          LivenessOutcome.TimedOut ->
            return CoreCheckResult.Inconclusive("timeout ($timeout) exceeded during liveness check", visited.size, transitions, elapsedMs())

          is LivenessOutcome.Violated -> return CoreCheckResult.LivenessViolated(
            property = outcome.property,
            prefix = outcome.prefix,
            cycle = outcome.cycle,
            cycleStartState = outcome.cycleStartState,
            statesExplored = visited.size,
            transitionsExplored = transitions,
            durationMs = elapsedMs(),
          )
        }
      }
    }

    return CoreCheckResult.Exhausted(visited.size, transitions, elapsedMs())
  }

  /**
   * Replays [trace] from [initial], checking every state and edge invariant along the way.
   * Throws [PropertyViolation] (or the reducer exception) on the first violation.
   */
  public fun replay(vararg trace: Input): State {
    var current = initial
    for ((name, check) in stateInvariants) guard(name) { check(current) }
    for (input in trace) {
      val outcome = either<Rejection, Transition<State, Effect>> { reduce(current, input) }
      val step = StepOutcome(current, input, outcome)
      for ((name, check) in edgeInvariants) guard(name) { check(step) }
      current = step.nextState
      for ((name, check) in stateInvariants) guard(name) { check(current) }
    }
    if (checkDeadlock) {
      val accepted = inputs(current).any { input ->
        either<Rejection, Transition<State, Effect>> { reduce(current, input) } is Either.Right
      }
      if (!accepted) {
        guard("deadlock-free") {
          if (!allowTerminal(current)) {
            throw AssertionError("deadlock: no enabled input accepted from state $current")
          }
        }
      }
    }
    return current
  }

  public companion object {
    private const val DEFAULT_MAX_STATES = 50_000
    private const val DEFAULT_MAX_TRANSITIONS = 500_000
    private const val NANOS_PER_MS = 1_000_000L
    private val DEFAULT_TIMEOUT = 10.seconds

    /** Starts building a finite-state safety checker for a pure Arrow `Raise` reducer. */
    public fun <State, Input, Effect, Rejection> forReducer(
      initial: State,
      inputs: (State) -> Iterable<Input>,
      reduce: Raise<Rejection>.(State, Input) -> Transition<State, Effect>,
    ): Builder<State, Input, Effect, Rejection> = Builder(initial, inputs, reduce)

    /** Starts building a finite-state safety checker for a pure Arrow [Either]-returning reducer. */
    public fun <State, Input, Effect, Rejection> forEither(
      initial: State,
      inputs: (State) -> Iterable<Input>,
      reduce: (State, Input) -> Either<Rejection, Transition<State, Effect>>,
    ): Builder<State, Input, Effect, Rejection> = Builder(initial, inputs) { s, i -> reduce(s, i).bind() }
  }
}
