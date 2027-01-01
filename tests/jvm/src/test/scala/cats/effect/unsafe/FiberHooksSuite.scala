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

  real("onStart supplies stable distinct fiber identities before execution") {
    IOLocal(0).flatMap { local =>
      List(1, 2, 3).traverse_ { count =>
        val starts = new ConcurrentLinkedQueue[(Int, Int)]()
        val identities = new ConcurrentLinkedQueue[FiberLocals]()
        val changes = new AtomicInteger()
        def known(locals: FiberLocals): Boolean = toList(identities).exists(_ eq locals)
        def hook(index: Int): FiberHooks = new FiberHooks {
          override def onStart(locals: FiberLocals): Unit = {
            if (index == 1) {
              assert(!known(locals), "fiber was started more than once")
              identities.add(locals)
            } else assert(known(locals))
            starts.add((index, locals.getLocal(local)))
            ()
          }
          def onResume(locals: FiberLocals): AnyRef = {
            assert(known(locals), "resume did not receive the creation identity")
            null
          }
          def onLocalsChange(locals: FiberLocals): Unit = {
            assert(known(locals), "change did not receive the creation identity")
            changes.incrementAndGet()
            ()
          }
          def onSuspend(token: AnyRef): Unit = ()
        }
        withHooks((1 to count).map(hook): _*) { rt =>
          val program = for {
            root <- local.get
            _ <- local.set(42)
            _ <- IO.cede
            child <- (IO.cede >> local.get).start.flatMap(_.joinWithNever)
            pair <- IO.racePair(local.get, local.get).flatMap {
              case Left((a, b)) => (IO.pure(a), b.join).tupled
              case Right((a, b)) => (a.join, IO.pure(b)).tupled
            }
            left <- pair._1.embedNever
            right <- pair._2.embedNever
          } yield (root, child, left, right)
          on(rt)(program).map { result =>
            assertEquals(result, (0, 42, 42, 42))
            assertEquals(changes.get(), count)
            assertEquals(toList(identities).size, 4)
            val rootEvents = (1 to count).map(i => (i, 0)).toList
            val childEvents = (1 to count).map(i => (i, 42)).toList
            assertEquals(toList(starts), rootEvents ++ List.fill(3)(childEvents).flatten)
          }
        }
      }
    }
  }

  def withHooks[A](hooks: FiberHooks*)(f: IORuntime => IO[A]): IO[A] =
    Resource
      .make(IO {
        val builder = IORuntime.builder()
        hooks.foreach(builder.addFiberHooks(_))
        builder.build()
      })(rt => IO(rt.shutdown()))
      .use(f)

  // The result can be observed before the final onSuspend returns.
  def eventually(cond: => Boolean): IO[Unit] =
    (IO.sleep(10.millis) >> IO(cond)).iterateUntil(identity).timeout(5.seconds).void

  def workload(tag: IOLocal[String], ec: ExecutionContext): IO[Unit] =
    (1 to 8).toList.parTraverse_ { i =>
      tag.set(s"w$i") >> IO.cede >> IO.sleep(1.milli) >>
        IO.async_[Unit](cb => ec.execute(() => cb(Right(())))) >>
        IO.blocking(()) >> IO.unit.evalOn(ec) >> tag.update(_ + "!")
    }

  real("a hook restores thread context across scheduling boundaries") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      fixedEc.use { ec =>
        withHooks(rec) { rt =>
          on(rt)(workload(tag, ec).replicateA_(20)) >>
            eventually(rec.resumes.get() == rec.suspends.get()) >> IO {
              assert(rec.resumes.get() > 0)
              assertEquals(rec.violations.get(), 0)
            }
        }
      }
    }
  }

  real("two hooks maintain independent tenant and trace contexts") {
    (IOLocal("default-tenant"), IOLocal("default-trace")).tupled.flatMap {
      case (tenant, trace) =>
        val tenantHook = new Recorder(tenant)
        val traceHook = new Recorder(trace)
        withHooks(tenantHook, traceHook) { rt =>
          val context = IO((tenantHook.currentTag, traceHook.currentTag))
          val program = for {
            _ <- tenant.set("alice")
            _ <- trace.set("request")
            _ <- IO.cede
            onCompute <- context
            onBlocking <- IO.blocking((tenantHook.currentTag, traceHook.currentTag))
            inChild <- context.start.flatMap(_.joinWithNever)
            inScope <- tenant.asLocal[IO].local(context)(_ => "bob")
            after <- context
          } yield {
            assertEquals(onCompute, ("alice", "request"))
            assertEquals(onBlocking, onCompute)
            assertEquals(inChild, onCompute)
            assertEquals(inScope, ("bob", "request"))
            assertEquals(after, onCompute)
          }
          on(rt)(program) >> eventually(tenantHook.resumes.get() == tenantHook.suspends.get() &&
            traceHook.resumes.get() == traceHook.suspends.get()) >> IO {
            assertEquals(tenantHook.violations.get(), 0)
            assertEquals(traceHook.violations.get(), 0)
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
        on(rt)(tag.set("inherited") >> IO(rec.currentTag).start.flatMap(_.joinWithNever)).map(
          seen => assertEquals(seen, "inherited"))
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
              before <- IO(toList(rec.resumeTags).count(_.contains(name)))
              _ <- op
              after <- IO(toList(rec.resumeTags).count(_.contains(name)))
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
          // Completing d runs the waiter inside the completer's slice.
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

  real("a null resume token still receives local changes and cleanup") {
    val hook = new NullTokenHook
    singleThreadRuntime(List(hook), _.printStackTrace()).use {
      case (rt, ec) =>
        on(rt)(IOLocal(0).flatMap(_.set(1))) >> onExecutor(ec) {
          assertEquals(hook.changes.get(), 1)
          assertEquals(toList(hook.suspends), List(true))
        }
    }
  }

  real("composed hooks each receive cleanup for their null tokens") {
    val first = new NullTokenHook
    val second = new NullTokenHook
    singleThreadRuntime(List(first, second), _.printStackTrace()).use {
      case (rt, ec) =>
        on(rt)(IOLocal(0).flatMap(_.set(1))) >> onExecutor(ec) {
          assertEquals(first.changes.get(), 1)
          assertEquals(second.changes.get(), 1)
          assertEquals(toList(first.suspends), List(true))
          assertEquals(toList(second.suspends), List(true))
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

  testUnit("composition uses a single hook directly and the no-op hook for no hooks") {
    val hook = new FiberHooks {
      def onResume(locals: FiberLocals): AnyRef = null
      def onLocalsChange(locals: FiberLocals): Unit = ()
      def onSuspend(token: AnyRef): Unit = ()
    }
    assert(FiberHooks.compose(List(hook)) eq hook)
    assert(FiberHooks.compose(Nil) eq FiberHooks.Noop)
  }

  testUnit("two hooks preserve token identity and callback order") {
    val token = new AnyRef
    val arrayToken = Array[AnyRef](new AnyRef)
    checkComposition(List(null, null))
    checkComposition(List(token, null))
    checkComposition(List(null, token))
    checkComposition(List(token, arrayToken))
  }

  testUnit("larger compositions preserve null token positions and callback order") {
    val token = new AnyRef
    val arrayToken = Array[AnyRef](new AnyRef)
    checkComposition(List(null, null, null))
    checkComposition(List(null, token, null))
    checkComposition(List(token, null, arrayToken))
    checkComposition(List(null, null, arrayToken))
  }

  private def checkComposition(tokens: List[AnyRef]): Unit = {
    val locals = new FiberLocals {
      def getLocal[A](local: IOLocal[A]): A = local.getOrDefault(IOLocalState.empty)
    }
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

  def awaitLatch(latch: CountDownLatch): Unit = {
    // Wait outside assert: MUnit serializes assertions.
    val completed = latch.await(5, TimeUnit.SECONDS)
    assert(completed, "timed out waiting for hook test handshake")
  }

  real("cancelation finalizers run under the canceled fiber's locals") {
    IOLocal[String](null).flatMap { tag =>
      val rec = new Recorder(tag)
      withHooks(rec) { rt =>
        val program = for {
          seen <- IO.deferred[String]
          started <- IO.deferred[Unit]
          _ <- tag.set("victim")
          fiber <- (started.complete(()) >> IO
            .never[Unit]).onCancel(IO(rec.currentTag).flatMap(t => seen.complete(t).void)).start
          _ <- tag.set("canceler")
          _ <- started.get
          _ <- fiber.cancel
          inFinalizer <- seen.get
          after <- IO(rec.currentTag)
        } yield {
          assertEquals(inFinalizer, "victim")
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

  final class NullTokenHook extends FiberHooks {
    val changes = new AtomicInteger
    val suspends = new ConcurrentLinkedQueue[Boolean]()

    def onResume(locals: FiberLocals): AnyRef = null
    def onLocalsChange(locals: FiberLocals): Unit = { changes.incrementAndGet(); () }
    def onSuspend(token: AnyRef): Unit = { suspends.add(token eq null); () }
  }

  // Checks per-thread token pairing and tracks the published local value.
  final class Recorder(tag: IOLocal[String]) extends FiberHooks {

    final class Token(val thread: Thread, val previous: String)

    val resumes = new AtomicInteger
    val suspends = new AtomicInteger
    val changes = new AtomicInteger
    val violations = new AtomicInteger
    val resumeTags = new ConcurrentLinkedQueue[Option[String]]()

    private[this] val current = new ThreadLocal[String]
    private[this] val stack = new ThreadLocal[java.util.ArrayDeque[Token]] {
      override def initialValue() = new java.util.ArrayDeque[Token]()
    }

    def currentTag: String = current.get()

    def onResume(locals: FiberLocals): AnyRef = {
      resumes.incrementAndGet()
      val t = locals.getLocal(tag)
      resumeTags.add(Option(t))
      val token = new Token(Thread.currentThread(), current.get())
      stack.get().push(token)
      current.set(t)
      token
    }

    def onLocalsChange(locals: FiberLocals): Unit = {
      changes.incrementAndGet()
      current.set(locals.getLocal(tag))
    }

    def onSuspend(token: AnyRef): Unit = {
      suspends.incrementAndGet()
      val t = token.asInstanceOf[Token]
      if (t.thread ne Thread.currentThread()) violations.incrementAndGet(): Unit
      if (stack.get().poll() ne t) violations.incrementAndGet(): Unit
      current.set(t.previous)
    }
  }

}
