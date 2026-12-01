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
package std

import cats.syntax.all._

class LenderSuite extends BaseSuite {

  real("a resource is lent, then finalized when the scope is closed") {
    for {
      finalized <- Ref.of[IO, Boolean](false)
      resource = Resource.make(IO.unit)(_ => finalized.set(true))
      _ <- Lender[IO].use { lender =>
        for {
          lease <- lender.offer(resource, maxPermits = Long.MaxValue)
          _ <- lease.borrow.use {
            case Some(_) => IO.unit
            case None => IO.raiseError(new RuntimeException("Resource not available"))
          }
        } yield ()
      }
      isFinalized <- finalized.get
    } yield assert(isFinalized)
  }

  real("one resource is lent to multiple fibers in parallel") {
    for {
      c <- CountDownLatch[IO](10)
      releases <- Semaphore[IO](1)
      resource = Resource.make(IO.unit)(_ => releases.acquire)
      _ <- Lender[IO].use { lender =>
        for {
          lease <- lender.offer(resource, maxPermits = 10)
          _ <- List
            .fill(10)(
              lease.borrow.use {
                case Some(_) => c.release *> c.await
                case None => IO.raiseError(new RuntimeException("Resource not available"))
              }
            )
            .parSequence
        } yield ()
      }
    } yield ()
  }

  // leasing a resource after it is revoked fails
  real("leasing a resource after it is revoked fails") {
    Lender[IO].use { lender =>
      for {
        lease <- lender.offer(Resource.make(IO.unit)(_ => IO.unit), maxPermits = 1)
        _ <- lease.revoke
        borrowed <- lease.borrow.use {
          case Some(_) => IO.pure(true)
          case None => IO.pure(false)
        }
      } yield assert(!borrowed)
    }
  }

  ticked("the lender does not complete while the resource is lent to a fiber") {
    implicit ticker =>
      val program = Lender[IO].use { lender =>
        for {
          lease <- lender.offer(Resource.make(IO.unit)(_ => IO.unit), maxPermits = 1)
          started <- Deferred[IO, Unit]
          _ <- lease
            .borrow
            .use {
              case Some(_) => started.complete(()) *> IO.never
              case None => IO.raiseError(new RuntimeException("Resource not available"))
            }
            .start

          _ <- started.get
          _ <- lease.revoke
        } yield ()
      }

      assertNonTerminate(program)
  }

  real("canceling a borrower releases its lease so revocation and lender shutdown can finish") {
    for {
      releases <- Semaphore[IO](1)
      resource = Resource.make(IO.unit)(_ => releases.acquire)
      _ <- Lender[IO].use { lender =>
        for {
          lease <- lender.offer(resource, maxPermits = 1)
          fiber <- lease
            .borrow
            .use {
              case Some(_) => IO.never
              case None => IO.raiseError(new RuntimeException("Resource not available"))
            }
            .start
          _ <- fiber.cancel
          _ <- lease.revoke
        } yield ()
      }
    } yield ()
  }

  real("repeated calls to `revoke` finalize the resource exactly once") {
    for {
      releases <- Semaphore[IO](1)
      resource = Resource.make(IO.unit)(_ => releases.acquire)
      _ <- Lender[IO].use { lender =>
        for {
          lease <- lender.offer(resource, maxPermits = 1)
          _ <- lease.revoke
          _ <- lease.revoke
        } yield ()
      }
    } yield ()
  }

  real("finalizer errors are propagated to concurrent revokers and revoked waiters") {
    val error = new RuntimeException("finalizer failed")
    for {
      finalizations <- Ref.of[IO, Int](0)
      _ <- Lender[IO].use { lender =>
        for {
          lease <- lender.offer(
            Resource.make(IO.unit)(_ =>
              finalizations.update(_ + 1) *> IO.raiseError[Unit](error)),
            maxPermits = 1)
          outcomes <- List(lease.revoke, lease.revoked, lease.revoke).parTraverse(_.attempt)
          count <- finalizations.get
        } yield {
          assert(count == 1)
          assert(outcomes.forall {
            case Left(e) => e eq error
            case Right(_) => false
          })
        }
      }
    } yield ()
  }

  real("lease acquisition failure does not terminate the scope") {
    val resource =
      Resource.make(IO.raiseError[Unit](new RuntimeException("fail")))(_ => IO.unit)
    for {
      _ <- Lender[IO].use { lender =>
        for {
          attempt <- lender.offer(resource, maxPermits = 5).attempt
        } yield assert(attempt.isLeft)
      }
    } yield ()
  }
}
