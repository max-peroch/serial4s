package serial4s

import serial4s.backend.Backend
import serial4s.discovery.{PortEvent, PortWatcher}
import serial4s.errors.{ListError, OpenError, SerialException}
import serial4s.port.{ManagedPort, SerialPort}
import serial4s.settings.{PollInterval, SerialSettings}
import cats.effect.{Async, Resource}

import fs2.Stream

/** The serial ports of this machine.
  *
  * Make one with [[Serial.make]]: it finds the way to the ports once, and a
  * `Serial` that exists is one that can work here. On the JVM that needs
  * `--enable-native-access=ALL-UNNAMED`, and on Scala.js the `serialport`
  * package: see the README.
  */
trait Serial[F[_]] {

  /** Opens `path` and releases it when the `Resource` closes: the port is
    * locked exclusively while open, so another process (or another `open`) gets
    * `OpenError.PortBusy`.
    *
    * What the caller can act on comes back as the `Left`, and then there is
    * nothing to release.
    */
  def open(
      path: String,
      settings: SerialSettings = SerialSettings()
  ): Resource[F, Either[OpenError, SerialPort[F]]]

  /** [[open]] as a stream of one port, released when the stream ends. A port
    * that cannot be opened fails the stream with `SerialException.Open`: use
    * [[open]] to get that error as a value instead.
    */
  def openStream(
      path: String,
      settings: SerialSettings = SerialSettings()
  ): Stream[F, SerialPort[F]]

  /** The serial devices of this machine, as paths to give to [[open]], in
    * order.
    *
    * It lists the names in the device directory and never opens a device. A
    * Bluetooth pairing or a phone shows up here even if nothing is plugged in:
    * being listed does not mean it answers.
    */
  def list: F[Either[ListError, List[String]]]

  /** The ports that appear and disappear, looked for every `every`. What is
    * there when the stream starts is the baseline and is not reported. A
    * listing that fails fails the stream with `SerialException.Listing`.
    */
  def watch(every: PollInterval = PollInterval.OneSecond): Stream[F, PortEvent]
}

/** [[Serial.make]] comes from the platform: the C library or `kernel32` through
  * FFM on the JVM and linked in on Scala Native, and node-serialport on
  * Scala.js.
  */
object Serial extends SerialPlatform {

  private[serial4s] final class Live[F[_]](backend: Backend[F])(using
      F: Async[F]
  ) extends Serial[F] {

    def open(
        path: String,
        settings: SerialSettings
    ): Resource[F, Either[OpenError, SerialPort[F]]] =
      ManagedPort.open[F](backend, path, settings)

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

    def list: F[Either[ListError, List[String]]] = backend.list

    def watch(every: PollInterval): Stream[F, PortEvent] =
      PortWatcher.events(list, every)
  }
}
