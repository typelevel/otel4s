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

package org.typelevel.otel4s.oteljava
package trace

import cats.arrow.FunctionK
import cats.effect.Ref
import cats.effect.Resource
import cats.effect.Sync
import cats.effect.syntax.monadCancel._
import cats.syntax.flatMap._
import cats.syntax.foldable._
import cats.syntax.functor._
import io.opentelemetry.api.trace.{SpanBuilder => JSpanBuilder}
import org.typelevel.otel4s.oteljava.context.Context
import org.typelevel.otel4s.trace.Span
import org.typelevel.otel4s.trace.SpanFinalizer
import org.typelevel.otel4s.trace.SpanHandle
import org.typelevel.otel4s.trace.SpanOps
import org.typelevel.otel4s.trace.TraceScope

import scala.concurrent.duration.FiniteDuration

private[oteljava] sealed trait SpanRunner[F[_]] {
  def start(ctx: Option[SpanRunner.RunnerContext]): Resource[F, SpanOps.Res[F]]
  def startUnmanagedHandle(ctx: Option[SpanRunner.RunnerContext]): F[SpanHandle[F]]
}

private[oteljava] object SpanRunner {

  final case class RunnerContext(
      builder: JSpanBuilder,
      hasStartTimestamp: Boolean,
      finalizationStrategy: SpanFinalizer.Strategy
  )

  def fromTraceScope[F[_]: Sync](scope: TraceScope[F, Context]): SpanRunner[F] =
    new SpanRunner[F] {
      def start(ctx: Option[RunnerContext]): Resource[F, SpanOps.Res[F]] = {
        ctx match {
          case Some(RunnerContext(builder, hasStartTs, finalization)) =>
            startManaged(
              builder = builder,
              hasStartTimestamp = hasStartTs,
              finalizationStrategy = finalization,
              scope = scope
            ).map { handle => SpanOps.Res(handle.span, handle.trace) }

          case None =>
            Resource.pure(
              SpanOps.Res(Span.fromBackend(Span.Backend.noop), FunctionK.id)
            )
        }
      }

      def startUnmanagedHandle(context: Option[RunnerContext]): F[SpanHandle[F]] =
        context match {
          case Some(RunnerContext(builder, ts, finalizationStrategy)) =>
            startSpanHandle(builder, ts, finalizationStrategy, scope)

          case None =>
            Sync[F].pure(SpanHandle.noop)
        }
    }

  def startUnmanaged[F[_]: Sync](context: Option[RunnerContext]): F[Span[F]] =
    context match {
      case Some(RunnerContext(builder, ts, _)) =>
        for {
          back <- SpanRunner.startSpan(builder, ts)
        } yield Span.fromBackend(back)

      case None =>
        Sync[F].pure(Span.fromBackend(Span.Backend.noop))
    }

  private def startSpan[F[_]: Sync](
      b: JSpanBuilder,
      hasStartTimestamp: Boolean
  ): F[SpanBackendImpl[F]] =
    for {
      builder <-
        if (hasStartTimestamp) Sync[F].pure(b)
        else Sync[F].realTime.map(t => b.setStartTimestamp(t.length, t.unit))
      jSpan <- Sync[F].delay(builder.startSpan())
    } yield SpanBackendImpl.fromJSpan(jSpan)

  private def startManaged[F[_]: Sync](
      builder: JSpanBuilder,
      hasStartTimestamp: Boolean,
      finalizationStrategy: SpanFinalizer.Strategy,
      scope: TraceScope[F, Context]
  ): Resource[F, SpanHandle[F]] = {

    def acquire: F[SpanHandle[F]] =
      startSpanHandle(builder, hasStartTimestamp, finalizationStrategy, scope)

    def release(handle: SpanHandle[F], ec: Resource.ExitCase): F[Unit] =
      handle.complete(ec)

    Resource.makeCase(acquire) { case (b, ec) => release(b, ec) }
  }

  private def startSpanHandle[F[_]: Sync](
      builder: JSpanBuilder,
      hasStartTimestamp: Boolean,
      finalizationStrategy: SpanFinalizer.Strategy,
      scope: TraceScope[F, Context]
  ): F[SpanHandle[F]] =
    Sync[F].uncancelable { _ =>
      for {
        completionStarted <- Ref.of[F, Boolean](false)
        backend <- startSpan(builder, hasStartTimestamp)
        next <- scope.contextReader(_.map(backend.jSpan.storeInContext))
      } yield {
        val span = Span.fromBackend(backend)
        val trace = scope.withContext(next)

        def finish(exitCase: Resource.ExitCase, timestamp: Option[FiniteDuration]): F[Unit] =
          Sync[F].uncancelable { _ =>
            completionStarted.getAndSet(true).flatMap {
              case true  => Sync[F].unit
              case false =>
                trace {
                  finalizationStrategy
                    .lift(exitCase)
                    .foldMapM(SpanFinalizer.run(backend, _))
                    .guarantee(timestamp.fold(backend.end)(backend.end))
                }
            }
          }

        SpanHandle(span, trace, finish)
      }
    }
}
