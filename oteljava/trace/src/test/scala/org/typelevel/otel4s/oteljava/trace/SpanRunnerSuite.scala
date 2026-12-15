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

import cats.Applicative
import cats.effect.Deferred
import cats.effect.IO
import cats.effect.IOLocal
import cats.effect.Resource
import cats.effect.testkit.TestControl
import cats.mtl.Local
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.`export`.SimpleSpanProcessor
import munit.CatsEffectSuite
import org.typelevel.otel4s.oteljava.context.Context
import org.typelevel.otel4s.trace.SpanFinalizer

import scala.concurrent.duration._

class SpanRunnerSuite extends CatsEffectSuite {
  test("complete: cancellation cannot interrupt the first completion or let another call replace it") {
    val exporter = Resource.make(IO(InMemorySpanExporter.create()))(e => IO(e.close()))
    exporter.use { exporter =>
      Resource
        .make(IO {
          SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
        })(p => IO(p.close()))
        .use { provider =>
          TestControl.executeEmbed {
            for {
              entered <- Deferred[IO, Unit]
              proceed <- Deferred[IO, Unit]
              storage <- IOLocal(Context.root)
              local = new Local[IO, Context] {
                val applicative: Applicative[IO] = Applicative[IO]
                def ask[E >: Context]: IO[E] = storage.get.map(identity[E])
                def local[A](fa: IO[A])(f: Context => Context): IO[A] =
                  entered.complete(()).void *> proceed.get *> storage.asLocal.local(fa)(f)
              }
              scope = TraceScopeImpl.fromLocal[IO](local)
              runner = SpanRunner.fromTraceScope(scope)
              context = SpanRunner.RunnerContext(
                provider.get("test").spanBuilder("manual").setStartTimestamp(100, MILLISECONDS),
                true,
                SpanFinalizer.Strategy.empty
              )
              handle <- runner.startUnmanagedHandle(Some(context))
              owner <- handle.complete(Resource.ExitCase.Succeeded, 200.millis).start
              _ <- entered.get
              _ <- handle.complete(Resource.ExitCase.Canceled, 300.millis)
              _ <- IO(assertEquals(exporter.getFinishedSpanItems.size(), 0))
              cancel <- owner.cancel.start
              _ <- IO.sleep(1.second)
              _ <- proceed.complete(())
              _ <- cancel.joinWithNever
              _ <- owner.join
              _ <- IO {
                val spans = exporter.getFinishedSpanItems
                assertEquals(spans.size(), 1)
                assertEquals(spans.get(0).getEndEpochNanos, 200.millis.toNanos)
              }
            } yield ()
          }
        }
    }
  }
}
