package serial4s.node

import cats.effect.IO
import fs2.{Chunk, Stream}
import munit.CatsEffectSuite
import serial4s.Serial
import serial4s.errors.{OpenError, ReadError, WriteError}
import serial4s.port.SerialPort
import serial4s.settings.{
  BaudRate,
  CharSize,
  FlowControl,
  Parity,
  SerialSettings,
  StopBits
}

import scala.concurrent.duration.*
import scala.scalajs.js

/** The node-serialport backend over `SerialPortMock`: the real stream class
  * over node-serialport's mock binding. A mock port with `echo` reads back what
  * is written to it.
  */
final class NodeBackendSuite extends CatsEffectSuite {

  override def beforeEach(context: BeforeEach): Unit = {
    NodeSerialPort.mock.reset()
    ()
  }

  private val serial: Serial[IO] =
    Serial.fromNodeSerialPort[IO](NodeSerialPort.mockClass)

  private def createPort(path: String, echo: Boolean = true): IO[Unit] =
    IO(
      NodeSerialPort.mock.createPort(path, js.Dynamic.literal(echo = echo))
    ).void

  private def opened[A](path: String)(use: SerialPort[IO] => IO[A]): IO[A] =
    serial.open(path).use {
      case Right(port) => use(port)
      case Left(error) => IO.raiseError(new AssertionError(s"open: $error"))
    }

  /** Reads until `n` bytes have come, failing after 2 s. */
  private def readBytes(port: SerialPort[IO], n: Int): IO[List[Byte]] =
    port.reads.take(n.toLong).compile.toList.timeout(2.seconds)

  private def bytes(text: String): Chunk[Byte] = Chunk.array(text.getBytes)

  test("what is written is read back, through the stream and the binding") {
    createPort("/dev/echo") *>
      opened("/dev/echo") { port =>
        port.write(bytes("hello")) *> readBytes(port, 5)
      }.map(read => assertEquals(new String(read.toArray), "hello"))
  }

  test("reads and writes run together through duplex") {
    createPort("/dev/echo") *>
      opened("/dev/echo") { port =>
        Stream
          .emits("ping-pong".getBytes.toList)
          .through(port.duplex)
          .take(9)
          .compile
          .toList
      }.map(read => assertEquals(new String(read.toArray), "ping-pong"))
  }

  test("a read that is cancelled loses no byte") {
    createPort("/dev/echo") *>
      opened("/dev/echo") { port =>
        for {
          timedOut <- port.read.timeout(50.millis).attempt
          _        <- port.write(bytes("abc"))
          read     <- readBytes(port, 3)
        } yield (timedOut.isLeft, read)
      }.map { case (timedOut, read) =>
        assert(timedOut, "the first read should have waited")
        assertEquals(new String(read.toArray), "abc")
      }
  }

  test("a read that waits when the port is released finishes with Closed") {
    createPort("/dev/quiet", echo = false) *>
      serial
        .open("/dev/quiet")
        .use {
          case Right(port) => port.read.start.flatTap(_ => IO.sleep(50.millis))
          case Left(error) => IO.raiseError(new AssertionError(s"$error"))
        }
        .flatMap(_.joinWithNever)
        .timeout(2.seconds)
        .assertEquals(Left(ReadError.Closed))
  }

  test("a port that was never created is NoSuchPort") {
    serial
      .open("/dev/nothing")
      .use(result => IO.pure(result.map(_ => ())))
      .assertEquals(Left(OpenError.NoSuchPort("/dev/nothing")))
  }

  test("a path with a NUL is NoSuchPort, and nothing is opened") {
    serial
      .open("/dev/a\u0000b")
      .use(result => IO.pure(result.map(_ => ())))
      .assertEquals(Left(OpenError.NoSuchPort("/dev/a\u0000b")))
  }

  test("a second open is PortBusy, and the port is free again once released") {
    createPort("/dev/echo") *>
      (for {
        second <- opened("/dev/echo")(_ =>
          serial.open("/dev/echo").use(r => IO.pure(r.map(_ => ())))
        )
        third <- serial.open("/dev/echo").use(r => IO.pure(r.isRight))
      } yield (second, third)).map { case (second, third) =>
        assertEquals(second, Left(OpenError.PortBusy("/dev/echo")))
        assert(third, "expected the port to be free again")
      }
  }

  test("the ports are listed by path, in order") {
    (createPort("/dev/b") *> createPort("/dev/a") *> serial.list)
      .assertEquals(Right(List("/dev/a", "/dev/b")))
  }

  test("the settings become node-serialport's open options") {
    val settings = SerialSettings(
      BaudRate(57600).fold(e => fail(s"$e"), identity),
      CharSize.Seven,
      Parity.Odd,
      StopBits.Two,
      FlowControl.Hardware
    )
    val options =
      NodeBackend.options("/dev/x", settings).asInstanceOf[js.Dynamic]
    assertEquals(options.path.asInstanceOf[String], "/dev/x")
    assertEquals(options.baudRate.asInstanceOf[Int], 57600)
    assertEquals(options.dataBits.asInstanceOf[Int], 7)
    assertEquals(options.parity.asInstanceOf[String], "odd")
    assertEquals(options.stopBits.asInstanceOf[Int], 2)
    assertEquals(options.rtscts.asInstanceOf[Boolean], true)
    assertEquals(options.xon.asInstanceOf[Boolean], false)
    assertEquals(options.lock.asInstanceOf[Boolean], true)
    assertEquals(options.autoOpen.asInstanceOf[Boolean], false)
    val software = NodeBackend
      .options("/dev/x", SerialSettings(flowControl = FlowControl.Software))
      .asInstanceOf[js.Dynamic]
    assertEquals(software.xon.asInstanceOf[Boolean], true)
    assertEquals(software.xoff.asInstanceOf[Boolean], true)
    assertEquals(software.rtscts.asInstanceOf[Boolean], false)
  }

  test("a port that goes away is Disconnected, for a read and a write") {
    val binding = new ScriptedBinding
    val serial  = Serial.fromNodeSerialPort[IO](binding.portClass)
    serial.open("/dev/usb").use {
      case Left(error) => IO.raiseError(new AssertionError(s"$error"))
      case Right(port) =>
        for {
          reading <- port.read.start
          _       <- IO.sleep(50.millis)
          _       <- IO(binding.unplug())
          read    <- reading.joinWithNever.timeout(2.seconds)
          written <- port.write(bytes("x"))
        } yield {
          assertEquals(read, Left(ReadError.Disconnected))
          assertEquals(written, Left(WriteError.Disconnected))
        }
    }
  }
}
