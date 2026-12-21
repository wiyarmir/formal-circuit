package com.wiyarmir.formalcircuit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.slack.circuit.runtime.CircuitUiState
import com.slack.circuit.runtime.presenter.Presenter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CheckerBehaviourTest {
  data class Count(val n: Int, val sink: () -> Unit = {}) : CircuitUiState

  class Env {
    val go = CompletableDeferred<Unit>()
    var effect = 0
  }

  /** A tap emits 1 with the side effect set; an effect keyed on 1 then clears it and emits 2. */
  class Counter(private val env: Env) : Presenter<Count> {
    @Composable
    override fun present(): Count {
      var n by remember { mutableIntStateOf(0) }
      LaunchedEffect(n) {
        if (n == 1) {
          env.effect = 0
          n = 2
        }
      }
      return Count(n) {
        env.effect = 1
        n = 1
      }
    }
  }

  @Test
  fun `invariants see each state with Env as it was at emission`() {
    val result = CircuitModelChecker.forPresenter(::Env, ::Counter)
      .action("Tap") { _, s -> s.sink() }
      .invariant("effect only while counting") { env, s -> check(s.n != 1 || env.effect == 1) }
      .eventually("saw the middle state") { _, history ->
        assertEquals(listOf(0, 1, 2), history.map { it.n }.distinct())
      }
      .build().check()
    assertEquals(null, result.failure, result.failure?.toString())
  }

  @Test
  fun `a crash in a presenter coroutine fails the run`() {
    val result = CircuitModelChecker.forPresenter(::Env) { env ->
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          LaunchedEffect(Unit) { env.go.await(); error("boom") }
          return Count(0)
        }
      }
    }
      .action("Go") { env, _ -> env.go.complete(Unit) }
      .build().check()
    val failure = assertNotNull(result.failure)
    assertEquals(listOf("Go"), failure.trace)
    assertTrue(generateSequence(failure.cause) { it.cause }.any { it.message == "boom" }, failure.toString())
  }

  @Test
  fun `a presenter that never goes idle fails instead of hanging`() {
    val result = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          LaunchedEffect(Unit) { while (true) yield() }
          return Count(0)
        }
      }
    }
      .build().check()
    assertEquals("settles", assertNotNull(result.failure).property)
  }

  @Test
  fun `presenter delays never fire`() {
    val result = CircuitModelChecker.forPresenter(::Env) {
      object : Presenter<Count> {
        @Composable
        override fun present(): Count {
          var n by remember { mutableIntStateOf(0) }
          LaunchedEffect(Unit) { delay(1); n = 1 }
          return Count(n)
        }
      }
    }
      .action("Wait") { _, _ -> Thread.sleep(50) }
      .invariant("still 0") { _, s -> assertEquals(0, s.n) }
      .build().check()
    assertEquals(null, result.failure, result.failure?.toString())
  }
}
