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

private[otel4s] trait DurationHistogramMacro[F[_]] {
  def backend: DurationHistogram.Backend[F]

  /** Records a duration with a set of attributes. */
  def record(value: FiniteDuration, attributes: Attribute[_]*): F[Unit] =
    macro DurationHistogramMacro.record

  /** Records a duration with a set of attributes. */
  def record(value: FiniteDuration, attributes: immutable.Iterable[Attribute[_]]): F[Unit] =
    macro DurationHistogramMacro.recordColl

  /** Records the elapsed duration of the effect surrounded by this resource. */
  def recordDuration(attributes: Attribute[_]*): Resource[F, Unit] =
    macro DurationHistogramMacro.recordDuration

  /** Records the elapsed duration of the effect surrounded by this resource. */
  def recordDuration(attributes: immutable.Iterable[Attribute[_]]): Resource[F, Unit] =
    macro DurationHistogramMacro.recordDurationColl

  /** Records the elapsed duration with attributes derived from the resource exit case. */
  def recordDuration(attributes: Resource.ExitCase => immutable.Iterable[Attribute[_]]): Resource[F, Unit] =
    macro DurationHistogramMacro.recordDurationFuncColl
}

object DurationHistogramMacro {
  import scala.reflect.macros.blackbox

  def record(c: blackbox.Context)(
      value: c.Expr[FiniteDuration],
      attributes: c.Expr[Attribute[_]]*
  ): c.universe.Tree = {
    import c.universe._
    recordColl(c)(value, c.Expr(q"_root_.scala.Seq(..$attributes)"))
  }

  def recordColl(c: blackbox.Context)(
      value: c.Expr[FiniteDuration],
      attributes: c.Expr[immutable.Iterable[Attribute[_]]]
  ): c.universe.Tree = {
    import c.universe._
    val backend = q"${c.prefix}.backend"
    val meta = q"$backend.meta"

    q"$meta.whenEnabled($backend.record($value, $attributes))"
  }

  def recordDuration(c: blackbox.Context)(
      attributes: c.Expr[Attribute[_]]*
  ): c.universe.Tree = {
    import c.universe._
    recordDurationColl(c)(c.Expr(q"_root_.scala.Seq(..$attributes)"))
  }

  def recordDurationColl(c: blackbox.Context)(
      attributes: c.Expr[immutable.Iterable[Attribute[_]]]
  ): c.universe.Tree = {
    import c.universe._
    val backend = q"${c.prefix}.backend"
    val meta = q"$backend.meta"

    q"""
       _root_.cats.effect.kernel.Resource.eval($meta.isEnabled).flatMap { isEnabled =>
         if (isEnabled) $backend.recordDuration(_ => $attributes)
         else _root_.cats.effect.kernel.Resource.unit
       }
     """
  }

  def recordDurationFuncColl(c: blackbox.Context)(
      attributes: c.Expr[Resource.ExitCase => immutable.Iterable[Attribute[_]]]
  ): c.universe.Tree = {
    import c.universe._
    val backend = q"${c.prefix}.backend"
    val meta = q"$backend.meta"

    q"""
       _root_.cats.effect.kernel.Resource.eval($meta.isEnabled).flatMap { isEnabled =>
         if (isEnabled) $backend.recordDuration($attributes)
         else _root_.cats.effect.kernel.Resource.unit
       }
     """
  }

}
