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

class FiberHooksThreadLocalSuite extends BaseSuite {
  import FiberHooksSuite._

  real("unsafeThreadLocal writes notify hooks") {
    IOLocal[String]("default").flatMap { tag =>
      val rec = new Recorder(tag)
      singleThreadRuntime(List(rec), _.printStackTrace()).use {
        case (rt, ec) =>
          on(rt)(IO {
            val tl = tag.unsafeThreadLocal()
            tl.set("changed")
            assertEquals(rec.currentTag, "changed")
            tl.remove()
            assertEquals(rec.currentTag, "default")
          } >> tag.get.map(value => assertEquals(value, "default"))) >> onExecutor(ec) {
            assertEquals(rec.changes.get(), 2)
            assertEquals(rec.suspends.get(), 1)
            assertEquals(rec.currentTag, null)
          }
      }
    }
  }

}
