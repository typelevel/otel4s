/*
 * Copyright 2022 Typelevel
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

package org.typelevel.otel4s.trace

import cats.Applicative
import cats.arrow.FunctionK
import cats.effect.kernel.Resource
import cats.mtl.LiftKind
import cats.~>

import scala.concurrent.duration.FiniteDuration

/** A started span whose completion is owned by the caller.
  *
  * Obtain a handle with [[SpanOps.startUnmanagedHandle]]. Complete it on every terminal outcome, including
  * cancellation. The handle has no automatic cleanup when the effect that created it finishes.
  */
sealed trait SpanHandle[F[_]] {

  /** The span to annotate. Use `complete` to end it and apply its finalization strategy. Calling `span.end` directly
    * bypasses the handle's completion coordination.
    */
  def span: Span[F]

  /** Makes the actual span current while an effect runs, restoring the previous context on every exit. Traced effects
    * do not complete the handle. To preserve baggage and other context values for deferred work, capture the complete
    * context while this transformation is applied, as with `SpanOps.Res.trace`.
    */
  def trace: F ~> F

  /** Applies the configured finalization strategy and ends the span using the current time.
    *
    * The first completion selects the outcome and end timestamp. Further calls do nothing, including while completion
    * is in progress. Returning from a later call does not mean the first completion has finished.
    *
    * Finalization and span end run uncancelably in the span's tracing scope. If finalization fails, the span is still
    * ended and the failure is propagated to the first completion caller.
    */
  def complete(exitCase: Resource.ExitCase): F[Unit]

  /** Completes the span with an explicit end timestamp, applying the same coordination as `complete`.
    *
    * The timestamp is measured since the epoch, such as a value from `Clock[F].realTime`. Supplying it allows metrics
    * and span duration to share a completion boundary captured before telemetry is recorded.
    */
  def complete(exitCase: Resource.ExitCase, timestamp: FiniteDuration): F[Unit]

  /** Lifts the handle while sharing its completion ownership with the original handle. */
  def liftTo[G[_]](implicit lift: LiftKind[F, G]): SpanHandle[G] =
    new SpanHandle.Lifted(this)

}

object SpanHandle {
  private[otel4s] trait Unsealed[F[_]] extends SpanHandle[F]

  private[otel4s] def apply[F[_]](
      span: Span[F],
      trace: F ~> F,
      finish: (Resource.ExitCase, Option[FiniteDuration]) => F[Unit]
  ): SpanHandle[F] =
    new Impl(span, trace, finish)

  private[otel4s] def noop[F[_]: Applicative]: SpanHandle[F] =
    new Impl(Span.fromBackend(Span.Backend.noop), FunctionK.id, (_, _) => Applicative[F].unit)

  private class Impl[F[_]](
      val span: Span[F],
      val trace: F ~> F,
      finish: (Resource.ExitCase, Option[FiniteDuration]) => F[Unit],
  ) extends SpanHandle[F] {

    def complete(exitCase: Resource.ExitCase): F[Unit] =
      finish(exitCase, None)

    def complete(exitCase: Resource.ExitCase, timestamp: FiniteDuration): F[Unit] =
      finish(exitCase, Some(timestamp))

  }

  private class Lifted[F[_], G[_]](handle: SpanHandle[F])(implicit lift: LiftKind[F, G]) extends SpanHandle[G] {
    def span: Span[G] = handle.span.liftTo[G]
    def trace: G ~> G = lift.liftScope(handle.trace)
    def complete(exitCase: Resource.ExitCase): G[Unit] = lift(handle.complete(exitCase))
    def complete(exitCase: Resource.ExitCase, timestamp: FiniteDuration): G[Unit] =
      lift(handle.complete(exitCase, timestamp))
  }

}
