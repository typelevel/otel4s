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

import cats.effect.kernel.Resource

import scala.collection.immutable
import scala.concurrent.duration.FiniteDuration
import scala.quoted.*

private[otel4s] trait DurationHistogramMacro[F[_]] {
  def backend: DurationHistogram.Backend[F]

  /** Records a duration with a set of attributes. */
  inline def record(inline value: FiniteDuration, inline attributes: AttributeOrIterableOnce*): F[Unit] =
    ${ DurationHistogramMacro.record('backend, 'value, 'attributes) }

  /** Records a duration with a set of attributes. */
  inline def record(inline value: FiniteDuration, inline attributes: immutable.Iterable[Attribute[_]]): F[Unit] =
    ${ DurationHistogramMacro.record('backend, 'value, 'attributes) }

  /** Records the elapsed duration of the effect surrounded by this resource. */
  inline def recordDuration(inline attributes: AttributeOrIterableOnce*): Resource[F, Unit] =
    recordDuration(_ => Attributes.from(attributes))

  /** Records the elapsed duration of the effect surrounded by this resource. */
  inline def recordDuration(inline attributes: immutable.Iterable[Attribute[_]]): Resource[F, Unit] =
    recordDuration(_ => attributes)

  /** Records the elapsed duration with attributes derived from the resource exit case. */
  inline def recordDuration(
      inline attributes: Resource.ExitCase => immutable.Iterable[Attribute[_]]
  ): Resource[F, Unit] =
    ${ DurationHistogramMacro.recordDuration('backend, 'attributes) }
}

object DurationHistogramMacro {

  def record[F[_]](
      backend: Expr[DurationHistogram.Backend[F]],
      value: Expr[FiniteDuration],
      attributes: Expr[immutable.Iterable[AttributeOrIterableOnce]]
  )(using Quotes, Type[F]) =
    '{ $backend.meta.whenEnabled($backend.record($value, Attributes.from($attributes))) }

  def recordDuration[F[_]](
      backend: Expr[DurationHistogram.Backend[F]],
      attributes: Expr[Resource.ExitCase => immutable.Iterable[AttributeOrIterableOnce]]
  )(using Quotes, Type[F]) =
    '{
      _root_.cats.effect.kernel.Resource.eval($backend.meta.isEnabled).flatMap { isEnabled =>
        if (isEnabled) $backend.recordDuration(ec => Attributes.from($attributes(ec)))
        else _root_.cats.effect.kernel.Resource.unit
      }
    }

}
