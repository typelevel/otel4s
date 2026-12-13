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

import cats.effect.Resource
import cats.effect.SyncIO
import munit.FunSuite

import scala.concurrent.duration._

class SpanHandleSuite extends FunSuite {

  test("startUnmanagedHandle: no-op handles require no concurrency capabilities") {
    val handle = Tracer.noop[SyncIO].span("noop").startUnmanagedHandle.unsafeRunSync()

    assertEquals(handle.trace(SyncIO.pure(42)).unsafeRunSync(), 42)
    assertEquals(handle.span.isRecording.unsafeRunSync(), false)
    handle.complete(Resource.ExitCase.Canceled, 200.millis).unsafeRunSync()
    handle.complete(Resource.ExitCase.Succeeded).unsafeRunSync()
    assertEquals(handle.span.context, SpanContext.invalid)
  }

  test("startUnmanagedHandle: a propagating no-op builder preserves its span context") {
    val context = SpanContext(
      traceId = SpanContext.TraceId.fromLongs(1L, 2L),
      spanId = SpanContext.SpanId.fromLong(3L),
      traceFlags = TraceFlags.Default,
      traceState = TraceState.empty,
      remote = true
    )
    val backend = Span.Backend.propagating[SyncIO](Span.Meta.disabled, context)
    val handle = SpanBuilder.noop(backend).build.startUnmanagedHandle.unsafeRunSync()

    assertEquals(handle.span.context, context)
    assertEquals(handle.span.isRecording.unsafeRunSync(), false)
    assertEquals(handle.trace(SyncIO.pure(42)).unsafeRunSync(), 42)
    handle.complete(Resource.ExitCase.Succeeded).unsafeRunSync()
    assertEquals(handle.span.context, context)
  }

}
