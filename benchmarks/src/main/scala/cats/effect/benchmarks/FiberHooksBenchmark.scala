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

import cats.effect.{IO, IOLocal}
import cats.effect.unsafe.IORuntime

import org.openjdk.jmh.annotations._

import java.util.concurrent.TimeUnit

/**
 * One invocation executes `size` steps on the normal runtime. Feature flags must be set in the
 * forked JVM, rather than as parameters, since the runtime reads them statically.
 */
@State(Scope.Thread)
@BenchmarkMode(Array(Mode.Throughput))
@OutputTimeUnit(TimeUnit.SECONDS)
class FiberHooksBenchmark {
  @Param(Array("1024"))
  var size: Int = _

  @Param(Array("0", "1", "2"))
  var hookCount: Int = _

  @Param(Array("noop", "token", "threadLocal"))
  var hookKind: String = _

  private var runtime: IORuntime = _
  private var local: IOLocal[Int] = _
  private var binds: IO[Int] = _
  private var yields: IO[Int] = _
  private var locals: IO[Int] = _

  @Setup(Level.Trial)
  def setup(): Unit = {
    // Allocate the local synchronously, before building or running the measured runtime.
    local = IOLocal(0).syncStep(Int.MaxValue).unsafeRunSync() match {
      case Right(value) => value
      case Left(_) => throw new IllegalStateException("IOLocal allocation must be synchronous")
    }
    val builder = IORuntime.builder()
    FiberHooksBenchmarkSupport.install(builder, hookCount, hookKind, local)
    runtime = builder.build()

    def bindLoop(i: Int): IO[Int] =
      if (i < size) IO.pure(i + 1).flatMap(bindLoop) else IO.pure(i)

    def cedeLoop(i: Int): IO[Int] =
      if (i < size) IO.cede.flatMap(_ => cedeLoop(i + 1)) else IO.pure(i)

    def localLoop(i: Int): IO[Int] =
      if (i < size)
        local
          .set(i)
          .flatMap(_ => local.update(_ + 1))
          .flatMap(_ => local.get)
          .flatMap(localLoop)
      else IO.pure(i)

    binds = IO.defer(bindLoop(0))
    yields = IO.defer(cedeLoop(0))
    locals = IO.defer(localLoop(0))

    // Verify every workload outside the timed region, including the hooked configurations.
    require(binds.unsafeRunSync()(runtime) == size)
    require(yields.unsafeRunSync()(runtime) == size)
    require(locals.unsafeRunSync()(runtime) == size)
  }

  @TearDown(Level.Trial)
  def teardown(): Unit = runtime.shutdown()

  @Benchmark
  def bindLoop(): Int = binds.unsafeRunSync()(runtime)

  @Benchmark
  def cedeLoop(): Int = yields.unsafeRunSync()(runtime)

  @Benchmark
  def localLoop(): Int = locals.unsafeRunSync()(runtime)
}
