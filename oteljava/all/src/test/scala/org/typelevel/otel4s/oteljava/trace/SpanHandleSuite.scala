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

package org.typelevel.otel4s.oteljava.trace

import cats.data.OptionT
import cats.effect.IO
import cats.effect.Resource
import cats.syntax.semigroup._
import io.opentelemetry.api.common.{AttributeKey => JAttributeKey}
import io.opentelemetry.api.trace.{StatusCode => JStatusCode}
import munit.CatsEffectSuite
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.oteljava.context.Context
import org.typelevel.otel4s.oteljava.testkit.trace.TracesTestkit
import org.typelevel.otel4s.trace.SpanFinalizer
import org.typelevel.otel4s.trace.StatusCode

import scala.concurrent.duration._

class SpanHandleSuite extends CatsEffectSuite {

  test("startUnmanagedHandle: the scope retains the recording span and restores the caller's context") {
    TracesTestkit.inMemory[IO]().use { kit =>
      for {
        tracer <- kit.tracerProvider.get("test")
        key <- Context.Key.unique[IO, String]("custom")
        captured = Context.root.updated(key, "captured")
        handle <- kit.localContext.scope(tracer.span("manual").startUnmanagedHandle)(captured)
        _ <- tracer.currentSpanContext.assertEquals(None)
        _ <- handle.trace {
          for {
            _ <- tracer.withCurrentSpanOrNoop(_.isRecording).assertEquals(true)
            _ <- tracer.withCurrentSpanOrNoop(_.addAttribute(Attribute("current", "recorded")))
            _ <- kit.contextManager.current.map(_.get(key)).assertEquals(Some("captured"))
            _ <- tracer.span("child").use_
          } yield ()
        }
        _ <- handle.trace(IO.raiseError[Unit](new RuntimeException("work failed"))).attempt
        _ <- handle.trace(IO.canceled).start.flatMap(_.join)
        _ <- tracer.currentSpanContext.assertEquals(None)
        _ <- kit.contextManager.current.map(_.get(key)).assertEquals(None)
        _ <- kit.finishedSpans.map(_.map(_.getName)).assertEquals(List("child"))
        _ <- handle.complete(Resource.ExitCase.Succeeded)
        spans <- kit.finishedSpans
      } yield {
        assertEquals(spans.map(_.getName), List("child", "manual"))
        assertEquals(spans.head.getParentSpanId, handle.span.context.spanIdHex)
        assertEquals(spans.last.getAttributes.get(JAttributeKey.stringKey("current")), "recorded")
      }
    }
  }

  test("complete: applies the builder strategy before ending at the first explicit timestamp") {
    val error = new RuntimeException("work failed")
    TracesTestkit.inMemory[IO]().use { kit =>
      for {
        tracer <- kit.tracerProvider.get("test")
        handle <- tracer
          .spanBuilder("manual")
          .withStartTimestamp(100.millis)
          .withFinalizationStrategy { case Resource.ExitCase.Errored(cause) =>
            SpanFinalizer.recordException(cause) |+|
              SpanFinalizer.addAttribute(Attribute("finished", true)) |+|
              SpanFinalizer.setStatus(StatusCode.Error)
          }
          .build
          .startUnmanagedHandle
        _ <- handle.complete(Resource.ExitCase.Errored(error), 200.millis)
        _ <- handle.complete(Resource.ExitCase.Succeeded, 300.millis)
        spans <- kit.finishedSpans
      } yield {
        assertEquals(spans.size, 1)
        val span = spans.head
        assertEquals(span.getStartEpochNanos, 100.millis.toNanos)
        assertEquals(span.getEndEpochNanos, 200.millis.toNanos)
        assertEquals(span.getStatus.getStatusCode, JStatusCode.ERROR)
        assertEquals(span.getAttributes.get(JAttributeKey.booleanKey("finished")), java.lang.Boolean.TRUE)
        assertEquals(span.getEvents.size, 1)
        assertEquals(span.getEvents.get(0).getName, "exception")
      }
    }
  }

  test("startUnmanagedHandle: lifted operations retain the recording span and apply the strategy") {
    TracesTestkit.inMemory[IO]().use { kit =>
      for {
        tracer <- kit.tracerProvider.get("test")
        lifted = tracer.liftTo[OptionT[IO, *]]
        result <- (for {
          handle <- lifted.span("lifted").startUnmanagedHandle
          _ <- handle.trace(lifted.withCurrentSpanOrNoop(_.addAttribute(Attribute("current", "lifted"))))
          _ <- handle.complete(Resource.ExitCase.Canceled)
        } yield ()).value
        _ <- tracer.currentSpanContext.assertEquals(None)
        spans <- kit.finishedSpans
      } yield {
        assertEquals(result, Some(()))
        assertEquals(spans.size, 1)
        assertEquals(spans.head.getAttributes.get(JAttributeKey.stringKey("current")), "lifted")
        assertEquals(spans.head.getStatus.getStatusCode, JStatusCode.ERROR)
        assertEquals(spans.head.getStatus.getDescription, "canceled")
      }
    }
  }

  test("liftTo: the lifted and original handles share completion ownership") {
    TracesTestkit.inMemory[IO]().use { kit =>
      for {
        tracer <- kit.tracerProvider.get("test")
        handle <- tracer.spanBuilder("lifted-handle").withStartTimestamp(100.millis).build.startUnmanagedHandle
        lifted = handle.liftTo[OptionT[IO, *]]
        _ <- lifted
          .trace(tracer.liftTo[OptionT[IO, *]].withCurrentSpanOrNoop(_.addAttribute(Attribute("current", "lifted"))))
          .value
        _ <- lifted.complete(Resource.ExitCase.Canceled, 200.millis).value.assertEquals(Some(()))
        _ <- handle.complete(Resource.ExitCase.Succeeded, 300.millis)
        spans <- kit.finishedSpans
      } yield {
        assertEquals(spans.size, 1)
        assertEquals(spans.head.getEndEpochNanos, 200.millis.toNanos)
        assertEquals(spans.head.getStatus.getStatusCode, JStatusCode.ERROR)
        assertEquals(spans.head.getAttributes.get(JAttributeKey.stringKey("current")), "lifted")
      }
    }
  }

}
