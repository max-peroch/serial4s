package serial4s.web

import cats.effect.IO
import fs2.Chunk
import munit.CatsEffectSuite
import serial4s.{Serial, SerialPlatform}
import serial4s.errors.{OpenError, ReadError, SystemError, WriteError}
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

/** The Web Serial backend over [[FakeWebSerial]]. */
final class WebSerialBackendSuite extends CatsEffectSuite {

  private val name = "usb:2341:0043"

  private def setup(
      ports: FakeWebSerial.Port*
  ): (FakeWebSerial, Serial[IO]) = {
    val fake = new FakeWebSerial
    ports.foreach(fake.granted.push(_))
    (fake, Serial.fromWebSerial[IO](fake))
  }

  private def opened[A](serial: Serial[IO], path: String = name)(
      use: SerialPort[IO] => IO[A]
  ): IO[A] =
    serial.open(path).use {
      case Right(port) => use(port)
      case Left(error) => IO.raiseError(new AssertionError(s"open: $error"))
    }

  /** Reads until `n` bytes have come, failing after 2 s. */
  private def readBytes(port: SerialPort[IO], n: Int): IO[String] =
    port.reads
      .take(n.toLong)
      .compile
      .toList
      .timeout(2.seconds)
      .map(bytes => new String(bytes.toArray))

  private def bytes(text: String): Chunk[Byte] = Chunk.array(text.getBytes)

  test("ports are named from what getInfo says, numbered when the same") {
    import WebSerialNames.Info
    assertEquals(
      WebSerialNames.all(
        List(
          Info(Some(0x2341), Some(0x43), None),
          Info(None, None, Some("00001101-0000-1000-8000-00805f9b34fb")),
          Info(Some(0x2341), Some(0x43), None),
          Info(None, None, None),
          Info(Some(0x0403), None, None),
          Info(Some(0x2341), Some(0x43), None)
        )
      ),
      List(
        "usb:2341:0043",
        "bluetooth:00001101-0000-1000-8000-00805f9b34fb",
        "usb:2341:0043#2",
        "serial",
        "usb:0403:????",
        "usb:2341:0043#3"
      )
    )
  }

  test("the granted ports are listed by name, in order") {
    val (_, serial) = setup(
      new FakeWebSerial.Port(Some(0x2341), Some(0x43)),
      new FakeWebSerial.Port(None, None),
      new FakeWebSerial.Port(Some(0x2341), Some(0x43))
    )
    serial.list.assertEquals(
      Right(List("serial", "usb:2341:0043", "usb:2341:0043#2"))
    )
  }

  test("what is written is read back, through the port's streams") {
    val (_, serial) = setup(new FakeWebSerial.Port())
    opened(serial)(port => port.write(bytes("hello")) *> readBytes(port, 5))
      .assertEquals("hello")
  }

  test("a read that is cancelled loses no byte") {
    val device      = new FakeWebSerial.Port(echo = false)
    val (_, serial) = setup(device)
    opened(serial) { port =>
      for {
        timedOut <- port.read.timeout(50.millis).attempt
        _        <- IO(device.receive("abc".getBytes))
        read     <- readBytes(port, 3)
      } yield (timedOut.isLeft, read)
    }.assertEquals((true, "abc"))
  }

  test(
    "a read that waits at release is Closed, and the port is closed and free"
  ) {
    val device      = new FakeWebSerial.Port(echo = false)
    val (_, serial) = setup(device)
    for {
      reading <- serial.open(name).use {
        case Right(port) => port.read.start.flatTap(_ => IO.sleep(50.millis))
        case Left(error) => IO.raiseError(new AssertionError(s"$error"))
      }
      read  <- reading.joinWithNever.timeout(2.seconds)
      again <- serial.open(name).use(r => IO.pure(r.isRight))
    } yield {
      assertEquals(read, Left(ReadError.Closed))
      assertEquals(device.closeCalls, 2)
      assertEquals(device.state, "closed")
      assert(again, "expected the port to open again")
    }
  }

  test("a second open by this page is PortBusy") {
    val (_, serial) = setup(new FakeWebSerial.Port())
    opened(serial)(_ => serial.open(name).use(r => IO.pure(r.map(_ => ()))))
      .assertEquals(Left(OpenError.PortBusy(name)))
  }

  test("a name that is not granted is NoSuchPort") {
    val (_, serial) = setup(new FakeWebSerial.Port())
    serial
      .open("usb:0000:0000")
      .use(r => IO.pure(r.map(_ => ())))
      .assertEquals(Left(OpenError.NoSuchPort("usb:0000:0000")))
  }

  test("settings Web Serial lacks are InvalidSettings, and nothing is opened") {
    val device      = new FakeWebSerial.Port()
    val (_, serial) = setup(device)
    val software    = SerialSettings(flowControl = FlowControl.Software)
    val sixBits     = SerialSettings(charSize = CharSize.Six)
    for {
      a <- serial.open(name, software).use(r => IO.pure(r.map(_ => ())))
      b <- serial.open(name, sixBits).use(r => IO.pure(r.map(_ => ())))
    } yield {
      assertEquals(
        a,
        Left(
          OpenError.InvalidSettings(
            name,
            SystemError.JavaScript(
              "NotSupportedError",
              "Web Serial has no software flow control"
            )
          )
        )
      )
      assertEquals(
        b,
        Left(
          OpenError.InvalidSettings(
            name,
            SystemError.JavaScript(
              "NotSupportedError",
              "Web Serial has 7 or 8 data bits, not 6"
            )
          )
        )
      )
      assertEquals(device.openCalls, 0)
    }
  }

  test("a port the system cannot open is Io, with the browser's error") {
    val device = new FakeWebSerial.Port()
    device.failOpen = true
    val (_, serial) = setup(device)
    serial
      .open(name)
      .use(r => IO.pure(r.map(_ => ())))
      .assertEquals(
        Left(
          OpenError.Io(
            name,
            SystemError
              .JavaScript("NetworkError", "Failed to open serial port.")
          )
        )
      )
  }

  test(
    "a port that goes away is Disconnected for a read and a write, and still closes"
  ) {
    val device      = new FakeWebSerial.Port(echo = false)
    val (_, serial) = setup(device)
    opened(serial) { port =>
      for {
        _       <- port.write(bytes("a")) // the writer exists before the unplug
        reading <- port.read.start
        _       <- IO.sleep(50.millis)
        _       <- IO(device.unplug())
        read    <- reading.joinWithNever.timeout(2.seconds)
        written <- port.write(bytes("b"))
      } yield (read, written)
    }.map { case (read, written) =>
      assertEquals(read, Left(ReadError.Disconnected))
      assertEquals(written, Left(WriteError.Disconnected))
      assertEquals(device.state, "closed")
    }
  }

  test("a break fails one read, and the next read uses a new stream") {
    val device      = new FakeWebSerial.Port(echo = false)
    val (_, serial) = setup(device)
    opened(serial) { port =>
      for {
        reading <- port.read.start
        _       <- IO.sleep(50.millis)
        _       <- IO(device.break())
        broken  <- reading.joinWithNever.timeout(2.seconds)
        _       <- IO(device.receive("ok".getBytes))
        after   <- readBytes(port, 2)
      } yield (broken, after)
    }.assertEquals(
      (
        Left(
          ReadError.Io(SystemError.JavaScript("BreakError", "Break received"))
        ),
        "ok"
      )
    )
  }

  test("the settings become Web Serial's SerialOptions") {
    val settings = SerialSettings(
      BaudRate(57600).fold(e => fail(s"$e"), identity),
      CharSize.Seven,
      Parity.Even,
      StopBits.Two,
      FlowControl.Hardware
    )
    val options = WebSerialBackend
      .options(settings)
      .fold(reason => fail(reason), identity)
      .asInstanceOf[js.Dynamic]
    assertEquals(options.baudRate.asInstanceOf[Int], 57600)
    assertEquals(options.dataBits.asInstanceOf[Int], 7)
    assertEquals(options.stopBits.asInstanceOf[Int], 2)
    assertEquals(options.parity.asInstanceOf[String], "even")
    assertEquals(options.flowControl.asInstanceOf[String], "hardware")
    assertEquals(options.bufferSize.asInstanceOf[Int], 4096)
  }

  test("the chooser gives the granted port's name, or None if closed") {
    val first  = new FakeWebSerial.Port(Some(0x2341), Some(0x43))
    val second = new FakeWebSerial.Port(Some(0x2341), Some(0x43))
    val fake   = new FakeWebSerial
    fake.granted.push(first)
    val serial = fake.asInstanceOf[js.Dynamic]
    for {
      cancelled <- WebSerialBackend.request[IO](serial, Nil)
      _         <- IO { fake.nextChoice = Some(second) }
      chosen    <- WebSerialBackend.request[IO](
        serial,
        List(WebSerialFilter(0x2341))
      )
    } yield {
      assertEquals(cancelled, None)
      assertEquals(chosen, Some("usb:2341:0043#2"))
    }
  }

  test("Node.js gets node-serialport, a browser gets Web Serial") {
    val module   = js.Dynamic.literal(SerialPort = js.Dynamic.literal())
    val web      = js.Dynamic.literal()
    val chosen   = SerialPlatform.choose(true, Right(module), Some(web))
    val noModule = SerialPlatform.choose(true, Left("cannot load"), Some(web))
    val browser  = SerialPlatform.choose(false, Left("unused"), Some(web))
    val neither  = SerialPlatform.choose(false, Left("unused"), None)
    assert(chosen.exists(_.isInstanceOf[SerialPlatform.Found.Node]), chosen)
    assertEquals(noModule.map(_ => ()), Left("cannot load"))
    assert(browser.exists(_.isInstanceOf[SerialPlatform.Found.Web]), browser)
    assert(neither.left.exists(_.contains("Web Serial")), neither)
  }
}
