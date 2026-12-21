package es.wiyarmir.circuit

import arrow.core.Either
import arrow.core.left
import arrow.core.right
import com.slack.circuit.runtime.Navigator
import com.slack.circuit.runtime.navigation.NavStackList
import com.slack.circuit.runtime.screen.PopResult
import com.slack.circuit.runtime.screen.Screen
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger

/**
 * Arrow [Either]-typed suspend call gate for test environments used with [CircuitModelChecker] or
 * [SuspendModelChecker].
 *
 * Replaces raw `CompletableDeferred<Either<E, A>>` boilerplate in fake repositories and tracks how many
 * times the gated call was entered via [invocations].
 */
public class DeferredCall<E, A> {
  private val deferred = CompletableDeferred<Either<E, A>>()
  private val invocationCount = AtomicInteger(0)

  /** Number of times [await] has been called on this gate. */
  public val invocations: Int
    get() = invocationCount.get()

  /** `true` once [succeed], [fail], or [complete] has resolved this gate. */
  public val isCompleted: Boolean
    get() = deferred.isCompleted

  /** Suspends until resolved by [succeed], [fail], or [complete], incrementing [invocations]. */
  public suspend fun await(): Either<E, A> {
    invocationCount.incrementAndGet()
    return deferred.await()
  }

  /** Resolves this gate with [Either.Right] of [value]. Returns `true` if this call completed the gate. */
  public fun succeed(value: A): Boolean = deferred.complete(value.right())

  /** Resolves this gate with [Either.Left] of [error]. Returns `true` if this call completed the gate. */
  public fun fail(error: E): Boolean = deferred.complete(error.left())

  /** Resolves this gate with [result]. Returns `true` if this call completed the gate. */
  public fun complete(result: Either<E, A>): Boolean = deferred.complete(result)
}

/**
 * Synchronous, non-suspending [Navigator] for [CircuitModelChecker] environments.
 *
 * Records every [goTo], [pop], and [resetRoot] call without channel backpressure, and maintains an
 * in-memory back stack so presenters that inspect [peek] or [peekBackStack] see consistent state.
 * [resetRoot] ignores [Navigator.StateOptions], history traversal ([forward]/[backward]) is unsupported
 * (always returns `false`), and [peekNavStack] returns `null`.
 */
public class RecordingNavigator(initialScreen: Screen? = null) : Navigator {
  private val stack = ArrayDeque<Screen>().apply { if (initialScreen != null) addLast(initialScreen) }
  private val recordedGoTos = mutableListOf<Screen>()
  private val recordedPops = mutableListOf<PopResult?>()
  private val recordedResetRoots = mutableListOf<Screen>()

  /** Screens passed to [goTo], in call order. */
  public val goTos: List<Screen>
    get() = recordedGoTos

  /** Results passed to [pop], in call order (`null` when popped without a result). */
  public val pops: List<PopResult?>
    get() = recordedPops

  /** Root screens passed to [resetRoot], in call order. */
  public val resetRoots: List<Screen>
    get() = recordedResetRoots

  override fun goTo(screen: Screen): Boolean {
    recordedGoTos += screen
    stack.addLast(screen)
    return true
  }

  override fun forward(): Boolean = false

  override fun backward(): Boolean = false

  override fun pop(result: PopResult?): Screen? {
    recordedPops += result
    return if (stack.isEmpty()) null else stack.removeLast()
  }

  override fun resetRoot(newRoot: Screen, options: Navigator.StateOptions): List<Screen> {
    recordedResetRoots += newRoot
    val old = peekBackStack()
    stack.clear()
    stack.addLast(newRoot)
    return old
  }

  override fun peek(): Screen? = stack.lastOrNull()

  override fun peekBackStack(): List<Screen> = stack.reversed()

  override fun peekNavStack(): NavStackList<Screen>? = null
}
