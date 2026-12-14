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

import io.opentelemetry.api.trace.{SpanContext => JSpanContext}
import munit.ScalaCheckSuite
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalacheck.Prop
import org.typelevel.otel4s.oteljava.trace.SpanContextConverters._
import org.typelevel.otel4s.trace.SpanContext
import org.typelevel.otel4s.trace.TraceFlags
import org.typelevel.otel4s.trace.TraceState
import scodec.bits.ByteVector

class SpanContextSuite extends ScalaCheckSuite {

  private val nonZeroLong: Gen[Long] =
    Gen.oneOf(
      Gen.choose(Long.MinValue, -1L),
      Gen.choose(1L, Long.MaxValue)
    )

  private val traceIdGen: Gen[ByteVector] =
    for {
      hi <- Gen.long
      lo <- nonZeroLong
    } yield SpanContext.TraceId.fromLongs(hi, lo)

  private val spanIdGen: Gen[ByteVector] =
    for {
      value <- nonZeroLong
    } yield SpanContext.SpanId.fromLong(value)

  private val spanContextGen: Gen[SpanContext] =
    for {
      traceId <- traceIdGen
      spanId <- spanIdGen
      traceFlags <- Gen.chooseNum(0, 255).map(byte => TraceFlags.fromByte(byte.toByte))
      remote <- Arbitrary.arbitrary[Boolean]
      entries <- Gen.listOf(Gen.zip(Gen.identifier, Gen.alphaNumStr.suchThat(_.nonEmpty)))
      traceState = entries.foldLeft(TraceState.empty) { case (state, (key, value)) =>
        state.updated(key.toLowerCase(java.util.Locale.ROOT), value)
      }
    } yield SpanContext(traceId, spanId, traceFlags, traceState, remote)

  test("SpanContext.invalid satisfies the specification") {
    val context = SpanContext.invalid
    val jContext = JSpanContext.getInvalid
    assert(context.traceId.toArray.sameElements(jContext.getTraceIdBytes))
    assertEquals(context.traceIdHex, jContext.getTraceId)
    assert(context.spanId.toArray.sameElements(jContext.getSpanIdBytes))
    assertEquals(context.spanIdHex, jContext.getSpanId)
    assertEquals(context.isSampled, jContext.isSampled)
    assertEquals(context.isValid, jContext.isValid)
    assertEquals(context.isRemote, jContext.isRemote)
  }

  test("SpanContext to JSpanContext") {
    Prop.forAll(spanContextGen) { ctx =>
      val jCtx = ctx.toJava

      assert(ctx.traceId.toArray.sameElements(jCtx.getTraceIdBytes))
      assert(ctx.spanId.toArray.sameElements(jCtx.getSpanIdBytes))
      assertEquals(ctx.traceIdHex, jCtx.getTraceId)
      assertEquals(ctx.spanIdHex, jCtx.getSpanId)
      assertEquals(ctx.isSampled, jCtx.isSampled)
      assertEquals(ctx.isValid, jCtx.isValid)
      assertEquals(ctx.isRemote, jCtx.isRemote)
      assertEquals(ctx.traceFlags.toByte, jCtx.getTraceFlags.asByte())
      assertEquals(ctx.traceFlags.toHex, jCtx.getTraceFlags.asHex())
    }
  }

  test("back and forth conversion") {
    Prop.forAll(spanContextGen) { ctx =>
      val jCtx = ctx.toJava
      assertEquals(jCtx.toScala, ctx)
      assertEquals(jCtx.toScala.traceState.asMap.toVector, ctx.traceState.asMap.toVector)
    }
  }

  test("Java to Scala to Java preserves all fields and trace state ordering") {
    Prop.forAll(spanContextGen) { ctx =>
      val state = io.opentelemetry.api.trace.TraceState
        .builder()
        .put("first", "1")
        .put("second", "2")
        .put("third", "3")
        .build()
      val flags = io.opentelemetry.api.trace.TraceFlags.fromByte(ctx.traceFlags.toByte)
      val original =
        if (ctx.isRemote)
          JSpanContext.createFromRemoteParent(ctx.traceIdHex, ctx.spanIdHex, flags, state)
        else
          JSpanContext.create(ctx.traceIdHex, ctx.spanIdHex, flags, state)
      val converted = original.toScala.toJava

      assertEquals(converted, original)
      assertEquals(
        converted.getTraceState.asMap().keySet().toArray.toVector,
        original.getTraceState.asMap().keySet().toArray.toVector
      )
    }
  }

  test("invalid contexts round trip in both directions") {
    assertEquals(SpanContext.invalid.toJava.toScala, SpanContext.invalid)
    assertEquals(JSpanContext.getInvalid.toScala.toJava, JSpanContext.getInvalid)
    assert(!SpanContext.invalid.toJava.isValid)
    assert(!JSpanContext.getInvalid.toScala.isValid)
  }

}
