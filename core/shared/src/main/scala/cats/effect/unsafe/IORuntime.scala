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

import cats.effect.Platform.static
import cats.effect.unsafe.metrics.IORuntimeMetrics

import scala.concurrent.ExecutionContext

import java.util.concurrent.atomic.AtomicBoolean

@annotation.implicitNotFound("""Could not find an implicit IORuntime.

Instead of calling unsafe methods directly, consider using cats.effect.IOApp, which
runs your IO. If integrating with non-functional code or experimenting in a REPL / Worksheet,
add the following import:

import cats.effect.unsafe.implicits.global

Alternatively, you can create an explicit IORuntime value and put it in implicit scope.
This may be useful if you have a pre-existing fixed thread pool and/or scheduler which you
wish to use to execute IO programs. Please be sure to review thread pool best practices to
avoid unintentionally degrading your application performance.
""")
final class IORuntime private[unsafe] (
    val compute: ExecutionContext,
    private[effect] val blocking: ExecutionContext,
    val scheduler: Scheduler,
    private[effect] val pollers: List[Any],
    private[effect] val fiberMonitor: FiberMonitor,
    private[effect] val fiberHooks: FiberHooks,
    val shutdown: () => Unit,
    val config: IORuntimeConfig,
    val metrics: IORuntimeMetrics
) {

  private[effect] val fiberErrorCbs: StripedHashtable = new StripedHashtable()

  /*
   * Forwarder methods for `IOFiber`.
   */
  private[effect] val cancelationCheckThreshold: Int = config.cancelationCheckThreshold
  private[effect] val autoYieldThreshold: Int = config.autoYieldThreshold
  private[effect] val enhancedExceptions: Boolean = config.enhancedExceptions
  private[effect] val traceBufferLogSize: Int = config.traceBufferLogSize

  /**
   * Obtains a snapshot of the fibers currently live on the [[IORuntime]] which this fiber
   * monitor instance belongs to.
   *
   * The returned [[FiberSnapshot]] contains hard references to the underlying fibers and their
   * current state, worker assignments, and execution traces. It can be used for debugging,
   * diagnostics, or visualizations.
   *
   * This method is intended primarily for external tools, such as debuggers, monitoring agents,
   * or test frameworks. As such, it is '''not''' wrapped in [[cats.effect.IO]] or
   * [[cats.effect.SyncIO]] since this API is expected to be used outside the effect context.
   * Requiring an `IO` here would make integration with external tools more cumbersome or even
   * impossible.
   *
   * @note
   *   the snapshot introduces a risk of memory leaks because it retains hard references to the
   *   underlying Fiber instances. As a result, these fibers cannot be garbage collected while
   *   the snapshot (or anything that retains it) is still in scope.
   *
   * @note
   *   this method is part of the `unsafe` package and should be used with care. Its primary
   *   purpose is for runtime introspection, not for application logic.
   *
   * @example
   *   Print all live fibers grouped by worker:
   *   {{{
   *   val printFiberDump: IO[Unit] =
   *     for {
   *       // Take a snapshot of all live fibers in the current IORuntime
   *       snapshot <- IO.delay(runtime.liveFiberSnapshot())
   *
   *       // Print fibers assigned to specific worker threads
   *       // `workers` API is available only on JVM and Scala Native platforms
   *       _ <- snapshot.workers.toList.traverse_ { case (worker, fibers) =>
   *         IO.println("Worker " + worker.thread + " #" + worker.index) >>
   *           fibers.traverse_(fiber => IO.println(fiber.pretty))
   *       }
   *
   *       // Print global fibers (not bound to specific workers, e.g., blocked or external)
   *       _ <- snapshot.external.traverse_(fiber => IO.println(fiber.pretty))
   *     } yield ()
   *   }}}
   */
  def liveFiberSnapshot(): FiberSnapshot =
    fiberMonitor.liveFiberSnapshot()

  override def toString: String = s"IORuntime($compute, $scheduler, $config)"
}

object IORuntime extends IORuntimeCompanionPlatform {

  def apply(
      compute: ExecutionContext,
      blocking: ExecutionContext,
      scheduler: Scheduler,
      pollers: List[Any],
      shutdown: () => Unit,
      config: IORuntimeConfig): IORuntime =
    apply(compute, blocking, scheduler, pollers, shutdown, config, FiberHooks.Noop)

  private[effect] def apply(
      compute: ExecutionContext,
      blocking: ExecutionContext,
      scheduler: Scheduler,
      pollers: List[Any],
      shutdown: () => Unit,
      config: IORuntimeConfig,
      fiberHooks: FiberHooks): IORuntime = {
    val fiberMonitor = FiberMonitor(compute)
    val unregister = registerFiberMonitorMBean(fiberMonitor)
    val metrics = IORuntimeMetrics(compute)
    def unregisterAndShutdown: () => Unit = () => {
      unregister()
      shutdown()
      allRuntimes.remove(runtime, runtime.hashCode())
    }

    lazy val runtime =
      new IORuntime(
        compute,
        blocking,
        scheduler,
        pollers,
        fiberMonitor,
        fiberHooks,
        unregisterAndShutdown,
        config,
        metrics)
    allRuntimes.put(runtime, runtime.hashCode())
    runtime
  }

  def apply(
      compute: ExecutionContext,
      blocking: ExecutionContext,
      scheduler: Scheduler,
      shutdown: () => Unit,
      config: IORuntimeConfig): IORuntime =
    apply(compute, blocking, scheduler, Nil, shutdown, config)

  @deprecated("Preserved for bincompat", "3.6.0")
  private[unsafe] def apply(
      compute: ExecutionContext,
      blocking: ExecutionContext,
      scheduler: Scheduler,
      fiberMonitor: FiberMonitor,
      shutdown: () => Unit,
      config: IORuntimeConfig): IORuntime = {
    val metrics = IORuntimeMetrics(compute)
    new IORuntime(
      compute,
      blocking,
      scheduler,
      Nil,
      fiberMonitor,
      FiberHooks.Noop,
      shutdown,
      config,
      metrics)
  }

  def builder(): IORuntimeBuilder =
    IORuntimeBuilder()

  /**
   * Returns `true` if invoked within an executing `IOFiber`. If the property
   * `cats.effect.trackFiberContext=true` then this method is always accurate. Otherwise, it is
   * best-effort and may return `false` even when you are executing within an `IOFiber`.
   */
  @static def isUnderFiberContext(): Boolean =
    IOFiber.currentIOFiber() ne null

  private[effect] def testRuntime(ec: ExecutionContext, scheduler: Scheduler): IORuntime = {
    val config = IORuntimeConfig()
    val metrics = IORuntimeMetrics(ec)
    new IORuntime(
      ec,
      ec,
      scheduler,
      Nil,
      new NoOpFiberMonitor(),
      FiberHooks.Noop,
      () => (),
      config,
      metrics)
  }

  @static private[effect] final val allRuntimes: ThreadSafeHashtable[IORuntime] =
    new ThreadSafeHashtable(4)

  @static private[effect] final val globalFatalFailureHandled: AtomicBoolean =
    new AtomicBoolean(false)
}
