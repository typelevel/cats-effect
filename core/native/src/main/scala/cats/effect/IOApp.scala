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

import cats.effect.metrics.CpuStarvationWarningMetrics
import cats.effect.std.Console
import cats.effect.unsafe.UnsafeNonFatal
import cats.syntax.all._

import scala.concurrent.{blocking, CancellationException, ExecutionContext}
import scala.scalanative.meta.LinktimeInfo._
import scala.scalanative.posix.unistd._exit

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * The primary entry point to a Cats Effect application. Extend this trait rather than defining
 * your own `main` method. This avoids the need to run [[IO.unsafeRunAsync]] (or similar) on
 * your own.
 *
 * `IOApp` takes care of the messy details of properly setting up (and tearing down) the
 * [[unsafe.IORuntime]] needed to run the [[IO]] which represents your application. All of the
 * associated thread pools (if relevant) will be configured with the assumption that your
 * application is fully contained within the `IO` produced by the [[run]] method. Note that the
 * exact details of how the runtime will be configured are very platform-specific. Part of the
 * point of `IOApp` is to insulate users from the details of the underlying runtime (whether JVM
 * or JavaScript).
 *
 * {{{
 *   object MyApplication extends IOApp {
 *     def run(args: List[String]) =
 *       for {
 *         _ <- IO.print("Enter your name: ")
 *         name <- IO.readln
 *         _ <- IO.println("Hello, " + name)
 *       } yield ExitCode.Success
 *   }
 * }}}
 *
 * In the above example, `MyApplication` will be a runnable class with a `main` method, visible
 * to Sbt, IntelliJ, or plain-old `java`. When run externally, it will print, read, and print in
 * the obvious way, producing a final process exit code of 0. Any exceptions thrown within the
 * `IO` will be printed to standard error and the exit code will be set to 1. In the event that
 * the main [[Fiber]] (represented by the `IO` returned by `run`) is canceled, the runtime will
 * produce an exit code of 1.
 *
 * Note that exit codes are an implementation-specific feature of the underlying runtime, as are
 * process arguments. Naturally, all JVMs support these functions, as does Node.js and Scala
 * Native, but some JavaScript execution environments will be unable to replicate these features
 * (or they simply may not make sense). In such cases, exit codes may be ignored and/or argument
 * lists may be empty.
 *
 * Note that in the case of the above example, we would actually be better off using
 * [[IOApp.Simple]] rather than `IOApp` directly, since we are neither using `args` nor are we
 * explicitly producing a custom [[ExitCode]]:
 *
 * {{{
 *   object MyApplication extends IOApp.Simple {
 *     val run =
 *       for {
 *         _ <- IO.print("Enter your name: ")
 *         name <- IO.readln
 *         _ <- IO.println(s"Hello, " + name)
 *       } yield ()
 *   }
 * }}}
 *
 * It is valid to define `val run` rather than `def run` because `IO`'s evaluation is lazy: it
 * will only run when the `main` method is invoked by the runtime.
 *
 * In the event that the process receives an interrupt signal (`SIGINT`) due to Ctrl-C (or any
 * other mechanism), it will immediately `cancel` the main fiber. Assuming this fiber is not
 * within an `uncancelable` region, this will result in interrupting any current activities and
 * immediately invoking any finalizers (see: [[IO.onCancel]] and [[IO.bracket]]). The process
 * will not shut down until the finalizers have completed. For example:
 *
 * {{{
 *   object InterruptExample extends IOApp.Simple {
 *     val run =
 *       IO.bracket(startServer)(
 *         _ => IO.never)(
 *         server => IO.println("shutting down") *> server.close)
 *   }
 * }}}
 *
 * If we assume the `startServer` function has type `IO[Server]` (or similar), this kind of
 * pattern is very common. When this process receives a `SIGINT`, it will immediately print
 * "shutting down" and run the `server.close` effect.
 *
 * One consequence of this design is it is possible to build applications which will ignore
 * process interrupts. For example, if `server.close` runs forever, the process will ignore
 * interrupts and will need to be cleaned up using `SIGKILL` (i.e. `kill -9`). This same
 * phenomenon can be demonstrated by using [[IO.uncancelable]] to suppress all interruption
 * within the application itself:
 *
 * {{{
 *   object Zombie extends IOApp.Simple {
 *     val run = IO.never.uncancelable
 *   }
 * }}}
 *
 * The above process will run forever and ignore all interrupts. The only way it will shut down
 * is if it receives `SIGKILL`.
 *
 * It is possible (though not necessary) to override various platform-specific runtime
 * configuration options, such as `computeWorkerThreadCount` (which only exists on the JVM).
 * Please note that the default configurations have been extensively benchmarked and are optimal
 * (or close to it) in most conventional scenarios.
 *
 * However, with that said, there really is no substitute to benchmarking your own application.
 * Every application and scenario is unique, and you will always get the absolute best results
 * by performing your own tuning rather than trusting someone else's defaults. `IOApp`'s
 * defaults are very ''good'', but they are not perfect in all cases. One common example of this
 * is applications which maintain network or file I/O worker threads which are under heavy load
 * in steady-state operations. In such a performance profile, it is usually better to reduce the
 * number of compute worker threads to "make room" for the I/O workers, such that they all sum
 * to the number of physical threads exposed by the kernel.
 *
 * @see
 *   [[IO]]
 * @see
 *   [[run]]
 * @see
 *   [[ResourceApp]]
 * @see
 *   [[IOApp.Simple]]
 */
trait IOApp {

  private[this] var _runtime: unsafe.IORuntime = null

  /**
   * The runtime which will be used by `IOApp` to evaluate the [[IO]] produced by the `run`
   * method. This may be overridden by `IOApp` implementations which have extremely specialized
   * needs, but this is highly unlikely to ever be truly needed. As an example, if an
   * application wishes to make use of an alternative compute thread pool (such as
   * `Executors.fixedThreadPool`), it is almost always better to leverage [[IO.evalOn]] on the
   * value produced by the `run` method, rather than directly overriding `runtime`.
   *
   * In other words, this method is made available to users, but its use is strongly discouraged
   * in favor of other, more precise solutions to specific use-cases.
   *
   * This value is guaranteed to be equal to [[unsafe.IORuntime.global]].
   */
  protected def runtime: unsafe.IORuntime = _runtime

  /**
   * The configuration used to initialize the [[runtime]] which will evaluate the [[IO]]
   * produced by `run`. It is very unlikely that users will need to override this method.
   */
  protected def runtimeConfig: unsafe.IORuntimeConfig = unsafe.IORuntimeConfig()

  /**
   * The [[cats.effect.unsafe.FiberHooks FiberHooks]] installed on the [[runtime]] which will
   * evaluate the [[cats.effect.IO IO]] produced by `run`, composed in order. Hooks are only
   * called when the JVM runs with `-Dcats.effect.fiberHooks=true`; they are not supported on
   * Scala.js and Scala Native. Ignored if [[runtime]] is overridden.
   */
  protected def fiberHooks: List[unsafe.FiberHooks] = Nil

  /**
   * The [[unsafe.PollingSystem]] used by the [[runtime]] which will evaluate the [[IO]]
   * produced by `run`. It is very unlikely that users will need to override this method.
   *
   * [[unsafe.PollingSystem]] implementors may provide their own flavors of [[IOApp]] that
   * override this method.
   */
  protected def pollingSystem: unsafe.PollingSystem =
    unsafe.IORuntime.createDefaultPollingSystem()

  /**
   * Controls the number of worker threads which will be allocated to the compute pool in the
   * underlying runtime. In general, this should be no ''greater'' than the number of physical
   * threads made available by the underlying kernel (which can be determined using
   * `Runtime.getRuntime().availableProcessors()`). For any application which has significant
   * additional non-compute thread utilization (such as asynchronous I/O worker threads), it may
   * be optimal to reduce the number of compute threads by the corresponding amount such that
   * the total number of active threads exactly matches the number of underlying physical
   * threads.
   *
   * In practice, tuning this parameter is unlikely to affect your application performance
   * beyond a few percentage points, and the default value is optimal (or close to optimal) in
   * ''most'' common scenarios.
   *
   * '''This setting is specific to the JVM and Scala Native, and will not compile on
   * JavaScript.'''
   *
   * For more details on Cats Effect's runtime threading model please see
   * [[https://typelevel.org/cats-effect/docs/thread-model]].
   */
  protected def computeWorkerThreadCount: Int =
    Math.max(2, Runtime.getRuntime().availableProcessors())

  // arbitrary constant is arbitrary
  private[this] lazy val queue = new ArrayBlockingQueue[AnyRef](32)

  private[this] def handleTerminalFailure(t: Throwable): Unit = {
    queue.clear()
    queue.put(t)
  }

  /**
   * Executes the provided actions on the main thread. Note that this is, by definition, a
   * single-threaded executor, and should not be used for anything which requires a meaningful
   * amount of performance. Additionally, and also by definition, this process conflicts with
   * producing the results of an application. If one fiber calls `evalOn(MainThread)` while the
   * main fiber is returning, the first one will "win" and will cause the second one to wait its
   * turn. Once the main fiber produces results (or errors, or cancels), any remaining enqueued
   * actions are ignored and discarded (a mostly irrelevant issue since the process is, at that
   * point, terminating).
   *
   * This is ''not'' recommended for use in most applications, and is really only appropriate
   * for scenarios where some third-party library is sensitive to the exact identity of the
   * calling thread (for example, LWJGL). In these scenarios, it is recommended that the
   * absolute minimum possible amount of work is handed off to the main thread.
   */
  protected def MainThread: ExecutionContext =
    new ExecutionContext {
      def reportFailure(t: Throwable): Unit =
        t match {
          case t if UnsafeNonFatal(t) =>
            IOApp.this.reportFailure(t).unsafeRunAndForgetWithoutCallback()(runtime)

          case t =>
            handleTerminalFailure(t)
        }

      def execute(r: Runnable): Unit =
        if (!queue.offer(r)) {
          runtime.blocking.execute(() => queue.put(r))
        }
    }

  /**
   * Configures the action to perform when unhandled errors are caught by the runtime. An
   * unhandled error is an error that is raised (and not handled) on a Fiber that nobody is
   * joining.
   *
   * For example:
   *
   * {{{
   *   import scala.concurrent.duration._
   *   override def run: IO[Unit] = IO(throw new Exception("")).start *> IO.sleep(1.second)
   * }}}
   *
   * In this case, the exception is raised on a Fiber with no listeners. Nobody would be
   * notified about that error. Therefore it is unhandled, and it goes through the reportFailure
   * mechanism.
   *
   * By default, `reportFailure` simply delegates to
   * [[cats.effect.std.Console!.printStackTrace]]. It is safe to perform any `IO` action within
   * this handler; it will not block the progress of the runtime. With that said, some care
   * should be taken to avoid raising unhandled errors as a result of handling unhandled errors,
   * since that will result in the obvious chaos.
   */
  protected def reportFailure(err: Throwable): IO[Unit] =
    Console[IO].printStackTrace(err)

  /**
   * Defines what to do when CpuStarvationCheck is triggered. Defaults to log a warning to
   * System.err.
   */
  protected def onCpuStarvationWarn(metrics: CpuStarvationWarningMetrics): IO[Unit] =
    CpuStarvationCheck.logWarning(metrics)

  /**
   * The entry point for your application. Will be called by the runtime when the process is
   * started. If the underlying runtime supports it, any arguments passed to the process will be
   * made available in the `args` parameter. The numeric value within the resulting [[ExitCode]]
   * will be used as the exit code when the process terminates unless terminated exceptionally
   * or by interrupt.
   *
   * @param args
   *   The arguments passed to the process, if supported by the underlying runtime. For example,
   *   `java com.company.MyApp --foo --bar baz` or `node com-mycompany-fastopt.js --foo --bar
   *   baz` would each result in `List("--foo", "--bar", "baz")`.
   * @see
   *   [[IOApp.Simple!.run:cats\.effect\.IO[Unit]*]]
   */
  def run(args: List[String]): IO[ExitCode]

  final def main(args: Array[String]): Unit = {
    val installed = if (runtime == null) {
      import unsafe.IORuntime

      val installed = IORuntime installGlobal {
        val (compute, poller, compDown) =
          IORuntime.createWorkStealingComputeThreadPool(
            threads = computeWorkerThreadCount,
            reportFailure = t => reportFailure(t).unsafeRunAndForgetWithoutCallback()(runtime),
            blockedThreadDetectionEnabled = false, // TODO
            pollingSystem = pollingSystem
          )

        val (blocking, blockDown) =
          IORuntime.createDefaultBlockingExecutionContext(
            threadPrefix = "io-blocking",
            reportFailure =
              (t: Throwable) => reportFailure(t).unsafeRunAndForgetWithoutCallback()(runtime)
          )

        val rt = IORuntime(
          compute,
          blocking,
          compute,
          List(poller),
          { () =>
            compDown()
            blockDown()
            IORuntime.resetGlobal()
          },
          runtimeConfig)
        IOFiber.installFiberHooks(rt, fiberHooks)
        rt
      }

      _runtime = IORuntime.global

      installed
    } else {
      unsafe.IORuntime.installGlobal(runtime)
    }

    if (!installed) {
      System
        .err
        .println(
          "WARNING: Cats Effect global runtime already initialized; custom configurations will be ignored")
    }

    val counter = new AtomicInteger(1)

    val ioa = run(args.toList)

    val awaitInterrupt =
      if (isLinux || isMac)
        FileDescriptorPoller.find.flatMap {
          case Some(poller) =>
            val interruptOrTerm =
              Signal
                .awaitInterrupt(poller)
                .as(ExitCode(130))
                .race(Signal.awaitTerm(poller).as(ExitCode(143)))

            def hardExit(code: ExitCode) =
              IO.sleep(runtime.config.shutdownHookTimeout) *> IO(System.exit(code.code))

            interruptOrTerm.map(_.merge).flatTap(hardExit(_).start)
          case None => IO.never
        }
      else
        IO.never

    val fiberDumper =
      if (isLinux || isMac)
        FileDescriptorPoller.find.toResource.flatMap {
          case Some(poller) =>
            val dump =
              IO.blocking(runtime.fiberMonitor.printLiveFiberSnapshot(System.err.print(_)))
            Signal.foreachDump(poller, dump).background.void
          case None => Resource.unit[IO]
        }
      else Resource.unit[IO]

    val starvationChecker = CpuStarvationCheck
      .run(runtimeConfig, runtime.metrics.cpuStarvationSampler, onCpuStarvationWarn)
      .background

    val queue = this.queue

    val _ = Spawn[IO]
      .race(
        (fiberDumper *> starvationChecker).surround(ioa),
        awaitInterrupt
      )
      .map(_.merge)
      .unsafeRunFiber(
        {
          if (counter.decrementAndGet() == 0) {
            queue.clear()
          }
          queue.put(new CancellationException("IOApp main fiber was canceled"))
        },
        { t =>
          if (counter.decrementAndGet() == 0) {
            queue.clear()
          }
          queue.put(t)
        },
        { a =>
          if (counter.decrementAndGet() == 0) {
            queue.clear()
          }
          queue.put(a)
        }
      )(runtime)

    var done = false

    while (!done) {
      val result = blocking(queue.take())
      result match {
        case ec: ExitCode =>
          // Clean up after ourselves, relevant for running IOApps in sbt,
          // otherwise scheduler threads will accumulate over time.
          runtime.shutdown()

          if (ec == ExitCode.Success) {
            // Return naturally from main. This allows any non-daemon
            // threads to gracefully complete their work, and managed
            // environments to execute their own shutdown hooks.
          } else {
            System.exit(ec.code)
          }

          done = true

        case _: CancellationException =>
          // Do not report cancelation exceptions but still exit with an error code.
          System.exit(1)

        case t: Throwable =>
          if (UnsafeNonFatal(t)) {
            throw t
          } else {
            t.printStackTrace()
            halt(1)
          }

        case r: Runnable =>
          try {
            r.run()
          } catch {
            case t if UnsafeNonFatal(t) =>
              IOApp.this.reportFailure(t).unsafeRunAndForgetWithoutCallback()(runtime)

            case t: Throwable =>
              t.printStackTrace()
              halt(1)
          }

        case _ =>
          throw new IllegalStateException(s"${result.getClass.getName} in MainThread queue")
      }
    }
  }

  // bypasses shutdown hooks
  private[this] def halt(status: Int): Unit = _exit(status)
}

object IOApp {

  /**
   * A simplified version of [[IOApp]] for applications which ignore their process arguments and
   * always produces [[ExitCode.Success]] (unless terminated exceptionally or interrupted).
   *
   * @see
   *   [[IOApp]]
   */
  trait Simple extends IOApp {
    def run: IO[Unit]
    final def run(args: List[String]): IO[ExitCode] = run.as(ExitCode.Success)
  }
}
