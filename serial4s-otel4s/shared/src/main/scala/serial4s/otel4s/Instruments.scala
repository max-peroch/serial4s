package serial4s.otel4s

import cats.effect.{Clock, MonadCancelThrow}
import cats.syntax.all.*
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{Counter, Histogram, Meter, UpDownCounter}
import org.typelevel.otel4s.trace.{StatusCode, Tracer}
import serial4s.discovery.PortEvent
import serial4s.errors.{ListError, OpenError, ReadError, WriteError}

import scala.concurrent.duration.MILLISECONDS

/** What a call does to a port, as the name that goes in a span and an
  * attribute.
  */
private[otel4s] enum Operation(val label: String) {
  case Open  extends Operation("open")
  case List  extends Operation("list")
  case Write extends Operation("write")
  case Read  extends Operation("read")
}

/** Which way bytes went. */
private[otel4s] enum Direction(val label: String) {
  case Received extends Direction("read")
  case Sent     extends Direction("write")
}

/** The `error.type` of an error value: the name of its case, never its
  * contents, which can carry a path or the operating system's text.
  */
private[otel4s] object ErrorTypes {

  def open(error: OpenError): String = error match {
    case _: OpenError.NoSuchPort      => "NoSuchPort"
    case _: OpenError.AccessDenied    => "AccessDenied"
    case _: OpenError.PortBusy        => "PortBusy"
    case _: OpenError.InvalidSettings => "InvalidSettings"
    case _: OpenError.Io              => "Io"
  }

  def read(error: ReadError): String = error match {
    case ReadError.Disconnected => "Disconnected"
    case ReadError.Closed       => "Closed"
    case _: ReadError.Io        => "Io"
  }

  def write(error: WriteError): String = error match {
    case WriteError.Disconnected => "Disconnected"
    case WriteError.Closed       => "Closed"
    case _: WriteError.Io        => "Io"
  }

  def list(error: ListError): String = error match {
    case _: ListError.NoSuchDirectory => "NoSuchDirectory"
    case _: ListError.AccessDenied    => "AccessDenied"
    case _: ListError.Unreadable      => "Unreadable"
  }

  def event(event: PortEvent): String = event match {
    case _: PortEvent.Appeared    => "appeared"
    case _: PortEvent.Disappeared => "disappeared"
  }
}

/** Runs a call in a span, and records how long it took and how it ended.
  *
  * The metrics' attributes are few and fixed (the operation, the result, the
  * error type), so their cardinality stays low; the port's path is on the spans
  * only. The bytes that go through a port are counted, never recorded.
  */
private[otel4s] final class Instruments[F[_]: MonadCancelThrow: Clock](
    tracer: Tracer[F],
    duration: Histogram[F, Double],
    failures: Counter[F, Long],
    bytes: Counter[F, Long],
    portsOpen: UpDownCounter[F, Long],
    events: Counter[F, Long]
) {

  /** Runs `fa` in a span named after `operation`. `failure` says, from what
    * `fa` returned, the `error.type` if the call failed: an error that is a
    * value fails the span too, as an exception does.
    */
  def observe[A](operation: Operation, attributes: Attribute[?]*)(
      fa: F[A]
  )(failure: A => Option[String]): F[A] =
    tracer
      .spanBuilder(s"serial4s.${operation.label}")
      .addAttributes(attributes*)
      .build
      .use { span =>
        for {
          start <- Clock[F].monotonic
          done  <- fa.attempt
          end   <- Clock[F].monotonic
          errorType = done.fold(
            error => Some(error.getClass.getSimpleName),
            failure
          )
          tags = List(Attribute("serial4s.operation", operation.label))
          _ <- errorType.traverse_(kind =>
            span.addAttribute(Attribute("error.type", kind)) *>
              span.setStatus(StatusCode.Error, kind)
          )
          _ <- duration.record(
            (end - start).toUnit(MILLISECONDS),
            Attribute(
              "serial4s.result",
              if (errorType.isEmpty) "ok" else "error"
            ) :: tags
          )
          _ <- errorType.traverse_(failed(operation, _))
          a <- done.pure[F].rethrow
        } yield a
      }

  def failed(operation: Operation, errorType: String): F[Unit] =
    failures.add(
      1L,
      Attribute("serial4s.operation", operation.label),
      Attribute("error.type", errorType)
    )

  def transferred(direction: Direction, count: Int): F[Unit] =
    bytes.add(count.toLong, Attribute("serial4s.direction", direction.label))

  def opened: F[Unit] = portsOpen.inc()

  def closed: F[Unit] = portsOpen.dec()

  def seen(event: PortEvent): F[Unit] =
    events.add(1L, Attribute("serial4s.event", ErrorTypes.event(event)))
}

private[otel4s] object Instruments {

  def make[F[_]: MonadCancelThrow: Clock](
      tracer: Tracer[F],
      meter: Meter[F]
  ): F[Instruments[F]] =
    for {
      duration <- meter
        .histogram[Double]("serial4s.operation.duration")
        .withUnit("ms")
        .withDescription(
          "A call that returns at once (open, list, write), by operation and result"
        )
        .create
      failures <- meter
        .counter[Long]("serial4s.operation.failures")
        .withDescription("Calls that failed, by operation and error type")
        .create
      bytes <- meter
        .counter[Long]("serial4s.io.bytes")
        .withUnit("By")
        .withDescription("Bytes read from and written to ports, by direction")
        .create
      portsOpen <- meter
        .upDownCounter[Long]("serial4s.ports.open")
        .withDescription("Ports that are open")
        .create
      events <- meter
        .counter[Long]("serial4s.port.events")
        .withDescription("Ports that appeared or disappeared, by event")
        .create
    } yield new Instruments(
      tracer,
      duration,
      failures,
      bytes,
      portsOpen,
      events
    )
}
