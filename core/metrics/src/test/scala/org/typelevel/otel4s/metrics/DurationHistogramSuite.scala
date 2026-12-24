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

import cats.data.Kleisli
import cats.effect.IO
import munit.CatsEffectSuite

import java.util.concurrent.TimeUnit
import scala.concurrent.duration._

class DurationHistogramSuite extends CatsEffectSuite {

  test("disabled instruments do not evaluate durations or attributes") {
    type G[A] = Kleisli[IO, Unit, A]

    def duration: FiniteDuration = fail("evaluated duration")
    def attribute: Attribute[String] = fail("evaluated attribute")
    def attributes: Attributes = fail("evaluated attributes")

    for {
      histogram <- Meter.noop[IO].durationHistogram("duration", TimeUnit.MILLISECONDS).create
      _ <- histogram.record(duration, attribute)
      _ <- histogram.record(duration, attributes)
      _ <- histogram.recordDuration(attribute).use_
      _ <- histogram.recordDuration(attributes).use_
      _ <- histogram.recordDuration(_ => attributes).use_
      _ <- histogram.liftTo[G].recordDuration(attribute).use_.run(())
    } yield assertEquals(histogram.timeUnit, TimeUnit.MILLISECONDS)
  }

  test("lift meter and builder without changing the configured unit") {
    type G[A] = Kleisli[IO, Unit, A]

    val meter = Meter.noop[IO]
    val builder = meter
      .durationHistogram("duration", TimeUnit.MICROSECONDS)
      .withExplicitBucketBoundaries(BucketBoundaries(1.0, 10.0))

    for {
      fromMeter <- meter.liftTo[G].durationHistogram("duration", TimeUnit.MICROSECONDS).create.run(())
      fromBuilder <- builder.liftTo[G].create.run(())
    } yield {
      assertEquals(fromMeter.timeUnit, TimeUnit.MICROSECONDS)
      assertEquals(fromBuilder.timeUnit, TimeUnit.MICROSECONDS)
    }
  }

}
