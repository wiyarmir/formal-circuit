package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.raise.either
import com.slack.circuit.runtime.Navigator
import com.slack.circuit.runtime.screen.PopResult
import com.slack.circuit.runtime.screen.Screen
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TestDoublesTest {
  private data class DummyScreen(val name: String) : Screen
  private data class DummyResult(val ok: Boolean) : PopResult

  @Test
  fun `DeferredCall gates Arrow Either success and failure and counts invocations`() {
    class Env {
      val call = DeferredCall<String, Int>()
      var observed: Either<String, Int>? = null
    }

    val okResult = SuspendModelChecker.forCode { Env() }
      .action("Invoke", repeat = 2) { it.observed = it.call.await() }
      .action("Succeed") { it.call.succeed(42) }
      .eventually("got Right(42)") {
        assertEquals(2, it.call.invocations)
        assertTrue(it.call.isCompleted)
        assertEquals(Either.Right(42), it.observed)
      }
      .build()
      .check()
    okResult.assertPassed()

    val errResult = SuspendModelChecker.forCode { Env() }
      .action("Invoke") { it.observed = it.call.await() }
      .action("Fail") { it.call.fail("boom") }
      .eventually("got Left(boom)") {
        assertEquals(Either.Left("boom"), it.observed)
      }
      .build()
      .check()
    errResult.assertPassed()
  }

  @Test
  fun `RecordingNavigator tracks goTo, pop, resetRoot and back stack`() {
    val home = DummyScreen("home")
    val detail = DummyScreen("detail")
    val login = DummyScreen("login")
    val nav = RecordingNavigator(home)

    assertEquals(home, nav.peek())
    assertEquals(listOf(home), nav.peekBackStack())

    assertTrue(nav.goTo(detail))
    assertEquals(detail, nav.peek())
    assertEquals(listOf(detail, home), nav.peekBackStack())
    assertEquals(listOf(detail), nav.goTos)

    val popped = nav.pop(DummyResult(true))
    assertEquals(detail, popped)
    assertEquals(home, nav.peek())
    assertEquals(listOf<PopResult?>(DummyResult(true)), nav.pops)

    nav.goTo(detail)
    val old = nav.resetRoot(login, Navigator.StateOptions.Default)
    assertEquals(listOf(detail, home), old)
    assertEquals(login, nav.peek())
    assertEquals(listOf(login), nav.resetRoots)

    assertEquals(login, nav.pop())
    assertNull(nav.peek())
    assertNull(nav.pop())
  }

  @Test
  fun `CoreCheckResult toEither composes with Arrow either`() {
    val composed = either {
      val first = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
        initial = 0,
        inputs = { s -> if (s < 2) listOf(1) else emptyList() },
        reduce = { s, d -> Transition(s + d) },
      ).build().check().toEither().bind()
      val second = CoreModelChecker.forReducer<Int, Int, Unit, Nothing>(
        initial = 0,
        inputs = { listOf(1) },
        reduce = { s, d -> Transition(s + d) },
      ).maxStates(2).build().check().toEither().bind()
      first.statesExplored + second.statesExplored
    }
    assertIs<CoreCheckResult.Inconclusive<Int, Int, Unit, Nothing>>(
      assertIs<Either.Left<CoreCheckResult.Incomplete<Int, Int, Unit, Nothing>>>(composed).value,
    )
  }
}
