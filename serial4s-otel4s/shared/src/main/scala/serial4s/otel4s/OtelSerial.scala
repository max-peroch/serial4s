package serial4s.otel4s

import cats.effect.syntax.all.*
import cats.effect.{Clock, Concurrent, Resource}
import cats.syntax.all.*
import fs2.{Chunk, Pipe, Stream}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import serial4s.Serial
import serial4s.discovery.PortEvent
import serial4s.errors.{
  ListError,
  OpenError,
  ReadError,
  SerialException,
  WriteError
}
import serial4s.port.SerialPort
import serial4s.settings.{PollInterval, SerialSettings}

/** A [[serial4s.Serial]] that reports to OpenTelemetry what its ports do.
  *
  * Traces: one span for each `open` (`serial4s.open`), `list` (`serial4s.list`)
  * and `write` (`serial4s.write`), a child of whatever span is current, so a
  * driver's `command` shows the writes it made. A call that returns an error as
  * a value fails its span, with the error's case as `error.type`. A `read` has
  * no span: it waits for the device, so its duration says nothing about the
  * work, and a port that listens all day would make one span that lasts all
  * day.
  *
  * Metrics: `serial4s.operation.duration` (ms; open, list and write, by
  * operation and result), `serial4s.operation.failures` (by operation and error
  * type, reads too), `serial4s.io.bytes` (by direction), `serial4s.ports.open`
  * (how many are open now) and `serial4s.port.events` (from `watch`, by
  * `appeared` or `disappeared`).
  *
  * Privacy: the bytes that go through a port are never recorded, only their
  * count. The path of a port (`/dev/ttyUSB0`) and its settings are attributes
  * of the spans, not of the metrics.
  */
object OtelSerial {

  def apply[F[_]: Concurrent: Clock](
      underlying: Serial[F],
      tracer: Tracer[F],
      meter: Meter[F]
  ): F[Serial[F]] =
    Instruments.make(tracer, meter).map(new Traced(underlying, _))

  private final class Traced[F[_]](
      underlying: Serial[F],
      in: Instruments[F]
  )(using F: Concurrent[F])
      extends Serial[F] {

    def open(
        path: String,
        settings: SerialSettings
    ): Resource[F, Either[OpenError, SerialPort[F]]] =
      Resource
        .make(
          in.observe(
            Operation.Open,
            Attribute("serial4s.port.path", path),
            Attribute("serial4s.baud_rate", settings.baudRate.value.toLong),
            Attribute("serial4s.char_size", settings.charSize.bits.toLong),
            Attribute("serial4s.parity", settings.parity.toString),
            Attribute("serial4s.stop_bits", settings.stopBits.toString),
            Attribute("serial4s.flow_control", settings.flowControl.toString)
          )(underlying.open(path, settings).allocated)(
            _._1.left.toOption.map(ErrorTypes.open)
          ).flatTap((opened, _) => in.opened.whenA(opened.isRight))
        ) { (opened, release) =>
          release.guarantee(in.closed.whenA(opened.isRight))
        }
        .map((opened, _) => opened.map(new TracedPort(_, in)))

    def openStream(
        path: String,
        settings: SerialSettings
    ): Stream[F, SerialPort[F]] =
      Stream
        .resource(open(path, settings))
        .evalMap(
          _.fold(
            error => F.raiseError(SerialException.Open(error)),
            F.pure
          )
        )

    def list: F[Either[ListError, List[String]]] =
      in.observe(Operation.List)(underlying.list)(
        _.left.toOption.map(ErrorTypes.list)
      )

    def watch(every: PollInterval): Stream[F, PortEvent] =
      underlying.watch(every).evalTap(in.seen)
  }

  private final class TracedPort[F[_]](
      underlying: SerialPort[F],
      in: Instruments[F]
  )(using F: Concurrent[F])
      extends SerialPort[F] {

    def path: String             = underlying.path
    def settings: SerialSettings = underlying.settings

    def read: F[Either[ReadError, Chunk[Byte]]] =
      underlying.read.flatTap {
        case Right(chunk) => in.transferred(Direction.Received, chunk.size)
        case Left(error)  => in.failed(Operation.Read, ErrorTypes.read(error))
      }

    def write(chunk: Chunk[Byte]): F[Either[WriteError, Unit]] =
      in.observe(
        Operation.Write,
        Attribute("serial4s.port.path", path),
        Attribute("serial4s.length", chunk.size.toLong)
      )(underlying.write(chunk))(_.left.toOption.map(ErrorTypes.write))
        .flatTap(
          _.traverse_(_ => in.transferred(Direction.Sent, chunk.size))
        )

    // Built over the calls above, so a stream is counted as they are.
    def reads: Stream[F, Byte] =
      Stream
        .repeatEval(read)
        .evalMap(result =>
          F.fromEither(result.left.map(SerialException.Read(_)))
        )
        .unchunks

    def writes: Pipe[F, Byte, Nothing] =
      _.chunks
        .evalMap(chunk =>
          write(chunk).flatMap(result =>
            F.fromEither(result.left.map(SerialException.Write(_)))
          )
        )
        .drain

    def duplex: Pipe[F, Byte, Byte] =
      input => reads.concurrently(input.through(writes))
  }
}
