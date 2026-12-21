package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.ensure
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

class EquivalenceTest {
  private data class RefState(val count: Int = 0, val locked: Boolean = false)
  private data class CandState(val clicks: Int = 0, val frozen: Boolean = false)
  private data class Obs(val count: Int, val locked: Boolean)

  private enum class Input { Inc, Lock }

  private fun Raise<String>.refReduce(s: RefState, i: Input): Transition<RefState, String> = when (i) {
    Input.Inc -> {
      ensure(!s.locked) { "locked" }
      if (s.count >= 2) Transition(s, listOf("capped")) else Transition(s.copy(count = s.count + 1), listOf("inc"))
    }

    Input.Lock -> Transition(s.copy(locked = true))
  }

  private fun Raise<String>.candEquivalent(s: CandState, i: Input): Transition<CandState, String> = when (i) {
    Input.Inc -> {
      ensure(!s.frozen) { "locked" }
      if (s.clicks == 2) {
        Transition(s, listOf("capped"))
      } else {
        Transition(s.copy(clicks = s.clicks + 1), listOf("inc"))
      }
    }

    Input.Lock -> Transition(s.copy(frozen = true))
  }

  private fun Raise<String>.candBuggyEffect(s: CandState, i: Input): Transition<CandState, String> = when (i) {
    Input.Inc -> {
      ensure(!s.frozen) { "locked" }
      if (s.clicks == 2) {
        // Bug: drops "capped" effect at boundary
        Transition(s)
      } else {
        Transition(s.copy(clicks = s.clicks + 1), listOf("inc"))
      }
    }

    Input.Lock -> Transition(s.copy(frozen = true))
  }

  @Test
  fun `equivalent rewrite with different internal representation passes checkEquivalence`() {
    val result = checkEquivalence(
      referenceInitial = RefState(),
      candidateInitial = CandState(),
      inputs = { _, _ -> Input.entries },
      reduceReference = { s, i -> refReduce(s, i) },
      reduceCandidate = { s, i -> candEquivalent(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
    )
    val eq = result.assertEquivalent()
    assertEquals(6, eq.statePairsExplored)
    assertIs<Either.Right<EquivalenceResult.Equivalent<Input, Obs, String, String>>>(result.toEither())
  }

  @Test
  fun `divergent rewrite returns shortest distinguishing trace`() {
    val result = checkEquivalence(
      referenceInitial = RefState(),
      candidateInitial = CandState(),
      inputs = { _, _ -> Input.entries },
      reduceReference = { s, i -> refReduce(s, i) },
      reduceCandidate = { s, i -> candBuggyEffect(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
    )
    val diverged = assertIs<EquivalenceResult.Diverged<Input, Obs, String, String>>(result)
    assertEquals(listOf(Input.Inc, Input.Inc, Input.Inc), diverged.trace)
    assertEquals(Input.Inc, diverged.divergingInput)
    assertFailsWith<AssertionError> { result.assertEquivalent() }
  }

  @Test
  fun `initial observation mismatch and budget exhaustion are reported honestly`() {
    val initMismatch = checkEquivalence(
      referenceInitial = RefState(count = 0),
      candidateInitial = CandState(clicks = 1),
      inputs = { _, _ -> Input.entries },
      reduceReference = { s, i -> refReduce(s, i) },
      reduceCandidate = { s, i -> candEquivalent(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
    )
    val div = assertIs<EquivalenceResult.Diverged<Input, Obs, String, String>>(initMismatch)
    assertTrue(div.trace.isEmpty())

    val inconclusive = checkEquivalence(
      referenceInitial = RefState(),
      candidateInitial = CandState(),
      inputs = { _, _ -> Input.entries },
      reduceReference = { s, i -> refReduce(s, i) },
      reduceCandidate = { s, i -> candEquivalent(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
      maxStatePairs = 2,
    )
    assertIs<EquivalenceResult.Inconclusive<Input, Obs, String, String>>(inconclusive)
    assertFailsWith<AssertionError> { inconclusive.assertEquivalent() }

    val timedOut = checkEquivalence(
      referenceInitial = RefState(),
      candidateInitial = CandState(),
      inputs = { _, _ -> listOf(Input.Inc) },
      reduceReference = { s, i ->
        Thread.sleep(2)
        refReduce(s, i)
      },
      reduceCandidate = { s, i -> candEquivalent(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
      timeout = 1.nanoseconds,
    )
    assertIs<EquivalenceResult.Inconclusive<Input, Obs, String, String>>(timedOut)

    val infOk = checkEquivalence(
      referenceInitial = RefState(),
      candidateInitial = CandState(),
      inputs = { _, _ -> Input.entries },
      reduceReference = { s, i -> refReduce(s, i) },
      reduceCandidate = { s, i -> candEquivalent(s, i) },
      observeReference = { Obs(it.count, it.locked) },
      observeCandidate = { Obs(it.clicks, it.frozen) },
      timeout = Duration.INFINITE,
    )
    infOk.assertEquivalent()

    val nullInputDiv = checkEquivalence<Int, Int, Int?, Int, Unit, Nothing>(
      referenceInitial = 0,
      candidateInitial = 0,
      inputs = { _, _ -> listOf(null) },
      reduceReference = { s, _ -> Transition(s + 1) },
      reduceCandidate = { s, _ -> Transition(s) },
      observeReference = { it },
      observeCandidate = { it },
    )
    val d = assertIs<EquivalenceResult.Diverged<Int?, Int, Unit, Nothing>>(nullInputDiv)
    assertTrue(d.toString().contains("Reducers diverged after null"))
  }
}
