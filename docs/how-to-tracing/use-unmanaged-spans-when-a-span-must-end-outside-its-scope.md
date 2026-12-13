# Use unmanaged spans when a span must end outside its scope

Use this page when a span must stay open until code outside the current `use` or `surround` block decides the work is
finished, such as an async callback or a later acknowledgment.

If the span starts and ends in one effect, prefer the managed APIs from
[Create spans around effectful code](create-spans-around-effectful-code.md).
For `Resource` and `fs2.Stream` scope boundaries, see
[Trace Resource and fs2.Stream code](trace-resource-and-fs2-stream-code.md).

## Prerequisites

- [Set up otel4s in a JVM application](../how-to-jvm-setup/set-up-otel4s-in-a-jvm-application.md)
- [Create spans around effectful code](create-spans-around-effectful-code.md)

## 1. Start the span and keep a handle to it

`startUnmanaged` returns a `Span[F]` immediately and leaves it open until you call `end`.

```scala mdoc:reset:silent
import cats.effect.{Deferred, IO, IOApp, Spawn}
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

object Main extends IOApp.Simple {
  def run: IO[Unit] =
    OtelJava.autoConfigured[IO]().use { otel4s =>
      otel4s.tracerProvider.get("messaging-service").flatMap { case given Tracer[IO] =>
        Deferred[IO, Unit].flatMap { done =>
          receiveMessage(done) >> done.get
        }
      }
    }

  def receiveMessage(done: Deferred[IO, Unit])(using Tracer[IO]): IO[Unit] =
    Tracer[IO].span("message.receive").startUnmanaged.flatMap { span =>
      sendAckLater(
        Tracer[IO].childScope(span.context) {
          Tracer[IO].span("message.ack").surround(IO.sleep(50.millis))
        }.guarantee(span.end) >>
          done.complete(()).void
      )
    }

  def sendAckLater(onAck: IO[Unit]): IO[Unit] =
    Spawn[IO].start(IO.sleep(100.millis) >> onAck).void
}
```

This keeps `message.receive` open until the acknowledgment finishes, with `message.ack` as its child.
To update `message.receive`, use the `span` handle directly.

Span structure:

```mermaid
gantt
    dateFormat HH:mm:ss
    axisFormat %H:%M:%S

    section Spans
    message.receive :done, a1, 00:00:00, 00:00:10
    message.ack     :done, a2, 00:00:06, 00:00:09
```

## 2. End the span explicitly

An unmanaged span stays open until you call `end`.

If you forget to end it, the span remains open:

```scala mdoc:silent:reset
import cats.Monad
import cats.syntax.flatMap.*
import org.typelevel.otel4s.trace.{StatusCode, Tracer}

def leaked[F[_]: Monad: Tracer]: F[Unit] =
  Tracer[F].spanBuilder("manual-span").build.startUnmanaged.flatMap { span =>
    span.setStatus(StatusCode.Ok, "all good")
  }
```

End it explicitly when the later work finishes:

```scala mdoc:silent
def ended[F[_]: Monad: Tracer]: F[Unit] =
  Tracer[F].spanBuilder("manual-span").build.startUnmanaged.flatMap { span =>
    span.setStatus(StatusCode.Ok, "all good") >> span.end
  }
```

In callback code, `guarantee(span.end)` ends the span on success, failure, or cancellation.
`startUnmanaged` does not apply the builder's finalization strategy, so report errors or cancellation yourself
if needed. To choose the end time, call `span.end(timestamp)` with a `FiniteDuration` since the Unix epoch.

## 3. Create children of the unmanaged span

`startUnmanaged` does not make the returned span current automatically for later work.
Use `childScope(span.context)` around code that should create child spans or propagate its trace context.

A `SpanContext` contains trace identifiers and metadata, not the recording span. On the Java backend, `childScope`
uses a non-recording wrapper. Child spans and trace headers have the right IDs, but attributes, events, and status
updates through `currentSpanOrThrow` or `currentSpanOrNoop` do not reach the original span. Use the unmanaged span
handle for those updates.

Without `childScope`, the later span attaches to the current parent instead of the unmanaged span:

```scala mdoc:silent:reset
import cats.Monad
import cats.syntax.flatMap.*
import org.typelevel.otel4s.trace.Tracer

def nonPropagated[F[_]: Monad: Tracer]: F[Unit] =
  Tracer[F].span("auto").surround {
    Tracer[F].span("unmanaged").startUnmanaged.flatMap { unmanaged =>
      Tracer[F].span("child-1").use_ >> unmanaged.end
    }
  }
```

Span structure:

```mermaid
gantt
    dateFormat HH:mm:ss
    axisFormat %H:%M:%S

    section Spans
    auto       :done, a1, 00:00:00, 00:00:10
    unmanaged  :done, a2, 00:00:02, 00:00:09
    child-1    :done, a3, 00:00:02, 00:00:08
```

Use `childScope(unmanaged.context)` when the later work should be a child of the unmanaged span:

```scala mdoc:silent
def propagated[F[_]: Monad: Tracer]: F[Unit] =
  Tracer[F].span("auto").surround {
    Tracer[F].span("unmanaged").startUnmanaged.flatMap { unmanaged =>
      Tracer[F].childScope(unmanaged.context) {
        Tracer[F].span("child-1").use_ >> unmanaged.end
      }
    }
  }
```

Span structure:

```mermaid
gantt
    dateFormat HH:mm:ss
    axisFormat %H:%M:%S

    section Spans
    auto       :done, a1, 00:00:00, 00:00:10
    unmanaged  :done, a2, 00:00:02, 00:00:09
    child-1    :done, a3, 00:00:03, 00:00:08
```

For more background on how otel4s picks a parent span and what `childScope` changes, see
[Choosing parent spans and tracing scopes](../explanations/choosing-parent-spans-and-tracing-scopes.md).

## 4. Let application code update the current span

If application code updates the current span, use `resource` and its `trace` function:

```scala mdoc:silent:reset
import cats.effect.IO
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.Tracer

def recordRequest(implicit tracer: Tracer[IO]): IO[Unit] =
  tracer.span("request").resource.use { res =>
    res.trace {
      tracer.currentSpanOrThrow.flatMap { current =>
        current.addAttribute(Attribute("request.id", "123"))
      }
    }
  }
```

If the span is recording, the attribute is added to `request`. The span ends when `use` finishes, so keep the
resource open until any callbacks or response body have finished too.

To keep baggage and custom context values for work that runs later, use `res.trace(contextManager.captureScope)`.
See
[Preserve context for deferred work](preserve-context-for-deferred-work.md) and the
[streaming example](trace-resource-and-fs2-stream-code.md).

## 5. Transfer a scoped handle to a callback

Use `startUnmanagedHandle` when later work needs the recording span as its current span and completion should apply
the builder's finalization strategy. `handle.trace` restores the previous context after each effect; it does not
complete the span.

This helper registers work to run later. The registration operation must either accept responsibility for running the
callback or fail without retaining it:

```scala mdoc:silent:reset
import cats.effect.{IO, Resource}
import org.typelevel.otel4s.trace.Tracer

def registerTracedWork(work: IO[Unit], register: IO[Unit] => IO[Unit])(using tracer: Tracer[IO]): IO[Unit] =
  IO.uncancelable { _ =>
    tracer.span("deferred-work").startUnmanagedHandle.flatMap { handle =>
      val callback = handle.trace(work).guaranteeCase { outcome =>
        handle.complete(Resource.ExitCase.fromOutcome(outcome))
      }
      register(callback).onError { case error =>
        handle.complete(Resource.ExitCase.Errored(error))
      }
    }
  }
```

Acquisition and registration are masked so cancellation cannot leave an acquired handle without an owner.
After registration succeeds, the recipient must ensure the callback runs. If it can discard accepted work, also give it
a cleanup action that calls `handle.complete(Resource.ExitCase.Canceled)`. If neither action runs, the span remains open.
Use the managed APIs when the work can stay within a resource scope.

`complete` uses the first supplied outcome and end time; later calls do nothing and do not wait for an in-progress
completion. To share a completion boundary with metrics, capture `IO.realTime` before recording telemetry and pass
that value to `handle.complete(exitCase, timestamp)`.

## What's next

- Work with `Resource` and `fs2.Stream` scope boundaries:
  [Trace Resource and fs2.Stream code](trace-resource-and-fs2-stream-code.md)
- Learn how otel4s chooses a parent span:
  [Choosing parent spans and tracing scopes](../explanations/choosing-parent-spans-and-tracing-scopes.md)
