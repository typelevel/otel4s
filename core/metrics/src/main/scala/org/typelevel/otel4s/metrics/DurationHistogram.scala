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

package org.typelevel.otel4s
package metrics

import cats.Applicative
import cats.Functor
import cats.effect.kernel.MonadCancel
import cats.effect.kernel.Resource
import cats.mtl.LiftValue
import cats.syntax.functor._
import org.typelevel.otel4s.metrics.meta.InstrumentMeta

import java.util.concurrent.TimeUnit._
import scala.collection.immutable
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.duration.TimeUnit

/** A histogram that records durations in the time unit specified at creation.
  *
  * Recorded durations are converted to the instrument's unit automatically.
  *
  * @tparam F
  *   the higher-kinded type of a polymorphic effect
  */
sealed trait DurationHistogram[F[_]] extends DurationHistogramMacro[F] {

  /** The time unit of this histogram's measurements.
    */
  def timeUnit: TimeUnit = backend.timeUnit

  /** Modify the context `F` using an implicit [[cats.mtl.LiftValue]] from `F` to `G`.
    */
  def liftTo[G[_]](implicit F: MonadCancel[F, _], G: MonadCancel[G, _], lift: LiftValue[F, G]): DurationHistogram[G] =
    DurationHistogram.fromBackend(backend.liftTo[G])

}

object DurationHistogram {
  private[otel4s] trait Unsealed[F[_]] extends DurationHistogram[F]

  /** A builder of [[DurationHistogram]].
    *
    * @tparam F
    *   the higher-kinded type of a polymorphic effect
    */
  sealed trait Builder[F[_]] {

    /** Sets the description for this histogram.
      *
      * @see
      *   [[https://github.com/open-telemetry/opentelemetry-specification/blob/main/specification/metrics/api.md#instrument-description Instrument Description]]
      *
      * @param description
      *   the description to use
      */
    def withDescription(description: String): Builder[F]

    /** Sets the explicit bucket boundaries for this histogram, expressed in the configured time unit.
      *
      * @see
      *   [[https://github.com/open-telemetry/opentelemetry-specification/blob/main/specification/metrics/api.md#instrument-advisory-parameter-explicitbucketboundaries Explicit bucket boundaries]]
      *
      * @param boundaries
      *   the boundaries to use
      */
    def withExplicitBucketBoundaries(boundaries: BucketBoundaries): Builder[F]

    /** Creates a [[DurationHistogram]] with the given description and bucket boundaries (if any).
      */
    def create: F[DurationHistogram[F]]

    /** Modify the context `F` using an implicit [[cats.mtl.LiftValue]] from `F` to `G`.
      */
    def liftTo[G[_]](implicit F: MonadCancel[F, _], G: MonadCancel[G, _], lift: LiftValue[F, G]): Builder[G] =
      new Builder.Lifted[F, G](this)
  }

  object Builder {
    private[otel4s] trait Unsealed[F[_]] extends Builder[F]

    private[otel4s] final class Lifted[F[_], G[_]](
        builder: Builder[F]
    )(implicit F: MonadCancel[F, _], G: MonadCancel[G, _], lift: LiftValue[F, G])
        extends Builder[G] {

      def withDescription(description: String): Builder[G] =
        builder.withDescription(description).liftTo[G]

      def withExplicitBucketBoundaries(boundaries: BucketBoundaries): Builder[G] =
        builder.withExplicitBucketBoundaries(boundaries).liftTo[G]

      def create: G[DurationHistogram[G]] =
        lift(builder.create).map(_.liftTo[G])
    }

    private[otel4s] final class FromHistogram[F[_]: Functor](
        builder: Histogram.Builder[F, Double],
        timeUnit: TimeUnit
    ) extends Builder[F] {

      def withDescription(description: String): Builder[F] =
        new FromHistogram(builder.withDescription(description), timeUnit)

      def withExplicitBucketBoundaries(boundaries: BucketBoundaries): Builder[F] =
        new FromHistogram(builder.withExplicitBucketBoundaries(boundaries), timeUnit)

      def create: F[DurationHistogram[F]] =
        builder.create.map(histogram => fromBackend(new Backend.FromHistogram(histogram.backend, timeUnit)))
    }

  }

  sealed trait Backend[F[_]] {
    def meta: InstrumentMeta[F]

    def timeUnit: TimeUnit

    /** Records a duration with a set of attributes.
      */
    def record(value: FiniteDuration, attributes: immutable.Iterable[Attribute[_]]): F[Unit]

    /** Records duration of the given effect.
      */
    def recordDuration(attributes: Resource.ExitCase => immutable.Iterable[Attribute[_]]): Resource[F, Unit]

    /** Modify the context `F` using an implicit [[cats.mtl.LiftValue]] from `F` to `G`.
      */
    def liftTo[G[_]](implicit F: MonadCancel[F, _], G: MonadCancel[G, _], lift: LiftValue[F, G]): Backend[G] =
      new Backend.Lifted[F, G](this)
  }

  object Backend {
    private[otel4s] trait Unsealed[F[_]] extends Backend[F]

    private[otel4s] final class Lifted[F[_], G[_]](
        backend: Backend[F]
    )(implicit F: MonadCancel[F, _], G: MonadCancel[G, _], lift: LiftValue[F, G])
        extends Backend[G] {

      def meta: InstrumentMeta[G] =
        backend.meta.liftTo[G]

      def timeUnit: TimeUnit = backend.timeUnit

      def record(value: FiniteDuration, attributes: immutable.Iterable[Attribute[_]]): G[Unit] =
        lift(backend.record(value, attributes))

      def recordDuration(
          attributes: Resource.ExitCase => immutable.Iterable[Attribute[_]]
      ): Resource[G, Unit] =
        backend.recordDuration(attributes).mapK(lift)
    }

    private[otel4s] final class FromHistogram[F[_]](
        histogram: Histogram.Backend[F, Double],
        val timeUnit: TimeUnit
    ) extends Backend[F] {

      def meta: InstrumentMeta[F] = histogram.meta

      def record(value: FiniteDuration, attributes: immutable.Iterable[Attribute[_]]): F[Unit] =
        histogram.record(value.toUnit(timeUnit), attributes)

      def recordDuration(
          attributes: Resource.ExitCase => immutable.Iterable[Attribute[_]]
      ): Resource[F, Unit] =
        histogram.recordDuration(timeUnit, attributes)
    }

  }

  /** Creates a no-op duration histogram.
    */
  def noop[F[_]: Applicative](timeUnit: TimeUnit): DurationHistogram[F] =
    fromBackend(new Backend.FromHistogram(Histogram.noop[F, Double].backend, timeUnit))

  private[otel4s] def fromBackend[F[_]](b: Backend[F]): DurationHistogram[F] =
    new DurationHistogram[F] {
      def backend: Backend[F] = b
    }

  private[otel4s] def builder[F[_]: Functor](
      builder: Histogram.Builder[F, Double],
      timeUnit: TimeUnit
  ): Builder[F] =
    new Builder.FromHistogram(builder.withUnit(unitName(timeUnit)), timeUnit)

  private def unitName(timeUnit: TimeUnit): String =
    timeUnit match {
      case NANOSECONDS  => "ns"
      case MICROSECONDS => "us"
      case MILLISECONDS => "ms"
      case SECONDS      => "s"
      case MINUTES      => "min"
      case HOURS        => "h"
      case DAYS         => "d"
    }

}
