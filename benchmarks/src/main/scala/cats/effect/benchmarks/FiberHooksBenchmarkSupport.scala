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

package cats.effect.benchmarks

import cats.effect.IOLocal
import cats.effect.unsafe.{FiberHooks, FiberLocals, IORuntimeBuilder}

private[benchmarks] object FiberHooksBenchmarkSupport {
  def install(
      builder: IORuntimeBuilder,
      count: Int,
      kind: String,
      local: IOLocal[Int]): Unit = {
    require(count >= 0)
    require(kind == "noop" || kind == "token" || kind == "threadLocal")
    (0 until count).foreach { _ =>
      val hooks = if (kind == "noop") new FiberHooks {
        def onResume(locals: FiberLocals): AnyRef = null
        def onLocalsChange(locals: FiberLocals): Unit = ()
        def onSuspend(token: AnyRef): Unit = ()
      }
      else if (kind == "token") new FiberHooks {
        private val token = new AnyRef
        def onResume(locals: FiberLocals): AnyRef = token
        def onLocalsChange(locals: FiberLocals): Unit = ()
        def onSuspend(token: AnyRef): Unit = ()
      }
      else
        new FiberHooks {
          // Publishing to a thread-local models context bridges without native profiler cost.
          private val current = new ThreadLocal[AnyRef]
          def onResume(locals: FiberLocals): AnyRef = {
            val previous = current.get()
            current.set(Int.box(locals.getLocal(local)))
            previous
          }
          def onLocalsChange(locals: FiberLocals): Unit =
            current.set(Int.box(locals.getLocal(local)))
          def onSuspend(token: AnyRef): Unit = current.set(token)
        }
      builder.addFiberHooks(hooks)
    }
  }
}
