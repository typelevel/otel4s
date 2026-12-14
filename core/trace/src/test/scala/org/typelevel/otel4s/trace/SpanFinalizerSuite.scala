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

import cats.effect.IO
import cats.effect.Ref
import cats.effect.Resource
import cats.syntax.semigroup._
import munit.CatsEffectSuite
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.Attributes

import scala.collection.immutable
import scala.concurrent.duration._

class SpanFinalizerSuite extends CatsEffectSuite {
  import SpanFinalizerSuite._

  test("applyTo: no-op when span is disabled") {
    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.disabled)
      finalizer = SpanFinalizer.addAttribute(Attribute("key", "value"))
      _ <- finalizer.applyTo(Span.fromBackend(backend))
      result <- ops.get
    } yield assertEquals(result, Vector.empty)
  }

  test("applyTo: applies finalizers in order") {
    val attr1 = Attribute("first", "value")
    val attr2 = Attribute("second", "value")
    val linkAttrs = List(Attribute("link", "value"))
    val spanContext = SpanContext.invalid

    val finalizer =
      SpanFinalizer.addAttribute(attr1) |+|
        SpanFinalizer.addEvent("event", attr2) |+|
        SpanFinalizer.addLink(spanContext, linkAttrs) |+|
        SpanFinalizer.updateName("updated") |+|
        SpanFinalizer.setStatus(StatusCode.Error, "boom")

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled)
      _ <- finalizer.applyTo(Span.fromBackend(backend))
      result <- ops.get
    } yield assertEquals(
      result,
      Vector(
        BackendOp.AddAttributes(Attributes(attr1)),
        BackendOp.AddEvent("event", None, Attributes(attr2)),
        BackendOp.AddLink(spanContext, Attributes.fromSpecific(linkAttrs)),
        BackendOp.UpdateName("updated"),
        BackendOp.SetStatus(StatusCode.Error, Some("boom"))
      )
    )
  }

  test("applyTo: uses explicit event timestamp") {
    val timestamp = 123.millis
    val attributes = List(Attribute("key", "value"))

    val finalizer = SpanFinalizer.addEvent("event", timestamp, attributes)

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled)
      _ <- finalizer.applyTo(Span.fromBackend(backend))
      result <- ops.get
    } yield assertEquals(
      result,
      Vector(BackendOp.AddEvent("event", Some(timestamp), Attributes.fromSpecific(attributes)))
    )
  }

  test("applyTo: caller owns span end timestamp") {
    val timestamp = 123.millis
    val attribute = Attribute("key", "value")

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      span = Span.fromBackend(new OpsBackend(ops, Span.Meta.enabled))
      _ <- SpanFinalizer.addAttribute(attribute).applyTo(span)
      beforeEnd <- ops.get
      _ <- span.end(timestamp)
      afterEnd <- ops.get
    } yield {
      assertEquals(beforeEnd, Vector(BackendOp.AddAttributes(Attributes(attribute))))
      assertEquals(afterEnd, beforeEnd :+ BackendOp.End(Some(timestamp)))
    }
  }

  test("applyTo: propagates failure and skips subsequent updates") {
    val error = new RuntimeException("backend failure")
    val attribute = Attribute("key", "value")
    val finalizer =
      SpanFinalizer.addAttribute(attribute) |+|
        SpanFinalizer.updateName("updated") |+|
        SpanFinalizer.addEvent("unreachable")

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled) {
        override def updateName(name: String): IO[Unit] = IO.raiseError(error)
      }
      result <- finalizer.applyTo(Span.fromBackend(backend)).attempt
      recorded <- ops.get
    } yield {
      assertEquals(result, Left(error))
      assertEquals(recorded, Vector(BackendOp.AddAttributes(Attributes(attribute))))
    }
  }

  test("strategy.reportAbnormal: errored") {
    val error = new RuntimeException("boom")
    val strategy = SpanFinalizer.Strategy.reportAbnormal

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled)
      _ <- SpanFinalizer.run(backend, strategy(Resource.ExitCase.Errored(error)))
      result <- ops.get
    } yield assertEquals(
      result,
      Vector(
        BackendOp.RecordException(error, Attributes.empty),
        BackendOp.SetStatus(StatusCode.Error, None)
      )
    )
  }

  test("strategy.reportAbnormal: canceled") {
    val strategy = SpanFinalizer.Strategy.reportAbnormal

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled)
      _ <- SpanFinalizer.run(backend, strategy(Resource.ExitCase.Canceled))
      result <- ops.get
    } yield assertEquals(
      result,
      Vector(BackendOp.SetStatus(StatusCode.Error, Some("canceled")))
    )
  }

  test("strategy.reportAbnormal: succeeded is ignored") {
    assert(!SpanFinalizer.Strategy.reportAbnormal.isDefinedAt(Resource.ExitCase.Succeeded))
  }

  test("strategy.onError: selects errors and passes the original exception") {
    val error = new RuntimeException("boom")
    val finalizer = SpanFinalizer.recordException(error)
    var received = List.empty[Throwable]
    val strategy = SpanFinalizer.Strategy.onError { cause =>
      received = received :+ cause
      finalizer
    }

    assert(strategy.isDefinedAt(Resource.ExitCase.Errored(error)))
    assertEquals(strategy.lift(Resource.ExitCase.Succeeded), None)
    assertEquals(strategy.lift(Resource.ExitCase.Canceled), None)
    assertEquals(received, Nil)
    assertEquals(strategy.lift(Resource.ExitCase.Errored(error)), Some(finalizer))
    assertEquals(received, List(error))
  }

  test("strategy.onCancel: evaluates the finalizer only for cancellation, on each application") {
    val finalizer = SpanFinalizer.setStatus(StatusCode.Error, "canceled")
    var evaluations = 0
    val strategy = SpanFinalizer.Strategy.onCancel {
      evaluations += 1
      finalizer
    }

    assert(strategy.isDefinedAt(Resource.ExitCase.Canceled))
    assertEquals(strategy.lift(Resource.ExitCase.Succeeded), None)
    assertEquals(strategy.lift(Resource.ExitCase.Errored(new RuntimeException("boom"))), None)
    assertEquals(evaluations, 0)
    assertEquals(strategy.lift(Resource.ExitCase.Canceled), Some(finalizer))
    assertEquals(strategy(Resource.ExitCase.Canceled), finalizer)
    assertEquals(evaluations, 2)
  }

  test("strategy.onSuccess: evaluates the finalizer only for success, on each application") {
    val finalizer = SpanFinalizer.addEvent("completed")
    var evaluations = 0
    val strategy = SpanFinalizer.Strategy.onSuccess {
      evaluations += 1
      finalizer
    }

    assert(strategy.isDefinedAt(Resource.ExitCase.Succeeded))
    assertEquals(strategy.lift(Resource.ExitCase.Canceled), None)
    assertEquals(strategy.lift(Resource.ExitCase.Errored(new RuntimeException("boom"))), None)
    assertEquals(evaluations, 0)
    assertEquals(strategy.lift(Resource.ExitCase.Succeeded), Some(finalizer))
    assertEquals(strategy(Resource.ExitCase.Succeeded), finalizer)
    assertEquals(evaluations, 2)
  }

  test("strategy.combine: applies all matching finalizers in order") {
    val error = new RuntimeException("boom")
    val strategy = SpanFinalizer.Strategy.combine(
      SpanFinalizer.Strategy.onError(cause => SpanFinalizer.recordException(cause)),
      SpanFinalizer.Strategy.onSuccess(SpanFinalizer.addEvent("unreachable")),
      SpanFinalizer.Strategy.empty,
      SpanFinalizer.Strategy.onError(_ =>
        SpanFinalizer.addEvent("failed") |+| SpanFinalizer.setStatus(StatusCode.Error)
      )
    )

    for {
      ops <- IO.ref(Vector.empty[BackendOp])
      backend = new OpsBackend(ops, Span.Meta.enabled)
      _ <- SpanFinalizer.run(backend, strategy(Resource.ExitCase.Errored(error)))
      result <- ops.get
    } yield assertEquals(
      result,
      Vector(
        BackendOp.RecordException(error, Attributes.empty),
        BackendOp.AddEvent("failed", None, Attributes.empty),
        BackendOp.SetStatus(StatusCode.Error, None)
      )
    )
  }

  test("strategy.combine: each strategy is selected once, including through lift and orElse") {
    val finalizer = SpanFinalizer.addEvent("completed")
    var guards = Vector.empty[Int]
    var selected = Vector.empty[Int]
    def strategy(index: Int): SpanFinalizer.Strategy = {
      case Resource.ExitCase.Succeeded if {
            guards = guards :+ index
            index != 2
          } =>
        selected = selected :+ index
        finalizer
    }

    val combined = SpanFinalizer.Strategy.combine(strategy(1), strategy(2), strategy(3))
    val fallback = SpanFinalizer.Strategy.onSuccess {
      fail("fallback must not be evaluated when a strategy matches")
    }

    combined(Resource.ExitCase.Succeeded)
    assertEquals(guards, Vector(1, 2, 3))
    assertEquals(selected, Vector(1, 3))
    guards = Vector.empty
    selected = Vector.empty
    combined.lift(Resource.ExitCase.Succeeded)
    assertEquals(guards, Vector(1, 2, 3))
    assertEquals(selected, Vector(1, 3))
    guards = Vector.empty
    selected = Vector.empty
    combined.orElse(fallback)(Resource.ExitCase.Succeeded)
    assertEquals(guards, Vector(1, 2, 3))
    assertEquals(selected, Vector(1, 3))
  }

  test("strategy.combine: isDefinedAt checks the union without producing finalizers") {
    val strategy = SpanFinalizer.Strategy.combine(
      SpanFinalizer.Strategy.onSuccess(fail("must not produce a finalizer")),
      SpanFinalizer.Strategy.onCancel(fail("must not produce a finalizer"))
    )

    assert(strategy.isDefinedAt(Resource.ExitCase.Succeeded))
    assert(strategy.isDefinedAt(Resource.ExitCase.Canceled))
    assert(!strategy.isDefinedAt(Resource.ExitCase.Errored(new RuntimeException("boom"))))
  }

  test("strategy.combine: unmatched outcomes and no strategies preserve partial-function behavior") {
    val finalizer = SpanFinalizer.addEvent("fallback")
    val strategies = List(
      SpanFinalizer.Strategy.combine(),
      SpanFinalizer.Strategy.combine(SpanFinalizer.Strategy.empty),
      SpanFinalizer.Strategy.combine(SpanFinalizer.Strategy.onError(SpanFinalizer.recordException))
    )

    strategies.foreach { strategy =>
      assert(!strategy.isDefinedAt(Resource.ExitCase.Succeeded))
      assertEquals(strategy.lift(Resource.ExitCase.Succeeded), None)
      intercept[MatchError](strategy(Resource.ExitCase.Succeeded))
      assertEquals(
        strategy.orElse(SpanFinalizer.Strategy.onSuccess(finalizer))(Resource.ExitCase.Succeeded),
        finalizer
      )
    }
  }

}

object SpanFinalizerSuite {

  private sealed trait BackendOp
  private object BackendOp {
    final case class UpdateName(name: String) extends BackendOp
    final case class AddAttributes(attributes: Attributes) extends BackendOp
    final case class AddEvent(
        name: String,
        timestamp: Option[FiniteDuration],
        attributes: Attributes
    ) extends BackendOp
    final case class AddLink(spanContext: SpanContext, attributes: Attributes) extends BackendOp
    final case class RecordException(exception: Throwable, attributes: Attributes) extends BackendOp
    final case class SetStatus(status: StatusCode, description: Option[String]) extends BackendOp
    final case class End(timestamp: Option[FiniteDuration]) extends BackendOp
  }

  private class OpsBackend(state: Ref[IO, Vector[BackendOp]], m: Span.Meta[IO]) extends Span.Backend.Unsealed[IO] {
    import BackendOp._

    val meta: Span.Meta[IO] = m

    def context: SpanContext = SpanContext.invalid
    def isRecording: IO[Boolean] = IO.pure(true)

    def updateName(name: String): IO[Unit] =
      state.update(_ :+ UpdateName(name))

    def addAttributes(attributes: immutable.Iterable[Attribute[_]]): IO[Unit] =
      state.update(_ :+ AddAttributes(Attributes.fromSpecific(attributes)))

    def addEvent(name: String, attributes: immutable.Iterable[Attribute[_]]): IO[Unit] =
      state.update(_ :+ AddEvent(name, None, Attributes.fromSpecific(attributes)))

    def addEvent(name: String, timestamp: FiniteDuration, attributes: immutable.Iterable[Attribute[_]]): IO[Unit] =
      state.update(_ :+ AddEvent(name, Some(timestamp), Attributes.fromSpecific(attributes)))

    def addLink(spanContext: SpanContext, attributes: immutable.Iterable[Attribute[_]]): IO[Unit] =
      state.update(_ :+ AddLink(spanContext, Attributes.fromSpecific(attributes)))

    def recordException(exception: Throwable, attributes: immutable.Iterable[Attribute[_]]): IO[Unit] =
      state.update(_ :+ RecordException(exception, Attributes.fromSpecific(attributes)))

    def setStatus(status: StatusCode): IO[Unit] =
      state.update(_ :+ SetStatus(status, None))

    def setStatus(status: StatusCode, description: String): IO[Unit] =
      state.update(_ :+ SetStatus(status, Some(description)))

    def end: IO[Unit] =
      state.update(_ :+ End(None))

    def end(timestamp: FiniteDuration): IO[Unit] =
      state.update(_ :+ End(Some(timestamp)))
  }

}
