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
import io.opentelemetry.api.trace.{TraceFlags => JTraceFlags}
import io.opentelemetry.api.trace.{TraceState => JTraceState}
import org.typelevel.otel4s.trace.SpanContext
import org.typelevel.otel4s.trace.TraceFlags
import org.typelevel.otel4s.trace.TraceState
import scodec.bits.ByteVector

private[otel4s] object SpanContextConversions {

  def toScala(context: JSpanContext): SpanContext = {
    val entries = Vector.newBuilder[(String, String)]
    context.getTraceState.forEach((k, v) => entries.addOne(k -> v))
    val traceState = TraceState.fromVectorUnsafe(entries.result())

    SpanContext.createInternal(
      traceId = ByteVector(context.getTraceIdBytes),
      spanId = ByteVector(context.getSpanIdBytes),
      traceFlags = TraceFlags.fromByte(context.getTraceFlags.asByte),
      traceState = traceState,
      remote = context.isRemote,
      isValid = context.isValid
    )
  }

  def toJava(context: SpanContext): JSpanContext = {
    val traceId = context.traceIdHex
    val spanId = context.spanIdHex
    val flags = JTraceFlags.fromByte(context.traceFlags.toByte)
    // The Java builder prepends entries, so insert them in reverse to preserve their order.
    val traceState =
      context.traceState.asMap.toVector.reverseIterator
        .foldLeft(JTraceState.builder()) { case (builder, (key, value)) =>
          builder.put(key, value)
        }
        .build()

    if (context.isRemote)
      JSpanContext.createFromRemoteParent(traceId, spanId, flags, traceState)
    else
      JSpanContext.create(traceId, spanId, flags, traceState)
  }

}
