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

package cats.effect.std

import cats.effect.kernel.{Concurrent, Deferred, Ref, Resource}
import cats.effect.kernel.syntax.all._
import cats.syntax.all._

/**
 * Represents a scope where resources can be created and shared among borrowers.
 */
trait Lender[F[_]] {

  /**
   * Creates a resource and makes it available to borrowers until the offering is revoked.
   *
   * @param resource
   *   the resource to lend
   * @return
   *   a offering for the lent resource
   */
  def offer[A](resource: Resource[F, A], maxPermits: Long): F[Lender.Offer[F, A]]
}

/**
 * Provides a scope where resources can be allocated and the same value used by multiple
 * callers. The scope guarantees that all resources offered by the scopewill be finalized before
 * the scope closes.
 *
 * @note
 *   While Lender scopes guarantee resource safety, it is easy to misuse borrowed resources such
 *   that finalizing the Lender deadlocks. When borrowing resources to another fiber, you must
 *   ensure the borrow will be canceled before the Lender's scope closes.
 */
object Lender {

  /**
   * A borrowable resource that can be eventually revoked. When a caller tries to borrow it
   * after revocation, they will get `None`. Otherwise, the resource is guaranteed to not be
   * finalized for the length of the borrow.
   */
  trait Offer[F[_], A] {

    /**
     * Borrow the resource if it has not been revoked.
     */
    def borrow: Resource[F, Option[A]]

    /**
     * Revoke the offer, signaling that the resource should be released once all borrowers have
     * returned it. Any error raised by the resource finalizer is propagated. This method is
     * uncancelable.
     */
    def revoke: F[Unit]

    /**
     * Wait for the offer to be revoked and all borrows returned. Any error raised by the
     * resource finalizer is propagated.
     */
    def revoked: F[Unit]
  }

  /**
   * Open a Lender scope.
   */
  def apply[F[_]](implicit F: Concurrent[F]): Resource[F, Lender[F]] = for {
    supervisor <- Supervisor[F](await = false)
  } yield new Lender[F] {
    def offer[A](resource: Resource[F, A], maxPermits: Long): F[Lender.Offer[F, A]] =
      F.uncancelable { poll =>
        for {
          lease <- poll(createLease(resource, maxPermits))
          cleanupStarted <- Deferred[F, Unit]
          cleanupFiber <- supervisor.supervise(
            F.uncancelable(poll => cleanupStarted.complete(()) *> poll(lease.revoked))
              .guarantee(lease.revoke))
          // wait for the cleanup fiber to start, or if is terminated because
          // the supervisor got closed, clean up immediately.
          _ <- cleanupStarted.get.race(cleanupFiber.join *> lease.revoke)
        } yield lease
      }
  }

  private def createLease[F[_], A](resource: Resource[F, A], maxPermits: Long)(
      implicit F: Concurrent[F]): F[Lender.Offer[F, A]] =
    F.uncancelable { poll =>
      for {
        semaphore <- Semaphore[F](maxPermits)
        closed <- Deferred[F, Unit]

        allocated <- poll(resource.allocated)
        (value, finalizer) = allocated

        leaseRevoked <- Deferred[F, Either[Throwable, Unit]]
      } yield new Offer[F, A] {
        def borrow: Resource[F, Option[A]] =
          Resource.makeFull[F, Option[A]] { poll =>
            // Both sides of the race can complete, so the Ref ensures we get the value out safely
            // See #3456
            Ref.of[F, Boolean](false).flatMap { acquired =>
              val wasClosed = poll {
                closed
                  .get
                  .race(F.uncancelable(poll => poll(semaphore.acquire) *> acquired.set(true)))
              }.map(_.isLeft)

              (wasClosed, acquired.get)
                .flatMapN {
                  case (false, true) => value.some.pure[F]
                  case (true, true) => semaphore.release.as(Option.empty[A])
                  case (_, false) => Option.empty[A].pure[F]
                }
                // The race could also be canceled but the acquire complete
                .onCancel(acquired.get.ifM(semaphore.release, F.unit))
            }
          } { _.traverse_(_ => semaphore.release) }

        def revoke: F[Unit] = F.uncancelable { _ =>
          closed
            .complete(())
            .ifM(
              semaphore.acquireN(maxPermits) *>
                finalizer
                  .attempt
                  .flatMap(result => leaseRevoked.complete(result).void *> result.liftTo[F]),
              leaseRevoked.get.flatMap(_.liftTo[F])
            )
        }

        def revoked: F[Unit] = leaseRevoked.get.flatMap(_.liftTo[F])
      }
    }

}
