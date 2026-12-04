/*
 * Copyright 2020-2025 Typelevel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package cats.effect
package unsafe

/**
 * Low-level hooks invoked around every contiguous period during which a fiber occupies a thread
 * (a "slice"), and whenever the fiber-local state of the running fiber changes. Intended for
 * profiler and diagnostics integration, e.g. tagging CPU samples per fiber or per request.
 *
 * Hooks are installed per [[IORuntime]], with [[IORuntimeBuilder.addFiberHooks]] or by
 * overriding `fiberHooks` in [[cats.effect.IOApp IOApp]]. They are only called when the JVM is
 * started with the system property `cats.effect.fiberHooks=true`. Without it, installed hooks
 * are ignored (with a warning) and the runloop pays nothing for this feature. Hooks are not
 * supported on Scala.js and Scala Native.
 *
 * This is independent of `cats.effect.trackFiberContext`. That property makes the current
 * fiber's [[IOLocal]] values visible to code running on the thread (see
 * [[IOLocal.unsafeThreadLocal]]). Hooks instead push the fiber's state to the hook at each
 * transition, so they need no current-fiber lookup and work with either setting.
 *
 * Threading guarantees, for a given slice:
 *
 *   - `onResume`, every `onLocalsChange` and `onSuspend` are called on the thread the slice
 *     runs on, in that order.
 *   - Slices on one thread are properly nested: if a fiber is run synchronously from within
 *     another fiber's slice (for example through a synchronous `ExecutionContext`), the inner
 *     slice's `onSuspend` happens before the outer slice continues. Restoring the token
 *     returned by `onResume` therefore restores the outer slice's state.
 *   - `onSuspend` may run after the fiber has already been resumed on another thread. It must
 *     only restore thread-local state and must not touch any state associated with the fiber.
 *
 * The [[FiberLocals]] passed to `onResume` and `onLocalsChange` is the running fiber's state.
 * It is only valid for the duration of the call: retaining it and reading it later is unsafe.
 *
 * All methods are called on the hot path of the runloop and must be cheap, non-blocking, and
 * must not throw. Implementations are responsible for containing and reporting any failures,
 * and for keeping their external or thread-local state consistent if an operation fails.
 *
 * The runtime does not catch hook exceptions or recover from them. Throwing violates this
 * contract: a fiber may be left incomplete, subsequent callbacks and cleanup may be skipped,
 * and thread-local state may remain installed. Such exceptions are not guaranteed to become
 * ordinary IO errors that can be handled by the application.
 */
abstract class FiberHooks {

  /**
   * The fiber is about to run on the current thread. Returns a token describing the thread's
   * state before this fiber was activated (`null` if there is nothing to restore), which is
   * passed to the matching [[onSuspend]].
   */
  def onResume(locals: FiberLocals): AnyRef

  /**
   * The local state of the running fiber was replaced (e.g. by `IOLocal#set`). Called on the
   * fiber's thread, between [[onResume]] and [[onSuspend]].
   */
  def onLocalsChange(locals: FiberLocals): Unit

  /**
   * The fiber is leaving the current thread. Must restore the thread to the state described by
   * the token returned from the matching [[onResume]].
   */
  def onSuspend(token: AnyRef): Unit
}

object FiberHooks {

  /**
   * Composes hooks once at installation: resume and changes in order, suspend in reverse. A
   * single hook is used directly, two hooks use direct dispatch, and larger compositions use an
   * array. Token storage is allocated only if a callback returns a non-null token. Like
   * individual hooks, the composition relies on all callbacks returning normally.
   */
  private[effect] def compose(hooks: List[FiberHooks]): FiberHooks =
    hooks match {
      case Nil => null
      case h :: Nil => h
      case first :: second :: Nil => new Pair(first, second)
      case hs => new Composite(hs.toArray)
    }

  private final class Pair(first: FiberHooks, second: FiberHooks) extends FiberHooks {
    def onResume(locals: FiberLocals): AnyRef = {
      val firstToken = first.onResume(locals)
      val secondToken = second.onResume(locals)
      if ((firstToken eq null) && (secondToken eq null)) null
      else new PairToken(firstToken, secondToken)
    }

    def onLocalsChange(locals: FiberLocals): Unit = {
      first.onLocalsChange(locals)
      second.onLocalsChange(locals)
    }

    def onSuspend(token: AnyRef): Unit =
      if (token eq null) {
        second.onSuspend(null)
        first.onSuspend(null)
      } else {
        val tokens = token.asInstanceOf[PairToken]
        second.onSuspend(tokens.second)
        first.onSuspend(tokens.first)
      }
  }

  private final class PairToken(val first: AnyRef, val second: AnyRef)

  private final class Composite(hooks: Array[FiberHooks]) extends FiberHooks {
    def onResume(locals: FiberLocals): AnyRef = {
      var tokens: Array[AnyRef] = null
      var i = 0
      while (i < hooks.length) {
        val token = hooks(i).onResume(locals)
        if (token ne null) {
          if (tokens eq null) tokens = new Array[AnyRef](hooks.length)
          tokens(i) = token
        }
        i += 1
      }
      tokens
    }

    def onLocalsChange(locals: FiberLocals): Unit = {
      var i = 0
      while (i < hooks.length) {
        hooks(i).onLocalsChange(locals)
        i += 1
      }
    }

    def onSuspend(token: AnyRef): Unit = {
      val tokens = token.asInstanceOf[Array[AnyRef]]
      var i = hooks.length - 1
      while (i >= 0) {
        hooks(i).onSuspend(if (tokens eq null) null else tokens(i))
        i -= 1
      }
    }
  }
}

/**
 * Read-only view of the fiber-local state of the running fiber. Only valid during the
 * [[FiberHooks]] call it is passed to.
 */
trait FiberLocals {
  def getLocal[A](local: IOLocal[A]): A
}
