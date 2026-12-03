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

import scala.concurrent.ExecutionContext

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
 * transition, so they need no thread-local lookups and work with either setting.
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
 * All methods are called on the hot path of the runloop and should be cheap and non-blocking. A
 * non-fatal exception thrown by a hook is reported to the runtime's compute `reportFailure` and
 * does not affect the fiber. If `onResume` throws, the matching `onSuspend` of that hook is not
 * called.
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
   * Composes several hooks into one: `onResume` and `onLocalsChange` in the given order,
   * `onSuspend` in reverse order. Returns `null` for no hooks and the hook itself for one.
   */
  private[effect] def compose(hooks: List[FiberHooks], ec: ExecutionContext): FiberHooks =
    hooks match {
      case Nil => null
      case h :: Nil => h
      case hs => new Composite(hs.toArray, ec)
    }

  private[this] val ResumeFailed: AnyRef = new AnyRef

  private final class Composite(hooks: Array[FiberHooks], ec: ExecutionContext)
      extends FiberHooks {

    def onResume(locals: FiberLocals): AnyRef = {
      val tokens = new Array[AnyRef](hooks.length)
      var i = 0
      while (i < hooks.length) {
        tokens(i) =
          try hooks(i).onResume(locals)
          catch {
            case t if UnsafeNonFatal(t) =>
              ec.reportFailure(t)
              ResumeFailed
          }
        i += 1
      }
      tokens
    }

    def onLocalsChange(locals: FiberLocals): Unit = {
      var i = 0
      while (i < hooks.length) {
        try hooks(i).onLocalsChange(locals)
        catch {
          case t if UnsafeNonFatal(t) => ec.reportFailure(t)
        }
        i += 1
      }
    }

    def onSuspend(token: AnyRef): Unit = {
      val tokens = token.asInstanceOf[Array[AnyRef]]
      var i = hooks.length - 1
      while (i >= 0) {
        val tok = tokens(i)
        if (tok ne ResumeFailed) {
          try hooks(i).onSuspend(tok)
          catch {
            case t if UnsafeNonFatal(t) => ec.reportFailure(t)
          }
        }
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
