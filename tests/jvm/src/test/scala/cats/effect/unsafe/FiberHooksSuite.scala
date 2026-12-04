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

import cats.syntax.all._

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.util.Try

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

class FiberHooksSuite extends BaseSuite {

  import FiberHooksSuite._

  /**
   * Runs `f` against a dedicated runtime with `hooks` installed.
   */
  def withHooks[A](hooks: FiberHooks*)(f: IORuntime => IO[A]): IO[A] =
    Resource
      .make(IO {
        val builder = IORuntime.builder()
        hooks.foreach(builder.addFiberHooks(_))
        builder.build()
      })(rt => IO(rt.shutdown()))
      .use(f)

  /**
   * The last slice's `onSuspend` may still be running when the program's result is observed.
   */
  def eventually(cond: => Boolean): IO[Unit] =
    (IO.sleep(10.millis) >> IO(cond)).iterateUntil(identity).timeout(5.seconds).void

  /**
   * A workload crossing every kind of boundary, with child fibers.
   */
  def workload(tag: IOLocal[String], ec: ExecutionContext): IO[Unit] =
    (1 to 8).toList.parTraverse_ { i =>
      tag.set(s"w$i") >> IO.cede >> IO.sleep(1.milli) >>
        IO.async_[Unit](cb => ec.execute(() => cb(Right(())))) >>
        IO.blocking(()) >> IO.unit.evalOn(ec) >> tag.update(_ + "!")
    }

  real("the static flag is on for this test JVM") {
    IO(assertEquals(System.getProperty("cats.effect.fiberHooks"), "true"))
  }

  real("resume/suspend pairs happen on the same thread and are LIFO per thread") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      fixedEc.use { ec =>
        withHooks(rec) { rt =>
          on(rt)(workload(tag, ec).replicateA_(20)) >>
            eventually(rec.resumes.get() == rec.suspends.get()) >>
            IO {
              assert(rec.resumes.get() > 0)
              assertEquals(rec.violations.get(), 0)
            }
        }
      }
    }
  }

  real("onResume sees the fiber's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        on(rt)(tag.set("x") >> IO.cede >> IO(rec.currentTag)).flatMap { seen =>
          IO {
            assertEquals(seen, "x")
            assert(toList(rec.resumeTags).exists(_._2 == "x"))
          }
        }
      }
    }
  }

  real("onLocalsChange fires on set, update, reset and scoped local, but not on get") {
    IOLocal[String]("default").flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        def changes = IO(rec.changes.get())
        val program = for {
          c0 <- changes
          _ <- tag.get
          c1 <- changes
          _ <- tag.set("a")
          c2 <- changes
          _ <- tag.update(_ + "b")
          c3 <- changes
          _ <- tag.reset
          c4 <- changes
          inScope <- tag.asLocal[IO].local(IO(rec.currentTag))(_ => "scoped")
          c5 <- changes
          after <- IO(rec.currentTag)
        } yield {
          assertEquals(c1 - c0, 0, "get")
          assertEquals(c2 - c1, 1, "set")
          assertEquals(c3 - c2, 1, "update")
          assertEquals(c4 - c3, 1, "reset")
          assertEquals(c5 - c4, 2, "scoped local: set and restore")
          assertEquals(inScope, "scoped")
          assertEquals(after, "default")
        }
        on(rt)(program)
      }
    }
  }

  real("child fibers start with the parent's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        val program = for {
          _ <- tag.set("inherited")
          seen <- IO(rec.currentTag).start.flatMap(_.joinWithNever)
          _ <- tag.set("changed")
          stillOld <- tag.get.start.flatMap(_.joinWithNever)
        } yield (seen, stillOld)
        on(rt)(program).flatMap {
          case (seen, stillOld) =>
            IO {
              assertEquals(seen, "inherited")
              assertEquals(stillOld, "changed")
            }
        }
      }
    }
  }

  real("async, sleep, cede and evalOn each end the slice and resume with the fiber's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      fixedEc.use { ec =>
        val pending = new AtomicReference[Either[Throwable, Unit] => Unit]()
        val hooks = new FiberHooks {
          def onResume(locals: FiberLocals): AnyRef = rec.onResume(locals)
          def onLocalsChange(locals: FiberLocals): Unit = rec.onLocalsChange(locals)
          def onSuspend(token: AnyRef): Unit = {
            rec.onSuspend(token)
            val cb = pending.getAndSet(null)
            if (cb ne null) ec.execute(() => cb(Right(())))
          }
        }
        withHooks(hooks) { rt =>
          def boundary(name: String, op: IO[Unit]): IO[Unit] =
            for {
              _ <- tag.set(name)
              before <- IO(toList(rec.resumeTags).count(_._2 == name))
              _ <- op
              after <- IO(toList(rec.resumeTags).count(_._2 == name))
              seen <- IO(rec.currentTag)
            } yield {
              assert(after > before, s"$name: no resume ($before -> $after)")
              assertEquals(seen, name, name)
            }
          val program =
            // Release the callback after suspension; immediate completion need not end a slice.
            boundary("async", IO.async_[Unit](cb => pending.set(cb))) >>
              boundary("sleep", IO.sleep(1.milli)) >>
              boundary("cede", IO.cede) >>
              boundary("evalOn", IO(assertEquals(rec.currentTag, "evalOn")).evalOn(ec))
          on(rt)(program)
        }
      }
    }
  }

  real("blocking and interruptible thunks run under the fiber's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        val program = for {
          _ <- tag.set("blocking")
          inBlocking <- IO.blocking(rec.currentTag)
          _ <- tag.set("interruptible")
          inInterruptible <- IO.interruptible(rec.currentTag)
          after <- IO(rec.currentTag)
        } yield {
          assertEquals(inBlocking, "blocking")
          assertEquals(inInterruptible, "interruptible")
          assertEquals(after, "interruptible")
        }
        on(rt)(program)
      }
    }
  }

  real("nested run() on one thread restores the outer slice's state") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        val program = for {
          d <- IO.deferred[Unit]
          _ <- tag.set("waiter")
          // parked on a synchronous EC: completing `d` runs the waiter inside the completer's slice
          waiter <- (d.get >> IO((rec.currentTag, Thread.currentThread())))
            .evalOn(SynchronousEC)
            .start
          _ <- tag.set("completer")
          _ <- IO.sleep(10.millis)
          thread <- IO(Thread.currentThread())
          _ <- d.complete(())
          afterTag <- IO(rec.currentTag)
          sameThread <- IO(Thread.currentThread() eq thread)
          inWaiter <- waiter.joinWithNever
        } yield {
          // the nested run is the point of this test: the waiter ran inside the completer's slice
          assert(sameThread, "completer changed thread across complete")
          assert(inWaiter._2 eq thread, "waiter did not run nested on the completer's thread")
          assertEquals(inWaiter._1, "waiter")
          assertEquals(afterTag, "completer")
          assertEquals(rec.violations.get(), 0)
        }
        on(rt)(program)
      }
    }
  }

  real("multiple hooks compose: resume in order, suspend in reverse") {
    IOLocal[String](null).flatMap { tag =>
      val log = new ConcurrentLinkedQueue[(Long, String)]()
      val a = new Recorder(tag, "a", log)
      val b = new Recorder(tag, "b", log)
      fixedEc.use { ec =>
        withHooks(a, b) { rt =>
          on(rt)(workload(tag, ec)) >>
            eventually(b.resumes.get() == b.suspends.get()) >>
            IO {
              val perThread = toList(log).groupBy(_._1).values.map(_.map(_._2))
              perThread.foreach { events =>
                events.sliding(2).foreach {
                  case List("a.resume", next) => assertEquals(next, "b.resume")
                  case List("b.suspend", next) => assertEquals(next, "a.suspend")
                  case List("a.change", next) => assertEquals(next, "b.change")
                  case _ => ()
                }
              }
              assert(a.resumes.get() > 0)
              assertEquals(a.resumes.get(), b.resumes.get())
              assertEquals(a.violations.get() + b.violations.get(), 0)
            }
        }
      }
    }
  }

  List(false, true).foreach { composed =>
    real(s"successful null tokens receive changes and cleanup (composed=$composed)") {
      IOLocal(0).flatMap { tag =>
        val changes = new AtomicInteger
        val suspends = new ConcurrentLinkedQueue[Boolean]()
        val hook = new FiberHooks {
          def onResume(locals: FiberLocals): AnyRef = null
          def onLocalsChange(locals: FiberLocals): Unit = { changes.incrementAndGet(); () }
          def onSuspend(token: AnyRef): Unit = { suspends.add(token eq null); () }
        }
        singleThreadRuntime(if (composed) List(hook, hook) else List(hook), _.printStackTrace())
          .use {
            case (rt, ec) =>
              on(rt)(tag.set(1)) >> onExecutor(ec) {
                assertEquals(changes.get(), if (composed) 2 else 1)
                assertEquals(toList(suspends), List.fill(if (composed) 2 else 1)(true))
              }
          }
      }
    }
  }

  real("overlapping handoff keeps the old slice's cleanup token on its original thread") {
    IOLocal[String](null).flatMap { tag =>
      val oldSuspending = new CountDownLatch(1)
      val newSuspended = new CountDownLatch(1)
      val oldSuspended = new CountDownLatch(1)
      val resumes = new AtomicInteger
      val rec = new Recorder(tag)
      val errors = new ConcurrentLinkedQueue[Throwable]()
      final class Token(val index: Int, val thread: Thread, val user: AnyRef)
      val hook = new FiberHooks {
        def onResume(locals: FiberLocals): AnyRef =
          new Token(resumes.incrementAndGet(), Thread.currentThread(), rec.onResume(locals))
        def onLocalsChange(locals: FiberLocals): Unit = rec.onLocalsChange(locals)
        def onSuspend(token: AnyRef): Unit = {
          val t = token.asInstanceOf[Token]
          assert(t.thread eq Thread.currentThread())
          if (t.index == 1) {
            oldSuspending.countDown()
            awaitLatch(newSuspended)
            rec.onSuspend(t.user)
            oldSuspended.countDown()
          } else {
            rec.onSuspend(t.user)
            newSuspended.countDown()
          }
        }
      }
      executorRuntime(2, List(hook), t => { errors.add(t); () }).use {
        case (rt, _) =>
          (on(rt)(tag.set("old") >> IO.cede >> IO(awaitLatch(oldSuspending)) >>
            tag.set("new") >> IO(assertEquals(rec.currentTag, "new"))) >>
            IO.blocking(awaitLatch(oldSuspended)) >> IO {
              assertEquals(resumes.get(), 2)
              assertEquals(rec.suspends.get(), 2)
              assertEquals(rec.violations.get(), 0)
              assertEquals(toList(errors), Nil)
            }).guarantee(IO { oldSuspending.countDown(); newSuspended.countDown() })
      }
    }
  }

  testUnit("composition uses a single hook directly and returns null for no hooks") {
    val hook = new FiberHooks {
      def onResume(locals: FiberLocals): AnyRef = null
      def onLocalsChange(locals: FiberLocals): Unit = ()
      def onSuspend(token: AnyRef): Unit = ()
    }
    assert(FiberHooks.compose(List(hook)) eq hook)
    assertEquals(FiberHooks.compose(Nil), null)
  }

  testUnit("composition preserves mixed null and non-null tokens and callback order") {
    val first = new AnyRef
    val second = Array[AnyRef](new AnyRef)
    val locals = new FiberLocals {
      def getLocal[A](local: IOLocal[A]): A = local.getOrDefault(IOLocalState.empty)
    }
    val cases = List(
      List(null, null),
      List(null, null, null),
      List(first, null),
      List(null, first),
      List(first, second),
      List(null, first, null),
      List(first, null, second),
      List(null, null, second)
    )

    cases.foreach { tokens =>
      val events = new ConcurrentLinkedQueue[String]()
      val hooks = FiberHooks.compose(tokens.zipWithIndex.map {
        case (token, index) =>
          new FiberHooks {
            private val nestedToken = if (token eq null) null else new AnyRef
            private var resumes = 0
            private var suspends = 0
            def onResume(state: FiberLocals): AnyRef = {
              assert(state eq locals)
              events.add(s"$index.resume")
              resumes += 1
              if (resumes == 1) token else nestedToken
            }
            def onLocalsChange(state: FiberLocals): Unit = {
              assert(state eq locals)
              events.add(s"$index.change"): Unit
            }
            def onSuspend(actual: AnyRef): Unit = {
              assert(actual eq (if (suspends == 0) nestedToken else token))
              suspends += 1
              events.add(s"$index.suspend"): Unit
            }
          }
      })
      val outer = hooks.onResume(locals)
      // A later slice can begin before the old slice suspends; tokens must stay independent.
      val inner = hooks.onResume(locals)
      hooks.onLocalsChange(locals)
      hooks.onSuspend(inner)
      hooks.onSuspend(outer)
      val indices = tokens.indices.toList
      assertEquals(
        toList(events),
        indices.map(i => s"$i.resume") ++ indices.map(i => s"$i.resume") ++
          indices.map(i => s"$i.change") ++ indices.reverse.map(i => s"$i.suspend") ++
          indices.reverse.map(i => s"$i.suspend")
      )
    }
  }

  // Deliberately broken hooks are exercised directly, outside a fiber: an escaping exception
  // violates the runtime contract and can strand a running fiber.
  List(1, 2, 3).foreach { hookCount =>
    List("resume", "change", "suspend").foreach { phase =>
      testUnit(s"hook exceptions escape dispatch without recovery ($phase, hooks=$hookCount)") {
        val failure = new IllegalStateException("hook failure")
        val events = new ConcurrentLinkedQueue[String]()
        val token = new AnyRef
        val locals = new FiberLocals {
          def getLocal[A](local: IOLocal[A]): A = local.getOrDefault(IOLocalState.empty)
        }
        def hook(name: String, failing: Boolean): FiberHooks = new FiberHooks {
          private def record(event: String): Unit = {
            events.add(s"$name.$event")
            if (failing && phase == event) throw failure
          }
          def onResume(state: FiberLocals): AnyRef = {
            assert(state eq locals)
            record("resume")
            token
          }
          def onLocalsChange(state: FiberLocals): Unit = {
            assert(state eq locals)
            record("change")
          }
          def onSuspend(t: AnyRef): Unit = {
            assert(t eq token)
            record("suspend")
          }
        }
        val failing = hook("failing", true)
        val hooks = FiberHooks.compose(
          if (hookCount == 3) List(hook("before", false), failing, hook("after", false))
          else if (hookCount == 2) List(hook("before", false), failing)
          else List(failing))
        val thrown = intercept[IllegalStateException] {
          phase match {
            case "resume" => hooks.onResume(locals); ()
            case "change" =>
              hooks.onResume(locals)
              events.clear()
              hooks.onLocalsChange(locals)
            case "suspend" =>
              val t = hooks.onResume(locals)
              events.clear()
              hooks.onSuspend(t)
          }
        }
        assert(thrown eq failure)
        val expected =
          if (hookCount == 1) List(s"failing.$phase")
          else if (phase == "suspend" && hookCount == 2) List("failing.suspend")
          else if (phase == "suspend") List("after.suspend", "failing.suspend")
          else List(s"before.$phase", s"failing.$phase")
        assertEquals(toList(events), expected)
      }
    }
  }

  def awaitLatch(latch: CountDownLatch): Unit = {
    // Evaluate outside assert: MUnit serializes assertions, so blocking inside one can prevent
    // another thread from reaching the assertion that precedes its handshake signal.
    val completed = latch.await(5, TimeUnit.SECONDS)
    assert(completed, "timed out waiting for hook test handshake")
  }

  real("a runtime without hooks is unaffected while the flag is on") {
    IOLocal(0).flatMap { local =>
      val program = local.set(1) >> IO.cede >> IO.sleep(1.milli) >> local.update(_ + 1) >>
        local.get.start.flatMap(_.joinWithNever)
      program.map { v =>
        assertEquals(v, 2)
        assert(IORuntime.global.fiberHooks eq null)
      }
    }
  }

  real("cancelation finalizers run under the canceled fiber's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        val program = for {
          seen <- IO.deferred[(String, String)]
          started <- IO.deferred[Unit]
          _ <- tag.set("victim")
          fiber <- (started.complete(()) >> IO.never[Unit])
            .onCancel(IO(rec.currentTag).flatMap(t => seen.complete((t, null)).void))
            .start
          _ <- tag.set("canceler")
          _ <- started.get
          _ <- fiber.cancel
          inFinalizer <- seen.get
          after <- IO(rec.currentTag)
        } yield {
          assertEquals(inFinalizer._1, "victim")
          assertEquals(after, "canceler")
        }
        on(rt)(program)
      }
    }
  }

  def fixedEc: Resource[IO, ExecutionContext] =
    Resource
      .make(IO(Executors.newFixedThreadPool(2)))(es => IO(es.shutdown()))
      .map(ExecutionContext.fromExecutorService(_))
}

object FiberHooksSuite {

  def on[A](rt: IORuntime)(io: IO[A]): IO[A] =
    IO.fromFuture(IO(io.unsafeToFuture()(rt)))

  def singleThreadRuntime(
      hooks: List[FiberHooks],
      reporter: Throwable => Unit): Resource[IO, (IORuntime, ExecutionContext)] =
    executorRuntime(1, hooks, reporter)

  def executorRuntime(
      threads: Int,
      hooks: List[FiberHooks],
      reporter: Throwable => Unit): Resource[IO, (IORuntime, ExecutionContext)] =
    Resource.make(IO(Executors.newFixedThreadPool(threads)))(es => IO(es.shutdown())).flatMap {
      es =>
        val ec = ExecutionContext.fromExecutorService(es, reporter)
        Resource.make(IO {
          val builder =
            IORuntime.builder().setCompute(ec, () => ()).setFailureReporter(reporter)
          hooks.foreach(builder.addFiberHooks(_))
          (builder.build(), ec)
        }) { case (rt, _) => IO(rt.shutdown()) }
    }

  def onExecutor[A](ec: ExecutionContext)(f: => A): IO[A] =
    IO.async_[A](cb => ec.execute(() => cb(Try(f).toEither)))

  /**
   * Runs tasks inline on the calling thread, so a fiber resumed through it runs nested.
   */
  object SynchronousEC extends ExecutionContext {
    def execute(runnable: Runnable): Unit = runnable.run()
    def reportFailure(t: Throwable): Unit = t.printStackTrace()
  }

  def toList[A](q: ConcurrentLinkedQueue[A]): List[A] = {
    val b = List.newBuilder[A]
    val it = q.iterator()
    while (it.hasNext) b += it.next()
    b.result()
  }

  /**
   * Tracks, per thread, the tag of the fiber the hooks believe is running (`currentTag`), and
   * checks that every `onSuspend` gets the token of the most recent unmatched `onResume` on the
   * same thread.
   */
  final class Recorder(
      tag: IOLocal[String],
      name: String = "",
      log: ConcurrentLinkedQueue[(Long, String)] = null)
      extends FiberHooks {

    final class Token(val thread: Thread, val previous: String)

    val resumes = new AtomicInteger
    val suspends = new AtomicInteger
    val changes = new AtomicInteger
    val violations = new AtomicInteger
    val resumeTags = new ConcurrentLinkedQueue[(Int, String)]()

    private[this] val current = new ThreadLocal[String]
    private[this] val stack = new ThreadLocal[java.util.ArrayDeque[Token]] {
      override def initialValue() = new java.util.ArrayDeque[Token]()
    }

    def currentTag: String = current.get()

    private[this] def record(event: String): Unit =
      if (log ne null) {
        log.add((Thread.currentThread().getId, s"$name.$event"))
        ()
      }

    def onResume(locals: FiberLocals): AnyRef = {
      resumes.incrementAndGet()
      val t = locals.getLocal(tag)
      resumeTags.add((System.identityHashCode(locals), t))
      val token = new Token(Thread.currentThread(), current.get())
      stack.get().push(token)
      current.set(t)
      record("resume")
      token
    }

    def onLocalsChange(locals: FiberLocals): Unit = {
      changes.incrementAndGet()
      current.set(locals.getLocal(tag))
      record("change")
    }

    def onSuspend(token: AnyRef): Unit = {
      suspends.incrementAndGet()
      val t = token.asInstanceOf[Token]
      if (t.thread ne Thread.currentThread()) violations.incrementAndGet(): Unit
      if (stack.get().poll() ne t) violations.incrementAndGet(): Unit
      current.set(t.previous)
      record("suspend")
    }
  }

}
