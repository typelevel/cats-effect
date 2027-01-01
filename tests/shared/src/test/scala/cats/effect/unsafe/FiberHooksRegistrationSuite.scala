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

import scala.concurrent.duration._

import java.util.concurrent.atomic.AtomicInteger

class FiberHooksRegistrationSuite extends BaseSuite {
  real("registered hooks receive callbacks") {
    val resumes = new AtomicInteger
    val changes = new AtomicInteger
    val suspends = new AtomicInteger
    val hooks = new FiberHooks {
      def onResume(locals: FiberLocals): AnyRef = {
        resumes.incrementAndGet()
        null
      }
      def onLocalsChange(locals: FiberLocals): Unit = { changes.incrementAndGet(); () }
      def onSuspend(token: AnyRef): Unit = { suspends.incrementAndGet(); () }
    }
    Resource
      .make(IO(IORuntime.builder().addFiberHooks(hooks).build()))(rt => IO(rt.shutdown()))
      .use { rt =>
        val program = IOLocal(0).flatMap { local =>
          local.set(1) >> IO.cede >> IO.sleep(1.milli) >> IO.blocking(()) >>
            local.update(_ + 1).start.flatMap(_.joinWithNever)
        }
        IO.fromFuture(IO(program.unsafeToFuture()(rt))) >>
          (IO.sleep(10.millis) >> IO(resumes.get() == suspends.get()))
            .iterateUntil(identity)
            .timeout(5.seconds) >> IO {
            assert(resumes.get() > 0)
            assert(changes.get() > 0)
            assertEquals(suspends.get(), resumes.get())
          }
      }
  }
}
