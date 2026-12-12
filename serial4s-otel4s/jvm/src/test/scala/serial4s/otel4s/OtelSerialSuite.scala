package serial4s.otel4s

import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref, Resource}
import fs2.Chunk
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.trace.data.SpanData
import munit.CatsEffectSuite
import org.typelevel.otel4s.oteljava.testkit.OtelJavaTestkit
import serial4s.Serial
import serial4s.backend.{Backend, Device}
import serial4s.discovery.PortEvent
import serial4s.errors.{
  ListError,
  OpenError,
  ReadError,
  SerialException,
  WriteError
}
import serial4s.settings.{BaudRate, PollInterval, SerialSettings}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The decorator over a pretend backend: no port, no operating system. */
final class OtelSerialSuite extends CatsEffectSuite {

  private val secret = "hunter2"

  /** A device that answers `reads` in order, then `Disconnected`, and writes
    * with `writeOutcome`.
    */
  private final class FakeDevice(
      reads: Ref[IO, List[Either[ReadError, Chunk[Byte]]]],
      writeOutcome: Either[WriteError, Unit]
  ) extends Device[IO] {
    def read: IO[Either[ReadError, Chunk[Byte]]] =
      reads.modify {
        case head :: tail => (tail, head)
        case Nil          => (Nil, Left(ReadError.Disconnected))
      }
    def write(chunk: Chunk[Byte]): IO[Either[WriteError, Unit]] =
      IO.pure(writeOutcome)
    def shutdown: IO[Unit] = IO.unit
  }

  /** A backend that opens `device`, or fails with `openError`, and lists what
    * `listings` holds, one per call, the last one for ever.
    */
  private def backend(
      reads: List[Either[ReadError, Chunk[Byte]]] = Nil,
      writeOutcome: Either[WriteError, Unit] = Right(()),
      openError: Option[OpenError] = None,
      listings: List[List[String]] = List(Nil)
  ): IO[Backend[IO]] =
    for {
      scripted <- Ref.of[IO, List[Either[ReadError, Chunk[Byte]]]](reads)
      pending  <- Ref.of[IO, List[List[String]]](listings)
    } yield new Backend[IO] {
      def open(
          path: String,
          settings: SerialSettings
      ): Resource[IO, Either[OpenError, Device[IO]]] =
        Resource.pure(
          openError.toLeft(new FakeDevice(scripted, writeOutcome): Device[IO])
        )
      def list: IO[Either[ListError, List[String]]] =
        pending
          .modify {
            case last :: Nil  => (List(last), last)
            case head :: tail => (tail, head)
            case Nil          => (Nil, Nil)
          }
          .map(Right(_))
    }

  /** What `f` did to an instrumented `Serial`: the spans, and the metrics
    * collected after it ended.
    */
  private def observed(
      backend: IO[Backend[IO]]
  )(
      f: Serial[IO] => IO[Unit]
  ): IO[(List[SpanData], List[MetricData])] =
    OtelJavaTestkit.inMemory[IO]().use { kit =>
      for {
        tracer  <- kit.tracerProvider.get("test")
        meter   <- kit.meterProvider.get("test")
        serial  <- backend.map(new Serial.Live[IO](_))
        traced  <- OtelSerial(serial, tracer, meter)
        _       <- f(traced)
        spans   <- kit.finishedSpans
        metrics <- kit.collectMetrics
      } yield (spans, metrics)
    }

  private def span(spans: List[SpanData], name: String): SpanData =
    spans.find(_.getName == name).getOrElse(fail(s"no span $name in $spans"))

  private def string(span: SpanData, key: String): Option[String] =
    Option(span.getAttributes.get(AttributeKey.stringKey(key)))

  private def long(span: SpanData, key: String): Option[Long] =
    Option(span.getAttributes.get(AttributeKey.longKey(key))).map(_.toLong)

  /** The total of a counter, over the points whose attributes include `tags`.
    */
  private def total(
      metrics: List[MetricData],
      name: String,
      tags: (String, String)*
  ): Long =
    metrics
      .filter(_.getName == name)
      .flatMap(_.getLongSumData.getPoints.asScala)
      .filter(point =>
        tags.forall((key, value) =>
          Option(point.getAttributes.get(AttributeKey.stringKey(key)))
            .contains(value)
        )
      )
      .map(_.getValue)
      .sum

  private val text: Chunk[Byte] = Chunk.array(secret.getBytes)

  test("open is a span with the path and the line settings") {
    val settings = SerialSettings(baudRate = BaudRate.B9600)
    observed(backend())(serial => serial.open("/dev/ttyTEST", settings).use_)
      .map { (spans, _) =>
        val open = span(spans, "serial4s.open")
        assertEquals(string(open, "serial4s.port.path"), Some("/dev/ttyTEST"))
        assertEquals(long(open, "serial4s.baud_rate"), Some(9600L))
        assertEquals(long(open, "serial4s.char_size"), Some(8L))
        assertEquals(string(open, "serial4s.parity"), Some("NoParity"))
        assertEquals(open.getStatus.getStatusCode, StatusCode.UNSET)
      }
  }

  test("a port that cannot be opened is a failed span, and is not counted") {
    observed(backend(openError = Some(OpenError.PortBusy("/dev/ttyTEST"))))(
      serial =>
        serial
          .open("/dev/ttyTEST")
          .use(opened =>
            IO(assertEquals(opened.left.map(_.productPrefix), Left("PortBusy")))
          )
    ).map { (spans, metrics) =>
      val open = span(spans, "serial4s.open")
      assertEquals(open.getStatus.getStatusCode, StatusCode.ERROR)
      assertEquals(string(open, "error.type"), Some("PortBusy"))
      assertEquals(
        total(
          metrics,
          "serial4s.operation.failures",
          "serial4s.operation" -> "open",
          "error.type"         -> "PortBusy"
        ),
        1L
      )
      assertEquals(total(metrics, "serial4s.ports.open"), 0L)
    }
  }

  test("a port that is open is counted until it is released") {
    for {
      during <- Ref.of[IO, Long](-1L)
      result <- OtelJavaTestkit.inMemory[IO]().use { kit =>
        for {
          tracer <- kit.tracerProvider.get("test")
          meter  <- kit.meterProvider.get("test")
          serial <- backend().map(new Serial.Live[IO](_))
          traced <- OtelSerial(serial, tracer, meter)
          _      <- traced
            .open("/dev/ttyTEST")
            .use(_ =>
              kit.collectMetrics.flatMap(metrics =>
                during.set(total(metrics, "serial4s.ports.open"))
              )
            )
          after <- kit.collectMetrics
        } yield total(after, "serial4s.ports.open")
      }
      open <- during.get
    } yield {
      assertEquals(open, 1L)
      assertEquals(result, 0L)
    }
  }

  test("a write is a span with its length, a child of the caller's span") {
    OtelJavaTestkit.inMemory[IO]().use { kit =>
      for {
        tracer <- kit.tracerProvider.get("test")
        meter  <- kit.meterProvider.get("test")
        serial <- backend().map(new Serial.Live[IO](_))
        traced <- OtelSerial(serial, tracer, meter)
        _      <- tracer
          .span("driver.command")
          .surround(traced.open("/dev/ttyTEST").use(_.toOption.get.write(text)))
        spans   <- kit.finishedSpans
        metrics <- kit.collectMetrics
      } yield {
        val write  = span(spans, "serial4s.write")
        val parent = span(spans, "driver.command")
        assertEquals(write.getParentSpanId, parent.getSpanId)
        assertEquals(long(write, "serial4s.length"), Some(text.size.toLong))
        assertEquals(
          total(metrics, "serial4s.io.bytes", "serial4s.direction" -> "write"),
          text.size.toLong
        )
      }
    }
  }

  test("a write that fails is a failed span and counts no bytes") {
    observed(backend(writeOutcome = Left(WriteError.Disconnected)))(serial =>
      serial.open("/dev/ttyTEST").use(_.toOption.get.write(text).void)
    ).map { (spans, metrics) =>
      val write = span(spans, "serial4s.write")
      assertEquals(write.getStatus.getStatusCode, StatusCode.ERROR)
      assertEquals(string(write, "error.type"), Some("Disconnected"))
      assertEquals(
        total(metrics, "serial4s.io.bytes", "serial4s.direction" -> "write"),
        0L
      )
      assertEquals(
        total(
          metrics,
          "serial4s.operation.failures",
          "serial4s.operation" -> "write"
        ),
        1L
      )
    }
  }

  test("a read counts its bytes and has no span") {
    observed(backend(reads = List(Right(text))))(serial =>
      serial
        .open("/dev/ttyTEST")
        .use(
          _.toOption.get.read
            .map(got => assertEquals(got.map(_.toList), Right(text.toList)))
        )
    ).map { (spans, metrics) =>
      assert(!spans.exists(_.getName == "serial4s.read"), spans.toString)
      assertEquals(
        total(metrics, "serial4s.io.bytes", "serial4s.direction" -> "read"),
        text.size.toLong
      )
    }
  }

  test("a read that fails is counted by its error") {
    observed(backend())(serial =>
      serial.open("/dev/ttyTEST").use(_.toOption.get.read.void)
    ).map { (_, metrics) =>
      assertEquals(
        total(
          metrics,
          "serial4s.operation.failures",
          "serial4s.operation" -> "read",
          "error.type"         -> "Disconnected"
        ),
        1L
      )
    }
  }

  test("the streams go through the instrumented calls, and fail as before") {
    observed(backend(reads = List(Right(text))))(serial =>
      serial
        .openStream("/dev/ttyTEST")
        .flatMap(_.reads)
        .compile
        .toList
        .attempt
        .map(result =>
          assertEquals(
            result.left.map(_.getClass),
            Left(classOf[SerialException.Read])
          )
        )
    ).map { (_, metrics) =>
      assertEquals(
        total(metrics, "serial4s.io.bytes", "serial4s.direction" -> "read"),
        text.size.toLong
      )
    }
  }

  test("a stream that cannot open its port fails with the open error") {
    observed(backend(openError = Some(OpenError.PortBusy("/dev/ttyTEST"))))(
      serial =>
        serial.openStream("/dev/ttyTEST").compile.drain.attempt.map { result =>
          assertEquals(
            result.left.map(_.getClass),
            Left(classOf[SerialException.Open])
          )
        }
    ).map((spans, _) =>
      assertEquals(
        string(span(spans, "serial4s.open"), "error.type"),
        Some("PortBusy")
      )
    )
  }

  test("list is a span, and returns what the backend listed") {
    observed(backend(listings = List(List("/dev/ttyA"))))(serial =>
      serial.list.map(assertEquals(_, Right(List("/dev/ttyA"))))
    ).map((spans, _) =>
      assertEquals(
        span(spans, "serial4s.list").getStatus.getStatusCode,
        StatusCode.UNSET
      )
    )
  }

  test("the ports that appear and disappear are counted") {
    val every = PollInterval(1.second).toOption.get
    TestControl.executeEmbed(
      observed(
        backend(listings = List(Nil, List("/dev/ttyA"), Nil))
      )(serial =>
        serial.watch(every).take(2).compile.toList.map { events =>
          assertEquals(
            events,
            List(
              PortEvent.Appeared("/dev/ttyA"),
              PortEvent.Disappeared("/dev/ttyA")
            )
          )
        }
      ).map { (_, metrics) =>
        assertEquals(
          total(
            metrics,
            "serial4s.port.events",
            "serial4s.event" -> "appeared"
          ),
          1L
        )
        assertEquals(
          total(
            metrics,
            "serial4s.port.events",
            "serial4s.event" -> "disappeared"
          ),
          1L
        )
      }
    )
  }

  test("the bytes and the contents of an error are never recorded") {
    observed(
      backend(
        reads = List(Right(text)),
        writeOutcome = Left(WriteError.Disconnected)
      )
    )(serial =>
      serial
        .open("/dev/ttyTEST")
        .use(opened => {
          val port = opened.toOption.get
          port.write(text) *> port.read.void
        })
    ).map { (spans, metrics) =>
      val recorded = spans.flatMap(span =>
        span.getAttributes.asMap.values.asScala.map(_.toString) ++
          span.getEvents.asScala.map(_.toString)
      ) ++ metrics
        .flatMap(_.getLongSumData.getPoints.asScala)
        .flatMap(point =>
          point.getAttributes.asMap.values.asScala.map(_.toString)
        )
      assert(!recorded.exists(_.contains(secret)), recorded.toString)
    }
  }
}
