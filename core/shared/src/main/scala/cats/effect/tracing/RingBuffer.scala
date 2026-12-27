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
package tracing

import Platform.static

private[effect] final class RingBuffer private[tracing] (
    logSize: Int,
    private[this] var index: Int) {

  private[this] val length = 1 << logSize
  private[this] val mask = length - 1

  private[this] var buffer: Array[TracingEvent] = new Array(length)

  def push(te: TracingEvent): Unit = {
    val idx = index & mask
    buffer(idx) = te
    index += 1
  }

  def peek: TracingEvent = buffer((index - 1) & mask)

  /**
   * Returns a list in reverse order of insertion.
   */
  def toList(): List[TracingEvent] = {
    var result = List.empty[TracingEvent]
    val buf = buffer
    if (buf ne null) {
      val msk = mask
      val idx = index
      var i = idx - length
      while (i != idx) {
        val te = buf(i & msk)
        if (te ne null) result ::= te
        i += 1
      }
    }
    result
  }

  def invalidate(): Unit = {
    index = 0
    buffer = null
  }
}

private[effect] object RingBuffer {
  @static def empty(logSize: Int): RingBuffer =
    new RingBuffer(logSize, 0)
}
