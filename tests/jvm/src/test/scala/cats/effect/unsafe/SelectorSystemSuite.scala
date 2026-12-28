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

package cats.effect.unsafe

import cats.effect.BaseSuite

import scala.concurrent.duration._

import java.net.ProtocolFamily
import java.nio.channels._
import java.nio.channels.spi.{AbstractSelectableChannel, AbstractSelector, SelectorProvider}
import java.util.Collections

class SelectorSystemSuite extends BaseSuite {

  testUnit("block for a positive sub-millisecond timeout") {
    val provider = new RecordingProvider
    val system = SelectorSystem(provider)
    val poller = system.makePoller()

    def callFor(nanos: Long): String = {
      system.poll(poller, nanos)
      provider.lastCall
    }

    try {
      assertEquals(callFor(500.micros.toNanos), "select(1)")
      assertEquals(callFor(1.milli.toNanos), "select(1)")
      assertEquals(callFor(1.milli.toNanos + 1), "select(2)")
      assertEquals(callFor(0), "selectNow()")
      assertEquals(callFor(-1), "select()")
    } finally {
      system.closePoller(poller)
      system.close()
    }
  }

  private final class RecordingProvider extends SelectorProvider {
    var lastCall: String = ""

    def openSelector(): AbstractSelector = new AbstractSelector(this) {
      private def record(call: String): Int = {
        lastCall = call
        0
      }

      def selectNow(): Int = record("selectNow()")
      def select(timeout: Long): Int = record(s"select($timeout)")
      def select(): Int = record("select()")

      def keys() = Collections.emptySet[SelectionKey]()
      def selectedKeys() = Collections.emptySet[SelectionKey]()
      def wakeup(): Selector = this
      protected def implCloseSelector(): Unit = ()
      protected def register(ch: AbstractSelectableChannel, ops: Int, att: AnyRef) =
        throw new UnsupportedOperationException
    }

    def openDatagramChannel() = throw new UnsupportedOperationException
    def openDatagramChannel(family: ProtocolFamily) = throw new UnsupportedOperationException
    def openPipe() = throw new UnsupportedOperationException
    def openServerSocketChannel() = throw new UnsupportedOperationException
    def openSocketChannel() = throw new UnsupportedOperationException
  }
}
