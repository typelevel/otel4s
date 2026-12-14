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
import org.typelevel.otel4s.trace.SpanContext

/** This object provides `toJava` and `toScala` extension methods that convert between Scala and Java `SpanContext`s.
  *
  * {{{
  *   import io.opentelemetry.api.trace.{SpanContext => JSpanContext}
  *   import org.typelevel.otel4s.trace.SpanContext
  *   import org.typelevel.otel4s.oteljava.trace.SpanContextConverters._
  *
  *   val context: SpanContext = JSpanContext.getInvalid.toScala
  *   val javaContext: JSpanContext = context.toJava
  * }}}
  *
  * The conversions preserve trace and span IDs, trace flags, trace state ordering, and remote status. The conversions
  * do not return wrappers.
  */
object SpanContextConverters {

  implicit final class SpanContextHasToJava(private val context: SpanContext) extends AnyVal {

    /** Converts a Scala `SpanContext` to a Java `SpanContext`. */
    def toJava: JSpanContext = SpanContextConversions.toJava(context)
  }

  implicit final class SpanContextHasToScala(private val context: JSpanContext) extends AnyVal {

    /** Converts a Java `SpanContext` to a Scala `SpanContext`. */
    def toScala: SpanContext = SpanContextConversions.toScala(context)
  }
}
