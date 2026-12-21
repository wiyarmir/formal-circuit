package com.wiyarmir.formalcircuit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.coroutines.resume
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sign-out race without a presenter: a credentials store in front of a callback SDK. */
class SignOutStoreTest {
  /** Like a callback SDK: no cancel handler, and it saves the refreshed token when the reply lands. */
  class FakeSdk(private val io: CoroutineScope) {
    var stored: String? = "token-1"
    val httpReply = CompletableDeferred<String>()

    suspend fun refresh(): String = suspendCancellableCoroutine { c ->
      io.launch {
        val fresh = httpReply.await()
        stored = fresh
        if (c.isActive) c.resume(fresh)
      }
    }
  }

  class Store(private val sdk: FakeSdk, private val waitForSdk: Boolean) {
    private val mutex = Mutex()
    var signingOut = false

    suspend fun refresh() {
      if (signingOut) return
      mutex.withLock {
        if (signingOut) return
        // The fix: once the SDK call has started, the lock is held until it ends, even if the caller is cancelled.
        if (waitForSdk) withContext(NonCancellable) { sdk.refresh() } else sdk.refresh()
      }
    }

    suspend fun clear() = mutex.withLock { sdk.stored = null }
  }

  class Env(io: CoroutineScope, waitForSdk: Boolean) {
    val sdk = FakeSdk(io)
    val store = Store(sdk, waitForSdk)
    val session = CoroutineScope(io.coroutineContext + Job(io.coroutineContext[Job]))
    var signedOut = false
  }

  private fun checker(waitForSdk: Boolean) = SuspendModelChecker.forCode { Env(it, waitForSdk) }
    .action("Refresh") { env -> env.session.launch { env.store.refresh() } }
    .action("SignOut") { env ->
      env.store.signingOut = true
      env.session.cancel()
      env.store.clear()
      env.signedOut = true
    }
    .action("HttpReplies") { env -> env.sdk.httpReply.complete("token-2") }
    .invariant("no credentials after sign-out") { env -> if (env.signedOut) assertNull(env.sdk.stored) }
    .eventually("signed out with nothing stored") { env ->
      assertTrue(env.signedOut)
      assertNull(env.sdk.stored)
    }
    .build()

  @Test
  fun `releasing the lock on cancel lets the SDK save after clear`() {
    val c = checker(waitForSdk = false)
    val result = c.check()
    val failure = assertNotNull(result.failure)
    println("store race: ${result.runs} runs, ${result.durationMs} ms\n$failure")
    assertEquals("no credentials after sign-out", failure.property)
    assertEquals(listOf("Refresh", "SignOut", "HttpReplies"), failure.trace)
    val violation = assertThrows<PropertyViolation> { c.replay(*failure.trace.toTypedArray()) }
    assertEquals("no credentials after sign-out", violation.property)
  }

  @Test
  fun `holding the lock until the SDK returns holds over every ordering`() {
    val result = checker(waitForSdk = true).check()
    println("store fixed: ${result.runs} runs, ${result.completeOrderings} full orderings, ${result.durationMs} ms")
    assertNull(result.failure, result.failure?.toString())
    assertEquals(6, result.completeOrderings)
  }

  @Test
  fun `cancelling the environment scope still runs subsequent actions`() {
    class CancelEnv(val scope: CoroutineScope) {
      var ranAfterCancel = false
    }
    val result = SuspendModelChecker.forCode(::CancelEnv)
      .action("CancelEnv") { env -> env.scope.cancel() }
      .action("LaterAction") { env -> env.ranAfterCancel = true }
      .eventually("later action ran") { env -> assertTrue(env.ranAfterCancel) }
      .build()
      .check()
    assertNull(result.failure, result.failure?.toString())
    assertEquals(2, result.completeOrderings)
  }

  @Test
  fun `exception during teardown cleanup is surfaced as a failure`() {
    val result = SuspendModelChecker.forCode { it }
      .action("CleanupCrash") {
        try {
          awaitCancellation()
        } finally {
          error("cleanup boom")
        }
      }
      .build()
      .check()
    val failure = assertNotNull(result.failure)
    assertTrue(
      generateSequence(failure.cause) { it.cause }.any { it.message == "cleanup boom" },
      failure.toString(),
    )
  }
}
