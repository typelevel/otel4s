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
package trace

import cats.Applicative
import cats.ApplicativeThrow
import cats.effect.kernel.MonadCancelThrow
import cats.mtl.LiftKind
import cats.syntax.flatMap._
import cats.syntax.functor._
import cats.~>
import org.typelevel.otel4s.context.propagation.TextMapGetter
import org.typelevel.otel4s.context.propagation.TextMapUpdater
import org.typelevel.otel4s.trace.meta.InstrumentMeta

@annotation.implicitNotFound("""
Could not find the `Tracer` for ${F}. `Tracer` can be one of the following:

1) No-operation (a.k.a. without tracing)

import Tracer.Implicits.noop

2) Manually from TracerProvider

val tracerProvider: TracerProvider[IO] = ???
tracerProvider
  .get("com.service.runtime")
  .flatMap { implicit tracer: Tracer[IO] => ??? }
""")
sealed trait Tracer[F[_]] extends TracerMacro[F] {

  /** The instrument's metadata. Indicates whether instrumentation is enabled or not.
    */
  def meta: InstrumentMeta[F]

  /** Returns the context of the current span when a span that is not no-op exists in the local scope.
    */
  def currentSpanContext: F[Option[SpanContext]]

  /** @return
    *   the current span if one exists in the local scope, or a no-op span otherwise
    */
  def currentSpanOrNoop: F[Span[F]]

  /** @return
    *   the current span if one exists in the local scope (even if it's a no-op span), or raises an error in `F`
    *   otherwise
    *
    * @throws java.lang.IllegalStateException
    *   when called while not inside a span, indicating programmer error
    */
  def currentSpanOrThrow: F[Span[F]]

  /** Applies `f` to the current span if one exists in the local scope, or a no-op span otherwise.
    *
    * This is a convenience for `currentSpanOrNoop.flatMap(f)`.
    *
    * @see
    *   [[currentSpanOrNoop]]
    */
  def withCurrentSpanOrNoop[A](f: Span[F] => F[A]): F[A]

  /** Creates a new [[SpanBuilder]]. The builder can be used to make a fully customized [[Span]].
    *
    * @param name
    *   the name of the span
    */
  def spanBuilder(name: String): SpanBuilder[F]

  /** Creates a new tracing scope with a custom parent. A newly created non-root span will be a child of the given
    * `parent`.
    *
    * A [[SpanContext]] contains trace identifiers and metadata, not the recording span. On the Java backend, this scope
    * uses a non-recording wrapper: child spans and trace headers use the given context, but updates through the current
    * span do not reach the original span.
    *
    * To update a span returned by [[SpanOps.startUnmanaged]], use that span directly. To make a recording span current,
    * use [[SpanOps.resource]] and [[SpanOps.Res.trace]].
    *
    * @example
    *   {{{
    * val tracer: Tracer[F] = ???
    * val span: Span[F] = ???
    * val customChild: F[A] =
    *   tracer.childScope(span.context) {
    *     tracer.span("custom-parent").use { span => ??? }
    *   }
    *   }}}
    *
    * @param parent
    *   the span context to use as a parent
    */
  def childScope[A](parent: SpanContext)(fa: F[A]): F[A]

  /** Creates a new tracing scope if the given `parent` is defined. A newly created non-root span will be a child of the
    * given `parent`.
    *
    * @see
    *   [[childScope]]
    *
    * @param parent
    *   the span context to use as a parent
    */
  final def childOrContinue[A](parent: Option[SpanContext])(fa: F[A]): F[A] =
    parent match {
      case Some(ctx) =>
        childScope(ctx)(fa)
      case None =>
        fa
    }

  /** Creates a new tracing scope if a parent can be extracted from the given `carrier`. A newly created non-root span
    * will be a child of the extracted parent.
    *
    * If the context cannot be extracted from the `carrier`, the given effect `fa` will be executed within the
    * '''root''' span.
    *
    * To make the propagation and extraction work, you need to configure the OpenTelemetry SDK. For example, you can use
    * `OTEL_PROPAGATORS` environment variable. See the official
    * [[https://opentelemetry.io/docs/reference/specification/sdk-environment-variables/#general-sdk-configuration SDK configuration guide]].
    *
    * ==Examples==
    *
    * ===Propagation via [[https://www.w3.org/TR/trace-context W3C headers]]:===
    * {{{
    * val w3cHeaders: Map[String, String] =
    *   Map("traceparent" -> "00-80f198ee56343ba864fe8b2a57d3eff7-e457b5a2e4d86bd1-01")
    *
    * Tracer[F].joinOrRoot(w3cHeaders) {
    *   Tracer[F].span("child").use { span => ??? } // a child of the external span
    * }
    * }}}
    *
    * ===Start a root span as a fallback:===
    * {{{
    * Tracer[F].span("process").surround {
    *   Tracer[F].joinOrRoot(Map.empty) { // cannot extract the context from the empty map
    *     Tracer[F].span("child").use { span => ??? } // a child of the new root span
    *   }
    * }
    * }}}
    *
    * @param carrier
    *   the carrier to extract the context from
    *
    * @tparam C
    *   the type of the carrier
    */
  def joinOrRoot[A, C: TextMapGetter](carrier: C)(fa: F[A]): F[A]

  /** Extracts a valid span context from the given `carrier` using the configured propagators.
    *
    * Returns `None` when no valid span context can be extracted, without falling back to the current span. The caller's
    * context is unchanged and no span is created. Unsampled contexts are returned too.
    *
    * Use this method to add links to message contexts or choose an explicit parent without running work in the
    * extracted context. To run work with the complete extracted context, including baggage and custom values, use
    * [[joinOrRoot]] instead.
    *
    * A [[Tracer.noop]] returns `None` without reading the carrier.
    *
    * @param carrier
    *   the carrier to extract the span context from
    * @tparam C
    *   the type of the carrier
    */
  def extractSpanContext[C: TextMapGetter](carrier: C): F[Option[SpanContext]]

  /** Creates a new root tracing scope. The parent span will not be available inside. Thus, a span created inside of the
    * scope will be a root one.
    *
    * Can be useful, when an effect needs to be executed in the background and the parent tracing info is not needed.
    *
    * @example
    *   the parent is not propagated:
    *   {{{
    * val tracer: Tracer[F] = ???
    * tracer.span("root-span").use { _ =>
    *   for {
    *     _ <- tracer.span("child-1").use(_ => ???) // a child of 'root-span'
    *     _ <- tracer.rootScope {
    *       tracer.span("child-2").use(_ => ???) // a root span that is not associated with 'root-span'
    *     }
    *   } yield ()
    * }
    *   }}}
    */
  def rootScope[A](fa: F[A]): F[A]

  /** Creates a no-op tracing scope. The tracing operations inside of the scope are no-op.
    *
    * @example
    *   the parent is not propagated:
    *   {{{
    * val tracer: Tracer[F] = ???
    * tracer.span("root-span").use { _ =>
    *   for {
    *     _ <- tracer.span("child-1").use(_ => ???) // a child of 'root-span'
    *     _ <- tracer.noopScope {
    *       tracer.span("child-2").use(_ => ???) // 'child-2' is not created at all
    *     }
    *   } yield ()
    * }
    *   }}}
    */
  def noopScope[A](fa: F[A]): F[A]

  /** Propagates this tracer's context into an immutable carrier.
    *
    * @param carrier
    *   the immutable carrier to append the context to
    * @tparam C
    *   the type of the carrier
    * @return
    *   a copy of the immutable carrier with this tracer's context appended to it
    * @see
    *   [[org.typelevel.otel4s.context.propagation.TextMapPropagator.inject TextMapPropagator#inject]]
    */
  def propagate[C: TextMapUpdater](carrier: C): F[C]

  /** Modify the context `F` using an implicit [[cats.mtl.LiftKind]] from `F` to `G`.
    */
  def liftTo[G[_]](implicit
      F: MonadCancelThrow[F],
      G: MonadCancelThrow[G],
      lift: LiftKind[F, G]
  ): Tracer[G] =
    new Tracer.Lifted(this)

}

object Tracer {
  private[otel4s] trait Unsealed[F[_]] extends Tracer[F]

  private[otel4s] def raiseNoCurrentSpan[F[_]](implicit
      F: ApplicativeThrow[F]
  ): F[Span[F]] =
    F.raiseError(new IllegalStateException("not inside a span"))

  def apply[F[_]](implicit ev: Tracer[F]): Tracer[F] = ev

  /** Creates a no-op implementation of the [[Tracer]].
    *
    * All tracing operations are no-op.
    *
    * @tparam F
    *   the higher-kinded type of a polymorphic effect
    */
  def noop[F[_]: Applicative]: Tracer[F] =
    new Tracer[F] {
      private val noopBackend = Span.Backend.noop
      private val noopSpan = Span.fromBackend(noopBackend)
      private val builder = SpanBuilder.noop(noopBackend)
      val meta: InstrumentMeta[F] = InstrumentMeta.disabled
      val currentSpanContext: F[Option[SpanContext]] = Applicative[F].pure(None)
      val currentSpanOrNoop: F[Span[F]] = Applicative[F].pure(noopSpan)
      def currentSpanOrThrow: F[Span[F]] = currentSpanOrNoop
      def withCurrentSpanOrNoop[A](f: Span[F] => F[A]): F[A] = f(noopSpan)
      def rootScope[A](fa: F[A]): F[A] = fa
      def noopScope[A](fa: F[A]): F[A] = fa
      def childScope[A](parent: SpanContext)(fa: F[A]): F[A] = fa
      def spanBuilder(name: String): SpanBuilder[F] = builder
      def joinOrRoot[A, C: TextMapGetter](carrier: C)(fa: F[A]): F[A] = fa
      def extractSpanContext[C: TextMapGetter](carrier: C): F[Option[SpanContext]] =
        Applicative[F].pure(None)
      def propagate[C: TextMapUpdater](carrier: C): F[C] =
        Applicative[F].pure(carrier)
    }

  /** Implementation for [[Tracer.liftTo]]. */
  private class Lifted[F[_], G[_]](
      tracer: Tracer[F]
  )(implicit F: MonadCancelThrow[F], G: MonadCancelThrow[G], lift: LiftKind[F, G])
      extends Tracer[G] {
    val meta: InstrumentMeta[G] = tracer.meta.liftTo[G]
    def currentSpanContext: G[Option[SpanContext]] =
      lift(tracer.currentSpanContext)
    def extractSpanContext[C: TextMapGetter](carrier: C): G[Option[SpanContext]] =
      lift(tracer.extractSpanContext(carrier))
    def currentSpanOrNoop: G[Span[G]] =
      lift(tracer.currentSpanOrNoop.map(_.liftTo[G]))
    def currentSpanOrThrow: G[Span[G]] =
      lift(tracer.currentSpanOrThrow.map(_.liftTo[G]))
    def withCurrentSpanOrNoop[A](f: Span[G] => G[A]): G[A] =
      currentSpanOrNoop.flatMap(f)
    def spanBuilder(name: String): SpanBuilder[G] =
      tracer.spanBuilder(name).liftTo[G]
    def childScope[A](parent: SpanContext)(ga: G[A]): G[A] =
      lift.limitedMapK(ga)(new (F ~> F) {
        def apply[B](fb: F[B]): F[B] = tracer.childScope(parent)(fb)
      })
    def joinOrRoot[A, C: TextMapGetter](carrier: C)(ga: G[A]): G[A] =
      lift.limitedMapK(ga)(new (F ~> F) {
        def apply[B](fb: F[B]): F[B] = tracer.joinOrRoot(carrier)(fb)
      })
    def rootScope[A](ga: G[A]): G[A] =
      lift.limitedMapK(ga)(new (F ~> F) {
        def apply[B](fb: F[B]): F[B] = tracer.rootScope(fb)
      })
    def noopScope[A](ga: G[A]): G[A] =
      lift.limitedMapK(ga)(new (F ~> F) {
        def apply[B](fb: F[B]): F[B] = tracer.noopScope(fb)
      })
    def propagate[C: TextMapUpdater](carrier: C): G[C] =
      lift(tracer.propagate(carrier))
  }

  object Implicits {
    implicit def noop[F[_]: Applicative]: Tracer[F] = Tracer.noop
  }
}
