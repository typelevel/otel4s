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

package org.typelevel.otel4s.oteljava.metrics

import cats.effect.IO
import io.opentelemetry.sdk.metrics._
import munit.CatsEffectSuite
import org.typelevel.otel4s.metrics.BucketBoundaries
import org.typelevel.otel4s.oteljava.testkit.metrics.MetricsTestkit

import java.util.concurrent.TimeUnit
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

class DurationHistogramSuite extends CatsEffectSuite {

  test("view overrides advisory boundaries in the instrument's time unit") {
    val boundaries = List(0.1, 0.5, 1.0)

    def customize(builder: SdkMeterProviderBuilder): SdkMeterProviderBuilder =
      builder.registerView(
        InstrumentSelector.builder().setName("duration").setType(InstrumentType.HISTOGRAM).setUnit("s").build(),
        View
          .builder()
          .setAggregation(
            Aggregation.explicitBucketHistogram(
              ExplicitBucketHistogramOptions.builder().setBucketBoundaries(boundaries.map(Double.box).asJava).build()
            )
          )
          .build()
      )

    MetricsTestkit.inMemory[IO](_.addMeterProviderCustomizer(customize)).use { sdk =>
      for {
        meter <- sdk.meterProvider.get("meter")
        histogram <- meter
          .durationHistogram("duration", TimeUnit.SECONDS)
          .withExplicitBucketBoundaries(BucketBoundaries(1.0))
          .create
        _ <- histogram.record(250.millis)
        metrics <- sdk.collectMetrics
      } yield {
        assertEquals(metrics.size, 1)
        val metric = metrics.head
        assertEquals(metric.getUnit, "s")
        val point = metric.getHistogramData.getPoints.asScala.toList.head
        assertEquals(point.getBoundaries.asScala.toList.map(_.doubleValue()), boundaries)
        assertEquals(point.getCounts.asScala.toList.map(_.longValue()), List(0L, 1L, 0L, 0L))
        assertEquals(point.getSum, 0.25)
      }
    }
  }
}
