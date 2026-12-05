package serial4s.web

import cats.effect.{Async, Resource}
import cats.syntax.all.*
import serial4s.backend.{Backend, Device}
import serial4s.errors.{ListError, OpenError, SystemError}
import serial4s.interop.JsErrors
import serial4s.settings.{
  CharSize,
  FlowControl,
  Parity,
  SerialSettings,
  StopBits
}

import scala.scalajs.js

/** A USB filter for the browser's port chooser: a vendor, and optionally one of
  * its products.
  */
final case class WebSerialFilter(
    usbVendorId: Int,
    usbProductId: Option[Int] = None
)

/** A [[Backend]] over Web Serial (`navigator.serial`, Chromium browsers).
  *
  * A page can only reach the ports the user has granted it through the
  * browser's chooser ([[WebSerialBackend.request]]). Those are what [[list]]
  * returns, named by [[WebSerialNames]], and what [[open]] takes. Web Serial
  * opens a port for this page alone: a second open of the same port is
  * `PortBusy`. Whether another program holds it, the browser does not say: that
  * is an `Io` error with the browser's `NetworkError`.
  */
private[serial4s] final class WebSerialBackend[F[_]](serial: js.Dynamic)(using
    F: Async[F]
) extends Backend[F] {

  private def granted: F[List[(String, js.Dynamic)]] =
    F.fromPromise(
      F.delay(serial.getPorts().asInstanceOf[js.Promise[js.Array[js.Dynamic]]])
    ).map { ports =>
      val list = ports.toList
      WebSerialNames.all(list.map(WebSerialBackend.info)).zip(list)
    }

  def open(
      path: String,
      settings: SerialSettings
  ): Resource[F, Either[OpenError, Device[F]]] =
    Resource
      .make(acquire(path, settings))(
        _.traverse_(_.release)
      )
      .map(_.map(device => device: Device[F]))

  private def acquire(
      path: String,
      settings: SerialSettings
  ): F[Either[OpenError, WebSerialDevice[F]]] =
    WebSerialBackend.options(settings) match {
      case Left(reason) =>
        F.pure(
          Left(
            OpenError.InvalidSettings(
              path,
              SystemError.JavaScript("NotSupportedError", reason)
            )
          )
        )
      case Right(options) =>
        granted.flatMap(_.collectFirst { case (`path`, port) => port } match {
          case None       => F.pure(Left(OpenError.NoSuchPort(path)))
          case Some(port) =>
            F.fromPromise(
              F.delay(port.open(options).asInstanceOf[js.Promise[Any]])
            ).as(
              Right(new WebSerialDevice[F](port)): Either[
                OpenError,
                WebSerialDevice[F]
              ]
            ).recover { case js.JavaScriptException(error) =>
              Left(WebSerialBackend.openError(path, error.asInstanceOf[js.Any]))
            }
        })
    }

  def list: F[Either[ListError, List[String]]] =
    granted
      .map(ports =>
        Right(ports.map(_._1).sorted): Either[ListError, List[String]]
      )
      .recover { case js.JavaScriptException(error) =>
        Left(
          ListError.Unreadable(
            "navigator.serial",
            JsErrors.message(error.asInstanceOf[js.Any])
          )
        )
      }
}

private[serial4s] object WebSerialBackend {

  /** `navigator.serial`, if this page has it. */
  def available: Option[js.Dynamic] =
    if (js.typeOf(js.Dynamic.global.navigator) == "undefined") None
    else {
      val serial = js.Dynamic.global.navigator.serial
      if (JsErrors.isNull(serial)) None else Some(serial)
    }

  private def optional(value: js.Dynamic): Option[js.Dynamic] =
    if (JsErrors.isNull(value)) None else Some(value)

  def info(port: js.Dynamic): WebSerialNames.Info = {
    val info = port.getInfo()
    WebSerialNames.Info(
      usbVendorId = optional(info.usbVendorId).map(_.asInstanceOf[Int]),
      usbProductId = optional(info.usbProductId).map(_.asInstanceOf[Int]),
      bluetoothServiceClassId =
        optional(info.bluetoothServiceClassId).map(_.toString)
    )
  }

  /** The `SerialOptions` for `settings`, or why Web Serial cannot do them: it
    * has 7 or 8 data bits and no software flow control.
    */
  def options(settings: SerialSettings): Either[String, js.Object] =
    for {
      dataBits <- settings.charSize match {
        case CharSize.Seven => Right(7)
        case CharSize.Eight => Right(8)
        case other          =>
          Left(s"Web Serial has 7 or 8 data bits, not ${other.bits}")
      }
      flowControl <- settings.flowControl match {
        case FlowControl.Off      => Right("none")
        case FlowControl.Hardware => Right("hardware")
        case FlowControl.Software =>
          Left("Web Serial has no software flow control")
      }
    } yield js.Dynamic.literal(
      baudRate = settings.baudRate.value,
      dataBits = dataBits,
      stopBits = settings.stopBits match {
        case StopBits.One => 1
        case StopBits.Two => 2
      },
      parity = settings.parity match {
        case Parity.NoParity => "none"
        case Parity.Even     => "even"
        case Parity.Odd      => "odd"
      },
      flowControl = flowControl,
      bufferSize = BufferSize
    )

  /** The read and write buffer, as on the other backends. */
  val BufferSize: Int = 4096

  /** `open()`'s rejections, from the specification: `InvalidStateError` if this
    * page has the port open, `TypeError` for settings it refuses, and
    * `NetworkError` for any failure of the operating system's open.
    */
  def openError(path: String, error: js.Any): OpenError = {
    val name  = JsErrors.name(error)
    val cause = SystemError.JavaScript(name, JsErrors.message(error))
    name match {
      case "InvalidStateError" => OpenError.PortBusy(path)
      case "TypeError"         => OpenError.InvalidSettings(path, cause)
      case _                   => OpenError.Io(path, cause)
    }
  }

  /** Shows the browser's chooser and returns the name of the port the user
    * granted, or `None` if they chose nothing. The browser only shows it in
    * answer to a click or a key press: called at another time, it fails with a
    * `SecurityError`, which is a mistake in the program, not a value.
    */
  def request[F[_]](serial: js.Dynamic, filters: List[WebSerialFilter])(using
      F: Async[F]
  ): F[Option[String]] = {
    val options = js.Dynamic.literal(
      filters = js.Array(filters.map { filter =>
        val literal = js.Dynamic.literal(usbVendorId = filter.usbVendorId)
        filter.usbProductId.foreach(id => literal.usbProductId = id)
        literal: js.Any
      }*)
    )
    F.fromPromise(
      F.delay(serial.requestPort(options).asInstanceOf[js.Promise[js.Dynamic]])
    ).flatMap { chosen =>
      F.fromPromise(
        F.delay(
          serial.getPorts().asInstanceOf[js.Promise[js.Array[js.Dynamic]]]
        )
      ).map { ports =>
        val list  = ports.toList
        val names = WebSerialNames.all(list.map(info))
        names.zip(list).collectFirst {
          case (name, port) if port eq chosen => name
        }
      }
    }.recover {
      case js.JavaScriptException(error)
          if JsErrors.name(error.asInstanceOf[js.Any]) == "NotFoundError" =>
        None
    }
  }
}
