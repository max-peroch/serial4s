package serial4s

import serial4s.errors.PlatformError
import serial4s.node.{NodeBackend, NodeModules}
import serial4s.web.{WebSerialBackend, WebSerialFilter}
import cats.effect.Async

import scala.scalajs.js

/** Scala.js's way to a serial port: node-serialport on Node.js, Web Serial in a
  * browser.
  */
private[serial4s] trait SerialPlatform {

  /** On Node.js, node-serialport's `SerialPort` from the `serialport` package
    * (13 or newer) the program depends on. In a browser, Web Serial
    * (`navigator.serial`, Chromium browsers), over the ports the user has
    * granted: see [[requestWebSerialPort]]. Anywhere else, or when that is
    * missing, why not.
    */
  def make[F[_]](using F: Async[F]): F[Either[PlatformError, Serial[F]]] =
    F.delay(
      SerialPlatform
        .choose(
          NodeModules.isNode,
          NodeModules.load("serialport"),
          WebSerialBackend.available
        )
        .left
        .map(PlatformError.Unsupported(_))
        .map {
          case SerialPlatform.Found.Node(portClass) =>
            fromNodeSerialPort[F](portClass)
          case SerialPlatform.Found.Web(serial) => fromWebSerial[F](serial)
        }
    )

  /** node-serialport through a class the caller loaded: `SerialPort` from the
    * `serialport` package, `SerialPortMock` for tests, or any class with the
    * same constructor and static `list`. For a program that cannot `require`
    * (an ES module bundled without it), or one that wants another binding.
    */
  def fromNodeSerialPort[F[_]](portClass: js.Any)(using
      F: Async[F]
  ): Serial[F] =
    new Serial.Live[F](
      new NodeBackend[F](portClass.asInstanceOf[js.Dynamic])
    )

  /** Web Serial through an object with `navigator.serial`'s `getPorts` (and
    * `requestPort`): `navigator.serial` itself, or a stand-in for tests.
    */
  def fromWebSerial[F[_]](serial: js.Any)(using F: Async[F]): Serial[F] =
    new Serial.Live[F](new WebSerialBackend[F](serial.asInstanceOf[js.Dynamic]))

  /** Shows the browser's port chooser and returns the name of the port the user
    * granted (for [[Serial.open]]), or `None` if they chose nothing. Call it in
    * answer to a click or a key press: at any other time the browser refuses
    * with a `SecurityError`, and the effect fails. Without Web Serial it fails
    * the same way.
    */
  def requestWebSerialPort[F[_]](filters: List[WebSerialFilter] = Nil)(using
      F: Async[F]
  ): F[Option[String]] =
    WebSerialBackend.available match {
      case Some(serial) => WebSerialBackend.request[F](serial, filters)
      case None         =>
        F.raiseError(
          new UnsupportedOperationException(
            "this page has no Web Serial (navigator.serial)"
          )
        )
    }
}

private[serial4s] object SerialPlatform {

  enum Found {
    case Node(portClass: js.Dynamic)
    case Web(serial: js.Dynamic)
  }

  /** Which backend this program gets: on Node.js node-serialport, which must
    * load; elsewhere Web Serial, which must be there.
    */
  def choose(
      onNode: Boolean,
      serialport: => Either[String, js.Dynamic],
      webSerial: => Option[js.Dynamic]
  ): Either[String, Found] =
    if (onNode)
      serialport.flatMap(module =>
        if (js.isUndefined(module.SerialPort))
          Left("the serialport package has no SerialPort export")
        else Right(Found.Node(module.SerialPort))
      )
    else
      webSerial
        .map(Found.Web(_))
        .toRight(
          "serial4s on Scala.js needs Node.js with the serialport package, or a browser with Web Serial (navigator.serial)"
        )
}
