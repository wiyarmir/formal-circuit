package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Observable step output of one side (reference or candidate) during [checkEquivalence]. */
public data class ObservedStep<Obs, Effect, Rejection>(
  public val outcome: Either<Rejection, Pair<Obs, List<Effect>>>,
)

/** Result of a bounded observational equivalence check between a reference and candidate Arrow reducer. */
public sealed interface EquivalenceResult<Input, Obs, Effect, Rejection> {
  /** Number of distinct reachable `(RefState, CandState)` pairs explored. */
  public val statePairsExplored: Int

  /** Number of transitions compared. */
  public val transitionsExplored: Int

  /** Wall-clock time spent in milliseconds. */
  public val durationMs: Long

  /** Non-equivalent or incomplete result ([Diverged] or [Inconclusive]). */
  public sealed interface NotEquivalent<Input, Obs, Effect, Rejection> :
    EquivalenceResult<Input, Obs, Effect, Rejection>

  /** Converts this result into an Arrow [Either]: [Either.Right] on [Equivalent], [Either.Left] otherwise. */
  public fun toEither(): Either<
    NotEquivalent<Input, Obs, Effect, Rejection>,
    Equivalent<Input, Obs, Effect, Rejection>,
    > = when (this) {
    is Equivalent -> Either.Right(this)
    is NotEquivalent -> Either.Left(this)
  }

  /** Returns this result as [Equivalent], or throws an [AssertionError] with the shortest distinguishing trace. */
  public fun assertEquivalent(): Equivalent<Input, Obs, Effect, Rejection> = when (this) {
    is Equivalent -> this
    is Diverged -> throw AssertionError(toString())
    is Inconclusive -> throw AssertionError(toString())
  }

  /**
   * Reference and candidate agreed on initial observation, rejections, emitted effects, and next
   * observations across every reachable state pair within the declared finite input domain.
   */
  public class Equivalent<Input, Obs, Effect, Rejection>(
    override val statePairsExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : EquivalenceResult<Input, Obs, Effect, Rejection> {
    override fun toString(): String =
      "Equivalent(statePairs=$statePairsExplored, transitions=$transitionsExplored, durationMs=$durationMs)"
  }

  /**
   * Reference and candidate diverged on [trace] (empty when initial observations differed).
   *
   * @property trace Shortest input sequence witnessing the divergence (includes [divergingInput] when non-null).
   * @property divergingInput The input on which the two reducers disagreed, or `null` if initial states differed.
   * @property referenceStep Observable output from the reference reducer (or `null` if initial states differed).
   * @property candidateStep Observable output from the candidate reducer (or `null` if initial states differed).
   * @property referenceInitial Initial observation of the reference reducer.
   * @property candidateInitial Initial observation of the candidate reducer.
   */
  public class Diverged<Input, Obs, Effect, Rejection>(
    public val trace: List<Input>,
    public val divergingInput: Input?,
    public val referenceStep: ObservedStep<Obs, Effect, Rejection>?,
    public val candidateStep: ObservedStep<Obs, Effect, Rejection>?,
    public val referenceInitial: Obs,
    public val candidateInitial: Obs,
    override val statePairsExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : NotEquivalent<Input, Obs, Effect, Rejection> {
    override fun toString(): String = buildString {
      if (trace.isEmpty()) {
        appendLine("Initial observations diverged:")
        appendLine("reference: $referenceInitial")
        append("candidate: $candidateInitial")
      } else {
        appendLine("Reducers diverged after ${trace.joinToString(" → ")}:")
        appendLine("reference: $referenceStep")
        append("candidate: $candidateStep")
      }
    }
  }

  /** Exploration hit a state-pair, transition, or time budget before finishing; never a pass. */
  public class Inconclusive<Input, Obs, Effect, Rejection>(
    public val reason: String,
    override val statePairsExplored: Int,
    override val transitionsExplored: Int,
    override val durationMs: Long,
  ) : NotEquivalent<Input, Obs, Effect, Rejection> {
    override fun toString(): String =
      "Inconclusive($reason; statePairs=$statePairsExplored, transitions=$transitionsExplored, durationMs=$durationMs)"
  }
}

private const val DEFAULT_MAX_STATE_PAIRS = 10_000
private const val DEFAULT_MAX_EQ_TRANSITIONS = 100_000
private const val EQ_TIMEOUT_POLL_INTERVAL = 256

/**
 * Checks bounded observational equivalence between a [referenceInitial]/[reduceReference] reducer and a
 * rewritten [candidateInitial]/[reduceCandidate] reducer via breadth-first product exploration.
 *
 * Compares initial observations and, on every reachable `(RefState, CandState)` pair and every input
 * returned by [inputs], compares acceptance/rejection (`Either.Left` vs `Either.Right`), emitted effects,
 * and next observations. Returns the shortest distinguishing trace on divergence, or
 * [EquivalenceResult.Inconclusive] if a budget is exceeded. Uncaught exceptions thrown by reducers or
 * observers propagate directly; only Arrow `Raise` rejections are captured as `Either.Left`.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod")
public fun <RefState, CandState, Input, Obs, Effect, Rejection> checkEquivalence(
  referenceInitial: RefState,
  candidateInitial: CandState,
  inputs: (RefState, CandState) -> Iterable<Input>,
  reduceReference: Raise<Rejection>.(RefState, Input) -> Transition<RefState, Effect>,
  reduceCandidate: Raise<Rejection>.(CandState, Input) -> Transition<CandState, Effect>,
  observeReference: (RefState) -> Obs,
  observeCandidate: (CandState) -> Obs,
  maxStatePairs: Int = DEFAULT_MAX_STATE_PAIRS,
  maxTransitions: Int = DEFAULT_MAX_EQ_TRANSITIONS,
  timeout: Duration = 10.seconds,
): EquivalenceResult<Input, Obs, Effect, Rejection> {
  require(maxStatePairs > 0) { "maxStatePairs must be positive" }
  require(maxTransitions > 0) { "maxTransitions must be positive" }
  require(timeout.isPositive()) { "timeout must be positive" }

  val startNs = System.nanoTime()
  val timeoutNs = if (timeout.isFinite()) timeout.inWholeNanoseconds else Long.MAX_VALUE
  fun elapsedNs() = System.nanoTime() - startNs
  fun elapsedMs() = elapsedNs() / 1_000_000
  fun timedOut() = timeout.isFinite() && elapsedNs() >= timeoutNs

  val refInitObs = observeReference(referenceInitial)
  val candInitObs = observeCandidate(candidateInitial)
  if (refInitObs != candInitObs) {
    return EquivalenceResult.Diverged(
      trace = emptyList(),
      divergingInput = null,
      referenceStep = null,
      candidateStep = null,
      referenceInitial = refInitObs,
      candidateInitial = candInitObs,
      statePairsExplored = 1,
      transitionsExplored = 0,
      durationMs = elapsedMs(),
    )
  }

  val initialPair = referenceInitial to candidateInitial
  val visited = HashMap<Pair<RefState, CandState>, Pair<Pair<RefState, CandState>, Input>?>(
    minOf(maxStatePairs, 1024),
  )
  visited[initialPair] = null
  val queue = ArrayDeque<Pair<RefState, CandState>>()
  queue.addLast(initialPair)

  fun reconstructTrace(pair: Pair<RefState, CandState>, lastInput: Input): List<Input> {
    val rev = mutableListOf(lastInput)
    var cur = pair
    while (true) {
      val parent = visited[cur] ?: break
      rev += parent.second
      cur = parent.first
    }
    rev.reverse()
    return rev
  }

  var transitions = 0
  while (queue.isNotEmpty()) {
    val pair = queue.removeFirst()
    val (refState, candState) = pair
    for (input in inputs(refState, candState)) {
      if (transitions % EQ_TIMEOUT_POLL_INTERVAL == 0 && timedOut()) {
        return EquivalenceResult.Inconclusive("timeout ($timeout) exceeded", visited.size, transitions, elapsedMs())
      }
      if (transitions >= maxTransitions) {
        return EquivalenceResult.Inconclusive(
          "maxTransitions ($maxTransitions) exceeded",
          visited.size,
          transitions,
          elapsedMs(),
        )
      }
      transitions++

      val refRes = either { reduceReference(refState, input) }
      val candRes = either { reduceCandidate(candState, input) }

      val refObsStep = ObservedStep(refRes.map { observeReference(it.state) to it.effects })
      val candObsStep = ObservedStep(candRes.map { observeCandidate(it.state) to it.effects })
      if (refObsStep != candObsStep) {
        return EquivalenceResult.Diverged(
          trace = reconstructTrace(pair, input),
          divergingInput = input,
          referenceStep = refObsStep,
          candidateStep = candObsStep,
          referenceInitial = refInitObs,
          candidateInitial = candInitObs,
          statePairsExplored = visited.size,
          transitionsExplored = transitions,
          durationMs = elapsedMs(),
        )
      }

      val nextRef = refRes.fold(ifLeft = { refState }, ifRight = { it.state })
      val nextCand = candRes.fold(ifLeft = { candState }, ifRight = { it.state })
      val nextPair = nextRef to nextCand
      if (nextPair !in visited) {
        if (visited.size >= maxStatePairs) {
          return EquivalenceResult.Inconclusive(
            "maxStatePairs ($maxStatePairs) exceeded",
            visited.size,
            transitions,
            elapsedMs(),
          )
        }
        visited[nextPair] = pair to input
        queue.addLast(nextPair)
      }
    }
  }

  if (timedOut()) {
    return EquivalenceResult.Inconclusive("timeout ($timeout) exceeded", visited.size, transitions, elapsedMs())
  }
  return EquivalenceResult.Equivalent(visited.size, transitions, elapsedMs())
}
