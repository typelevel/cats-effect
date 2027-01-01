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

import org.typelevel.scalaccompat.annotation._

/**
 * Hooks for fiber execution slices and changes to [[IOLocal]] state. A slice is a contiguous
 * period of execution on one thread.
 *
 * Register hooks through [[IORuntimeBuilder.addFiberHooks]] or `IOApp.fiberHooks`. Hooks are
 * independent of `cats.effect.trackFiberContext`.
 *
 * Each slice calls `onResume`, zero or more `onLocalsChange` callbacks, then `onSuspend` on the
 * same thread. The resume token, including `null`, is passed to the matching suspend callback.
 * Slices can nest on one thread, so `onSuspend` must restore the previous thread state.
 *
 * A fiber may resume on another thread before its previous `onSuspend` completes. Cleanup must
 * use the token, not the fiber's current state. The read-only [[FiberLocals]] view is valid
 * only during the callback receiving it. Its identity may be retained to associate external
 * state with the fiber; retaining it does not permit reading locals outside callbacks.
 *
 * Callbacks must be cheap, non-blocking, and must not throw. Implementations must contain their
 * own failures: the runtime does not recover from hook exceptions, which can leave a fiber
 * incomplete and thread state unrestored.
 */
abstract class FiberHooks {

  /**
   * Called before the slice starts. Returns a token for restoring thread state in
   * [[onSuspend]]; `null` is valid.
   */
  def onResume(locals: FiberLocals): AnyRef

  /**
   * Called after each change to the fiber's local state. Locals can only change while the fiber
   * is running, so every change is reported, always between [[onResume]] and [[onSuspend]].
   *
   * Locals inherited from the parent fiber are not reported as a change: they are already
   * visible in [[onStart]] and [[onResume]].
   */
  def onLocalsChange(locals: FiberLocals): Unit

  /**
   * Called after the slice ends. Restore the thread state from the matching [[onResume]] token.
   */
  def onSuspend(token: AnyRef): Unit

  /**
   * Called once on the creating thread after inheriting locals and before scheduling. Applies
   * to roots, `start`, and both `racePair` children. Receives the same read-only object as
   * execution callbacks for this fiber. The default implementation does nothing.
   */
  @nowarn212
  def onStart(locals: FiberLocals): Unit = ()
}

object FiberHooks {

  // Resume and changes run in registration order; suspend runs in reverse.
  private[effect] def compose(hooks: List[FiberHooks]): FiberHooks =
    hooks match {
      case Nil => Noop
      case h :: Nil => h
      case first :: second :: Nil => new Pair(first, second)
      case hs => new Composite(hs.toArray)
    }

  // The default when no hooks are registered; never composed with registered hooks.
  private[effect] object Noop extends FiberHooks {
    def onResume(locals: FiberLocals): AnyRef = null
    def onLocalsChange(locals: FiberLocals): Unit = ()
    def onSuspend(token: AnyRef): Unit = ()
  }

  private final class Pair(first: FiberHooks, second: FiberHooks) extends FiberHooks {
    override def onStart(locals: FiberLocals): Unit = {
      first.onStart(locals)
      second.onStart(locals)
    }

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
    override def onStart(locals: FiberLocals): Unit = {
      var i = 0
      while (i < hooks.length) {
        hooks(i).onStart(locals)
        i += 1
      }
    }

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
