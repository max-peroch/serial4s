package serial4s.node

import cats.effect.{Async, Resource}
import cats.syntax.all.*
import serial4s.backend.{Backend, Device}
import serial4s.errors.{ListError, OpenError}
import serial4s.settings.{FlowControl, Parity, SerialSettings, StopBits}
import serial4s.interop.JsErrors

import scala.scalajs.js

/** A [[Backend]] over node-serialport: `SerialPort` from the `serialport`
  * package, or any class with its constructor and its static `list`
  * (`SerialPortMock`, or a `SerialPortStream` over another binding).
  *
  * The port locks the device (`lock: true`, `flock` on macOS and Linux), and
  * Windows opens it exclusively, as the other backends do.
  */
private[serial4s] final class NodeBackend[F[_]](portClass: js.Dynamic)(using
    F: Async[F]
) extends Backend[F] {

  def open(
      path: String,
      settings: SerialSettings
  ): Resource[F, Either[OpenError, Device[F]]] =
    if (path.contains('\u0000')) Resource.pure(Left(OpenError.NoSuchPort(path)))
    else
      Resource
        .make(acquire(path, settings))(_.traverse_(release))
        .map(_.map(port => new NodeDevice[F](port)))

  private def acquire(
      path: String,
      settings: SerialSettings
  ): F[Either[OpenError, NodePort]] =
    F.async[Either[OpenError, NodePort]] { callback =>
      F.delay {
        def failed(error: js.Any): Unit =
          callback(
            Right(
              Left(
                NodeErrors.open(
                  path,
                  JsErrors.name(error),
                  JsErrors.message(error)
                )
              )
            )
          )
        try {
          val port = js.Dynamic
            .newInstance(portClass)(NodeBackend.options(path, settings))
            .asInstanceOf[NodePort]
          // An `error` event with no listener throws out of the event loop:
          // this one keeps it in the stream, where a read or write sees it.
          port.on("error", (_: js.Any) => ())
          port.open(error =>
            if (JsErrors.isNull(error)) callback(Right(Right(port)))
            else failed(error)
          )
        } catch {
          case js.JavaScriptException(error) => failed(error.asInstanceOf)
        }
        None
      }
    }

  /** Closes the port, unless it is closed already (it went away). A close that
    * fails leaves nothing for the caller to do.
    */
  private def release(port: NodePort): F[Unit] =
    F.async_[Unit] { callback =>
      if (port.isOpen) port.close(_ => callback(Right(())))
      else callback(Right(()))
    }

  def list: F[Either[ListError, List[String]]] =
    F.fromPromise(F.delay(portClass.list().asInstanceOf[js.Promise[js.Any]]))
      .map { ports =>
        Right(
          ports
            .asInstanceOf[js.Array[js.Dynamic]]
            .toList
            .map(_.path.asInstanceOf[String])
            .sorted
        ): Either[ListError, List[String]]
      }
      .recover { case js.JavaScriptException(error) =>
        Left(
          ListError.Unreadable(
            "SerialPort.list",
            JsErrors.message(error.asInstanceOf)
          )
        )
      }
}

private[serial4s] object NodeBackend {

  /** The constructor's options: node-serialport's `OpenOptions` (from
    * `@serialport/bindings-interface`), not opened until `open` is called.
    */
  def options(path: String, settings: SerialSettings): js.Object =
    js.Dynamic.literal(
      path = path,
      baudRate = settings.baudRate.value,
      dataBits = settings.charSize.bits,
      stopBits = settings.stopBits match {
        case StopBits.One => 1
        case StopBits.Two => 2
      },
      parity = settings.parity match {
        case Parity.NoParity => "none"
        case Parity.Even     => "even"
        case Parity.Odd      => "odd"
      },
      rtscts = settings.flowControl == FlowControl.Hardware,
      xon = settings.flowControl == FlowControl.Software,
      xoff = settings.flowControl == FlowControl.Software,
      lock = true,
      autoOpen = false
    )
}
