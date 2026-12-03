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

import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import java.util.concurrent.atomic.AtomicInteger

class FiberHooksSuite extends BaseSuite {

  import FiberHooksSuite._

  /**
   * Runs `f` against a dedicated runtime with `hooks` installed.
   */
  def withHooks[A](hooks: FiberHooks*)(f: IORuntime => IO[A]): IO[A] =
    withHooksAndReporter(hooks: _*)(_.printStackTrace())(f)

  def withHooksAndReporter[A](hooks: FiberHooks*)(reporter: Throwable => Unit)(
      f: IORuntime => IO[A]): IO[A] =
    Resource
      .make(IO {
        val builder = IORuntime.builder().setFailureReporter(reporter)
        hooks.foreach(builder.addFiberHooks(_))
        builder.build()
      })(rt => IO(rt.shutdown()))
      .use(f)

  def on[A](rt: IORuntime)(io: IO[A]): IO[A] =
    IO.fromFuture(IO(io.unsafeToFuture()(rt)))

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
        withHooks(rec) { rt =>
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
            boundary("async", IO.async_[Unit](cb => ec.execute(() => cb(Right(()))))) >>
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

  real("a throwing hook is reported and does not break the program or other hooks") {
    IOLocal[String](null).flatMap { tag =>
      val reported = new AtomicInteger
      val throwing =
        new Throwing(throwOnResume = true, throwOnLocalsChange = true, throwOnSuspend = true)
      val rec = new Recorder(tag)
      fixedEc.use { ec =>
        withHooksAndReporter(throwing, rec)(_ => reported.incrementAndGet(): Unit) { rt =>
          on(rt)(workload(tag, ec) >> tag.set("ok") >> IO.cede >> tag.get).flatMap { result =>
            eventually(rec.resumes.get() == rec.suspends.get()) >> IO {
              assertEquals(result, "ok")
              assert(reported.get() > 0)
              assertEquals(rec.violations.get(), 0)
            }
          }
        }
      }
    }
  }

  real("onSuspend is skipped for a hook whose onResume threw") {
    val reported = new AtomicInteger
    val throwing =
      new Throwing(throwOnResume = true, throwOnLocalsChange = false, throwOnSuspend = false)
    withHooksAndReporter(throwing)(_ => reported.incrementAndGet(): Unit) { rt =>
      on(rt)(IO.cede >> IO.sleep(1.milli) >> IO.pure(42)).flatMap { result =>
        IO {
          assertEquals(result, 42)
          assert(throwing.resumes.get() > 0)
          assertEquals(throwing.suspends.get(), 0)
          assertEquals(reported.get(), throwing.resumes.get())
        }
      }
    }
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

  final class Throwing(
      throwOnResume: Boolean,
      throwOnLocalsChange: Boolean,
      throwOnSuspend: Boolean)
      extends FiberHooks {
    val resumes = new AtomicInteger
    val suspends = new AtomicInteger

    def onResume(locals: FiberLocals): AnyRef = {
      resumes.incrementAndGet()
      if (throwOnResume) throw new RuntimeException("onResume") else null
    }

    def onLocalsChange(locals: FiberLocals): Unit =
      if (throwOnLocalsChange) throw new RuntimeException("onLocalsChange")

    def onSuspend(token: AnyRef): Unit = {
      suspends.incrementAndGet()
      if (throwOnSuspend) throw new RuntimeException("onSuspend")
    }
  }
}
