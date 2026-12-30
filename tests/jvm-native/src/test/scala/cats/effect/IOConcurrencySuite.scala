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

import cats.effect.implicits._
import cats.effect.std.Semaphore
import cats.effect.unsafe.{
  IORuntime,
  IORuntimeConfig,
  PollResult,
  PollingContext,
  PollingSystem,
  SleepSystem,
  WorkStealingThreadPool
}
import cats.effect.unsafe.metrics.PollerMetrics
import cats.syntax.all._

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._

import java.util.concurrent.{
  CancellationException,
  CountDownLatch,
  Executors,
  ThreadLocalRandom
}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

trait IOConcurrencySuite extends DetectPlatform { this: BaseSuite =>

  def concurrencyTests() = {
    real("shift delay evaluation within evalOn") {
      val Exec1Name = "testing executor 1"
      val exec1 = Executors.newSingleThreadExecutor { r =>
        val t = new Thread(r)
        t.setName(Exec1Name)
        t
      }

      val Exec2Name = "testing executor 2"
      val exec2 = Executors.newSingleThreadExecutor { r =>
        val t = new Thread(r)
        t.setName(Exec2Name)
        t
      }

      val Exec3Name = "testing executor 3"
      val exec3 = Executors.newSingleThreadExecutor { r =>
        val t = new Thread(r)
        t.setName(Exec3Name)
        t
      }

      val nameF = IO(Thread.currentThread().getName())

      val test = nameF flatMap { outer1 =>
        val inner1F = nameF flatMap { inner1 =>
          val inner2F = nameF map { inner2 => (outer1, inner1, inner2) }

          inner2F.evalOn(ExecutionContext.fromExecutor(exec2))
        }

        inner1F.evalOn(ExecutionContext.fromExecutor(exec1)).flatMap {
          case (outer1, inner1, inner2) =>
            nameF.map(outer2 => (outer1, inner1, inner2, outer2))
        }
      }

      test.evalOn(ExecutionContext.fromExecutor(exec3)).flatMap { result =>
        IO {
          assertEquals(result, (Exec3Name, Exec1Name, Exec2Name, Exec3Name))
        }
      }
    }

    real("start 1000 fibers in parallel and await them all") {
      val input = (0 until 1000).toList

      val ioa = for {
        fibers <- input.traverse(i => IO.pure(i).start)
        _ <- fibers.traverse_(_.join.void)
      } yield ()

      ioa
    }

    real("start 1000 fibers in series and await them all") {
      val input = (0 until 1000).toList
      val ioa = input.traverse_(i => IO.pure(i).start.flatMap(_.join))

      ioa
    }

    real("race many things") {
      val task = (0 until 100).foldLeft(IO.never[Int]) { (acc, _) =>
        IO.race(acc, IO(1)).map {
          case Left(i) => i
          case Right(i) => i
        }
      }

      task.replicateA_(100)
    }

    real("parTraverseN - short-circuit on error") {
      case object TestException extends RuntimeException
      val target = 0.until(100000).toList
      val test = target.parTraverseN(2)(_ => IO.raiseError(TestException))

      test
        .attempt
        .void
        .timeoutTo(
          1.second * timeoutCoefficient,
          IO(fail("parTraverseN did not short-circuit on error")))
    }

    ticked("parTraverseN - interrupt on errors") { implicit ticker =>
      case object TestException extends RuntimeException
      val test = (0 to 10).toList.parTraverseN(2)(_ => IO.raiseError(TestException))

      assertCompleteAs(test.attempt.void.replicateA_(10000), ())
    }

    real("parTraverseN_ - short-circuit on error") {
      case object TestException extends RuntimeException
      val target = 0.until(100000).toList
      val test = target.parTraverseN_(2)(_ => IO.raiseError(TestException))

      test
        .attempt
        .void
        .timeoutTo(
          1.second * timeoutCoefficient,
          IO(fail("parTraverseN_ did not short-circuit on error")))
    }

    ticked("parTraverseN waits for finalizers after an error") { implicit ticker =>
      case object TestException extends RuntimeException

      val test = for {
        result <- IO.deferred[Either[Throwable, Unit]]
        _ <- List(1, 2)
          .parTraverseN(2) {
            case 1 =>
              IO.never[Int].onCancel(IO.sleep(1.second) *> result.complete(().asRight).void)
            case 2 =>
              IO.sleep(1.second) *> IO.raiseError[Int](TestException)
          }
          .void
          .recoverWith { case t: Throwable => result.complete(t.asLeft).void }
          .start
        _ <- IO(ticker.ctx.tickAll())
        resultAfterCleanup <- result.get
      } yield resultAfterCleanup

      assertCompleteAs(test, Right(()))
    }

    real("interrupt well-behaved blocking synchronous effect") {
      var interrupted = true
      val latch = new CountDownLatch(1)

      val await = IO.interruptible {
        latch.countDown()
        Thread.sleep(15000)
        interrupted = false
      }

      for {
        f <- await.start
        _ <- IO.blocking(latch.await())
        _ <- f.cancel
        _ <- IO(assert(interrupted))
      } yield ()
    }

    real("interrupt ill-behaved blocking synchronous effect") {
      var interrupted = true
      val latch = new CountDownLatch(1)

      val await = IO.interruptibleMany {
        latch.countDown()

        try {
          Thread.sleep(15000)
        } catch {
          case _: InterruptedException => ()
        }

        // psych!
        try {
          Thread.sleep(15000)
        } catch {
          case _: InterruptedException => ()
        }

        // I AM INVINCIBLE
        Thread.sleep(15000)

        interrupted = false
      }

      for {
        f <- await.start
        _ <- IO.blocking(latch.await())
        _ <- f.cancel
        _ <- IO(assert(interrupted))
      } yield ()
    }

    ticked("realTimeInstant should return an Instant constructed from realTime") {
      implicit ticker =>
        val op = for {
          now <- IO.realTimeInstant
          realTime <- IO.realTime
        } yield now.toEpochMilli == realTime.toMillis

        assertCompleteAs(op, true)
    }

    real("auto-cede") {
      val forever = IO.unit.foreverM

      val ec = ExecutionContext.fromExecutorService(Executors.newSingleThreadExecutor())

      val run = for {
        // Run in a tight loop on single-threaded ec so only hope of
        // seeing cancelation status is auto-cede
        fiber <- forever.start
        // Allow the tight loop to be scheduled
        _ <- IO.sleep(5.millis)
        // Only hope for the cancelation being run is auto-yielding
        _ <- fiber.cancel
      } yield true

      run.evalOn(ec).guarantee(IO(ec.shutdown())).flatMap { res => IO(assert(res)) }
    }

    ticked("cancel all inner effects when canceled") { implicit ticker =>
      val deadlock = for {
        gate1 <- Semaphore[IO](2)
        _ <- gate1.acquireN(2)

        gate2 <- Semaphore[IO](2)
        _ <- gate2.acquireN(2)

        io = IO {
          // these finalizers never return, so this test is intentionally designed to hang
          // they flip their gates first though; this is just testing that both run in parallel
          val a = (gate1.release *> IO.never) onCancel {
            gate2.release *> IO.never
          }

          val b = (gate1.release *> IO.never) onCancel {
            gate2.release *> IO.never
          }

          a.unsafeRunAndForget()
          b.unsafeRunAndForget()
        }

        _ <- io.flatMap(_ => gate1.acquireN(2)).start
        _ <- gate2.acquireN(2) // if both are not run in parallel, then this will hang
      } yield ()

      val test = for {
        t <- IO(deadlock.unsafeToFutureCancelable())
        (f, ct) = t
        _ <- IO.fromFuture(IO(ct()))
        _ <- IO.blocking(scala.concurrent.Await.result(f, Duration.Inf))
      } yield ()

      val io = test.attempt.map {
        case Left(t) => t.isInstanceOf[CancellationException]
        case Right(_) => false
      }
      assertCompleteAs(io, true)
    }

    realWithRuntime("run a timer which crosses into a blocking region") { rt =>
      rt.scheduler match {
        case sched: WorkStealingThreadPool[?] =>
          // we structure this test by calling the runtime directly to avoid nondeterminism
          val delay = IO.async[Unit] { cb =>
            IO {
              // register a timer (use sleepInternal to ensure we get the worker-local version)
              val cancel = sched.sleepInternal(1.second, cb)

              // convert the worker to a blocker
              scala.concurrent.blocking(())

              Some(IO(cancel.run()))
            }
          }

          // if the timer fires correctly, the timeout will not be hit
          delay.race(IO.sleep(2.seconds)).flatMap(res => IO(assert(res.isLeft)))

        case _ =>
          IO(assume(false, "test not running against WSTP"))
      }
    }

    realWithRuntime("run timers exactly once when crossing into a blocking region") { rt =>
      rt.scheduler match {
        case sched: WorkStealingThreadPool[?] =>
          IO defer {
            val ai = new AtomicInteger(0)

            sched.sleepInternal(500.millis, { _ => ai.getAndIncrement(); () })

            // if we aren't careful, this conversion can duplicate the timer
            scala.concurrent.blocking {
              IO.sleep(1.second) >> IO(assertEquals(ai.get(), 1))
            }
          }

        case _ =>
          IO(assume(false, "test not running against WSTP"))
      }
    }

    realWithRuntime("run a timer registered on a blocker") { rt =>
      rt.scheduler match {
        case sched: WorkStealingThreadPool[?] =>
          // we structure this test by calling the runtime directly to avoid nondeterminism
          val delay = IO.async[Unit] { cb =>
            IO {
              scala.concurrent.blocking {
                // register a timer (use sleepInternal to ensure we get the worker-local version)
                val cancel = sched.sleepInternal(1.second, cb)
                Some(IO(cancel.run()))
              }
            }
          }

          // if the timer fires correctly, the timeout will not be hit
          delay.race(IO.sleep(2.seconds)).flatMap(res => IO(assert(res.isLeft)))

        case _ => IO(assume(false, "test not running against WSTP"))
      }
    }

    testUnit("safely detect hard-blocked threads even while blockers are being created") {
      val (compute, _, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(blockedThreadDetectionEnabled = true)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(compute, shutdown).build()

      try {
        val test = for {
          _ <- IO.unit.foreverM.start.replicateA_(200)
          _ <- 0.until(200).toList.parTraverse_(_ => IO.blocking(()))
        } yield () // we can't actually test this directly because the symptom is vaporizing a worker

        test.unsafeRunSync()
      } finally {
        runtime.shutdown()
      }
    }

    // this test ensures that the parkUntilNextSleeper bit works
    testUnit("run a timer when parking thread") {
      val (pool, _, shutdown) = IORuntime.createWorkStealingComputeThreadPool(threads = 1)

      implicit val runtime: IORuntime = IORuntime.builder().setCompute(pool, shutdown).build()

      try {
        // longer sleep all-but guarantees this timer is fired *after* the worker is parked
        val test = IO.sleep(500.millis) *> IO.pure(true)
        assertEquals(test.unsafeRunTimed(5.seconds), Some(true))
      } finally {
        runtime.shutdown()
      }
    }

    testUnit("interruptible does not leak interrupts into a custom thread pool") {
      val compute = Executors.newFixedThreadPool(4)
      val executor = Executors.newCachedThreadPool()
      val leaks = new AtomicInteger(0)

      val ec = new ExecutionContext {
        def execute(r: Runnable): Unit =
          executor.execute { () =>
            r.run()
            if (Thread.interrupted()) {
              leaks.incrementAndGet()
              ()
            }
          }

        def reportFailure(t: Throwable): Unit = t.printStackTrace()
      }

      implicit val runtime: IORuntime = IORuntime
        .builder()
        .setCompute(ExecutionContext.fromExecutor(compute), () => compute.shutdown())
        .setBlocking(ec, () => executor.shutdown())
        .build()

      // the leak needs the cancelation to land just as the action completes,
      // so we vary the timing of both to hit that window in some of the rounds
      def spin(maxNanos: Long): Unit = {
        val end = System.nanoTime() + ThreadLocalRandom.current().nextLong(maxNanos)
        while (System.nanoTime() < end) {}
      }

      val round = IO(new CountDownLatch(1)).flatMap { started =>
        IO.interruptible {
          started.countDown()
          spin(5000)
        }.start
          .flatMap(f => IO.blocking { started.await(); spin(8000) } *> f.cancel)
      }

      try {
        val test = round.replicateA_(6250).parReplicateA_(4)
        assert(test.unsafeRunTimed(10.seconds).nonEmpty)
        assertEquals(leaks.get(), 0)
      } finally {
        runtime.shutdown()
      }
    }

    // this test ensures that we always see the timer, even when it fires just as we're about to park
    testUnit("run a timer when detecting just prior to park") {
      val (pool, _, shutdown) = IORuntime.createWorkStealingComputeThreadPool(threads = 1)

      implicit val runtime: IORuntime = IORuntime.builder().setCompute(pool, shutdown).build()

      try {
        // shorter sleep makes it more likely this timer fires *before* the worker is parked
        val test = IO.sleep(1.milli) *> IO.pure(true)
        assertEquals(test.unsafeRunTimed(1.second), Some(true))
      } finally {
        runtime.shutdown()
      }
    }

    real("random racing sleeps") {
      def randomSleep: IO[Unit] = IO.defer {
        val n = ThreadLocalRandom.current().nextInt(2000000)
        IO.sleep(n.micros) // less than 2 seconds
      }

      def raceAll(ios: List[IO[Unit]]): IO[Unit] = {
        ios match {
          case head :: tail => tail.foldLeft(head) { (x, y) => IO.race(x, y).void }
          case Nil => IO.unit
        }
      }

      // we race a lot of "sleeps", it must not hang
      // (this includes inserting and cancelling
      // a lot of callbacks into the heap,
      // thus hopefully stressing the data structure):
      List
        .fill(500) {
          raceAll(List.fill(500) { randomSleep })
        }
        .parSequence_

    }

    realWithRuntime("steal timers".ignore) { rt =>
      val spin = IO.cede *> IO { // first make sure we're on a `WorkerThread`
        // The `WorkerThread` which executes this IO
        // will never exit the `while` loop, unless
        // the timer is triggered, so it will never
        // be able to trigger the timer itself. The
        // only way this works is if some other worker
        // steals the the timer.
        val flag = new AtomicBoolean(false)
        val _ = rt.scheduler.sleep(500.millis, () => { flag.set(true) })
        var ctr = 0L
        while (!flag.get()) {
          if ((ctr % 8192L) == 0L) {
            // Make sure there is another unparked
            // worker searching (and stealing timers):
            rt.compute.execute(() => { () })
          }
          ctr += 1L
        }
      }

      spin
    }

    real("lots of externally-canceled timers") {
      Resource
        .make(IO(Executors.newSingleThreadExecutor()))(exec => IO(exec.shutdownNow()).void)
        .map(ExecutionContext.fromExecutor(_))
        .use { ec => IO.sleep(1.day).start.flatMap(_.cancel.evalOn(ec)).parReplicateA_(100000) }

    }

    testUnit("not lose cedeing threads from the bypass when blocker transitioning") {
      // writing this test in terms of IO seems to not reproduce the issue
      0.until(5) foreach { _ =>
        val wstp = new WorkStealingThreadPool[AnyRef](
          threadCount = 2,
          threadPrefix = "testWorker",
          blockerThreadPrefix = "testBlocker",
          runtimeBlockingExpiration = 3.seconds,
          reportFailure0 = _.printStackTrace(),
          blockedThreadDetectionEnabled = false,
          shutdownTimeout = 1.second,
          system = SleepSystem,
          uncaughtExceptionHandler = (_, t) => t.printStackTrace()
        )

        val runtime = IORuntime
          .builder()
          .setCompute(wstp, () => wstp.shutdown())
          .setConfig(IORuntimeConfig(cancelationCheckThreshold = 1, autoYieldThreshold = 2))
          .build()

        try {
          val ctr = new AtomicLong

          val tsk1 = IO { ctr.incrementAndGet() }.foreverM
          val fib1 = tsk1.unsafeRunFiber((), _ => (), { (_: Any) => () })(runtime)
          for (_ <- 1 to 10) {
            val tsk2 = IO.blocking { Thread.sleep(5L) }
            tsk2.unsafeRunFiber((), _ => (), _ => ())(runtime)
          }
          fib1.join.unsafeRunFiber((), _ => (), _ => ())(runtime)

          Thread.sleep(1000L)
          val results = 0.until(3).toList map { _ =>
            Thread.sleep(100L)
            ctr.get()
          }

          assertNotEquals(results, List.fill(3)(results.head))
        } finally {
          runtime.shutdown()
        }
      }

      ()
    }

    testUnit("cached threads should be used in LIFO order") {
      val (pool, poller, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(threads = 1, pollingSystem = SleepSystem)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        val test = for {
          // create 3 blocker threads, which will be cached in order:
          th1 <- IO(new AtomicReference[Thread])
          fib1 <- IO.blocking { th1.set(Thread.currentThread()); Thread.sleep(200L) }.start
          th2 <- IO(new AtomicReference[Thread])
          fib2 <- IO.blocking { th2.set(Thread.currentThread()); Thread.sleep(400L) }.start
          th3 <- IO(new AtomicReference[Thread])
          fib3 <- IO.blocking { th3.set(Thread.currentThread()); Thread.sleep(600L) }.start
          _ <- fib1.join
          _ <- fib2.join
          _ <- fib3.join
          // now we have 3 cached threads, and when we do `blocking`, the LAST one should be used,
          // so the first 2 should remain cached (blocked in SynchronousQueue#poll):
          _ <- IO.blocking { Thread.sleep(100L) }
          _ <- IO.cede // move back to the WSTP
          _ <- IO(assertEquals(th1.get().getState(), Thread.State.TIMED_WAITING))
          _ <- IO(assertEquals(th2.get().getState(), Thread.State.TIMED_WAITING))
          _ <- IO(assertNotEquals(th3.get().getState(), Thread.State.TIMED_WAITING))
        } yield ()
        test.unsafeRunSync()
      } finally {
        runtime.shutdown()
      }
    }

    trait DummyPoller {
      def poll: IO[Unit]
    }

    object DummySystem extends PollingSystem {
      type Api = DummyPoller
      type Poller = AtomicReference[List[Either[Throwable, Unit] => Unit]]

      def close() = ()

      def makePoller() = new AtomicReference(List.empty[Either[Throwable, Unit] => Unit])
      def needsPoll(poller: Poller) = poller.get.nonEmpty
      def closePoller(poller: Poller) = ()
      def metrics(poller: Poller): PollerMetrics = PollerMetrics.noop

      def interrupt(targetThread: Thread, targetPoller: Poller) =
        SleepSystem.interrupt(targetThread, SleepSystem.makePoller())

      def poll(poller: Poller, nanos: Long) = {
        poller.get() match {
          case Nil =>
            SleepSystem.poll(SleepSystem.makePoller(), nanos)
          case _ => PollResult.Complete
        }
      }

      def processReadyEvents(poller: Poller) = {
        poller.getAndSet(Nil) match {
          case Nil =>
            false
          case cbs =>
            cbs.foreach(_.apply(Right(())))
            true
        }
      }

      def makeApi(ctx: PollingContext[Poller]): DummySystem.Api =
        new DummyPoller {
          def poll = IO.async_[Unit] { cb =>
            ctx.accessPoller { poller =>
              poller.getAndUpdate(cb :: _)
              ()
            }
          }
        }
    }

    final class MockSystem(sleepLatch: CountDownLatch) extends PollingSystem {

      type Api = MockSystem
      type Poller = AnyRef

      val wasInterrupted: AtomicBoolean = new AtomicBoolean(false)

      private[this] val interruptLatch = new CountDownLatch(1)

      def close(): Unit = ()

      def makeApi(ctx: PollingContext[Poller]): Api = this

      def makePoller(): Poller = this

      def closePoller(poller: Poller): Unit = ()

      def poll(poller: Poller, nanos: Long): PollResult = {
        sleepLatch.countDown()
        try {
          interruptLatch.await()
        } catch {
          case _: InterruptedException =>
            // we've received the Thread#interrupt before the
            // CountDownLatch#countDown, but it doesn't matter
            ()
        }
        PollResult.Interrupted
      }

      def processReadyEvents(poller: Poller): Boolean = false

      // if we don't claim to need polling, then the worker won't bother calling it
      def needsPoll(poller: Poller): Boolean = true

      def interrupt(targetThread: Thread, poller: Poller): Unit = {
        wasInterrupted.set(true)
        interruptLatch.countDown()
      }

      def metrics(poller: Poller): PollerMetrics = PollerMetrics.noop
    }

    testUnit("wake parked thread for polled events") {

      val (pool, poller, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(threads = 2, pollingSystem = DummySystem)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        val test =
          IO.pollers.map(_.head.asInstanceOf[DummyPoller]).flatMap { poller =>
            val blockAndPoll = IO.blocking(Thread.sleep(10)) *> poller.poll
            blockAndPoll.replicateA(100).as(true)
          }
        assert(test.unsafeRunSync())
      } finally {
        runtime.shutdown()
      }
    }

    testUnit("poll punctually on a single-thread runtime with concurrent sleepers") {

      val (pool, poller, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(threads = 1, pollingSystem = DummySystem)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        val test = IO.sleep(1.minute).background.surround {
          IO.pollers.map(_.head.asInstanceOf[DummyPoller]).flatMap { poller =>
            // in #4225 the fiber rescheduled during this poll does not execute until the next timer fires
            poller.poll.as(true)
          }
        }

        // NOTE!!!
        // We cannot use a timeout *on* the runtime, because that causes the polling fiber
        // to become unstuck sooner and pass the test
        assertEquals(test.unsafeRunTimed(1.second), Some(true))
      } finally {
        runtime.shutdown()
      }
    }

    testUnit("external work does not starve poll") {

      val (pool, poller, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(threads = 1, pollingSystem = DummySystem)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        def mkExternalWork: Runnable = { () =>
          val latch = new CountDownLatch(1)
          ExecutionContext.global.execute { () =>
            pool.execute(mkExternalWork)
            latch.countDown()
          }
          try {
            latch.await() // wait until next task is in external queue
          } catch {
            case _: InterruptedException => // ignore, runtime is shutting down
          }
        }

        val test = IO(mkExternalWork.run()) *>
          IO.pollers.map(_.head.asInstanceOf[DummyPoller]).flatMap { poller =>
            poller.poll.as(true)
          }

        assertEquals(test.unsafeRunTimed(1.second), Some(true))
      } finally {
        runtime.shutdown()
      }
    }

    testUnit("blocking work does not starve poll") {

      val (pool, poller, shutdown) =
        IORuntime.createWorkStealingComputeThreadPool(threads = 1, pollingSystem = DummySystem)

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        def mkBlockingWork: IO[Unit] = IO.defer(mkBlockingWork.start) *> IO.blocking(())

        val test = mkBlockingWork *>
          IO.pollers.map(_.head.asInstanceOf[DummyPoller]).flatMap { poller =>
            poller.poll.replicateA_(100).as(true)
          }

        assertEquals(test.unsafeRunTimed(if (isNative) 5.seconds else 1.second), Some(true))
      } finally {
        runtime.shutdown()
      }
    }

    testUnit("correctly interrupt pollers on shutdown") {

      val sleepLatch = new CountDownLatch(1)
      val (pool, poller, shutdown) = IORuntime.createWorkStealingComputeThreadPool(
        threads = 1,
        shutdownTimeout = 60.seconds,
        pollingSystem = new MockSystem(sleepLatch))

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      try {
        sleepLatch.await() // wait for the thread to "go to sleep"
      } finally {
        runtime.shutdown()
      }
      assertEquals(poller.wasInterrupted.get(), true)
    }

    testUnit("handle mixed-mode poller/simple interruption with complex timers") {
      val delegate = IORuntime.createDefaultPollingSystem()

      val (pool, poller, shutdown) = IORuntime.createWorkStealingComputeThreadPool(
        threads = 1,
        shutdownTimeout = 60.seconds,
        pollingSystem = new PollingSystem {
          type Api = delegate.Api
          type Poller = delegate.Poller
          def makeApi(ctx: PollingContext[Poller]) = delegate.makeApi(ctx)
          def close() = delegate.close()
          def makePoller() = delegate.makePoller()
          def closePoller(poller: Poller) = delegate.closePoller(poller)
          def poll(poller: Poller, nanos: Long) = delegate.poll(poller, nanos)

          // allows us to test what happens when some threads suspend with polling and some simple
          def needsPoll(poller: Poller) = math.random() >= 0.5d

          def interrupt(thread: Thread, poller: Poller) = delegate.interrupt(thread, poller)
          def metrics(poller: Poller) = delegate.metrics(poller)
          def processReadyEvents(poller: Poller) = delegate.processReadyEvents(poller)
        }
      )

      implicit val runtime: IORuntime =
        IORuntime.builder().setCompute(pool, shutdown).addPoller(poller, () => ()).build()

      val (scheduler, schedShut) =
        IORuntime.createDefaultScheduler(threadPrefix = "complex-timer-test")

      // just create a bit of chaos with timers and async completion
      val sleeps = 0.until(10).map(i => IO.sleep((i * 10).millis)).toList

      val externalSleeps = 0.until(10).toList map { i =>
        IO.async_[Unit] { cb =>
          val _ = scheduler.sleep((i * 10 + 5).millis, () => cb(Right(())))
          ()
        }
      }

      val latch = IO.deferred[Unit].flatMap(d => d.complete(()).start *> d.get)
      val latches = 0.until(10).map(_ => latch).toList

      val test = (sleeps ::: externalSleeps ::: latches).parSequence.parReplicateA_(100)

      try {
        assert(test.unsafeRunTimed(20.seconds).nonEmpty)
      } finally {
        runtime.shutdown()
        schedShut()
      }
    }
  }
}
