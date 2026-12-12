# serial4s

A serial port library for Scala 3, on cats-effect and fs2, for the JVM, Scala Native and Scala.js.
It talks to the operating system directly: through the Java Foreign Function & Memory API on the
JVM, and through C calls linked into the binary on Scala Native. No C code to build, no JNI, no
Akka, and no jSerialComm. On Scala.js it runs over node-serialport on Node.js, and over Web Serial
in a browser.

| Platform | macOS | Linux | Windows |
|---|---|---|---|
| JVM (FFM) | tested | tested in Docker | CI only |
| Scala Native | tested | tested in Docker | CI only |
| Scala.js on Node.js (node-serialport) | tested | tested in Docker | CI only |
| Scala.js in a browser (Web Serial) | tested against a fake only | | |

"Tested" means the suite passes against pseudo-terminals; no row has been used with real hardware
from this library's own tests. "CI only" means the code is there and the CI job runs the suite on
that system, with no serial port attached.

**Status: early.** macOS (x86_64) is supported and tested. Linux (x86_64 and aarch64) needs
**glibc 2.42 or newer**: that release made `speed_t` the rate itself, and an older glibc or musl
refuses it. Linux passes the whole test suite on x86_64 with glibc 2.42 (Ubuntu 25.10, in Docker),
against pseudo-terminals; **aarch64 and real hardware are untested**. What exists:

- The setting and error types: `BaudRate`, `CharSize`, `Parity`, `StopBits`, `FlowControl`,
  `SerialSettings`, and the scoped errors `OpenError`, `ReadError`, `WriteError`, `ListError`.
- Baud rates from 50 to 4,000,000. A standard rate (50 to 230400) works everywhere. Any other rate
  is set through `termios` on Linux, and through the `IOSSIOSPEED` ioctl on macOS, which only a
  driver that implements it accepts (a USB serial adapter does; a pseudo-terminal answers `ENOTTY`).
  A device that refuses a rate fails the open with `OpenError.InvalidSettings`.
- `Serial.make[F]`: binds the C library once and gives a `Serial[F]`, or a `PlatformError` if this
  machine is not supported. A `Serial` that exists can work here.
- `serial.open`: a `Resource` that opens a port, locked exclusively (or `serial.openStream`: the
  same as a stream of one port, released when the stream ends), and gives a
  `SerialPort[F]` with `read` and `write`, a pull-based `reads` stream, a `writes` pipe and a `duplex`
  pipe (the same names as fs2-io's `Socket`). Cancelling a read or a write is prompt, and releasing the port is safe while one is
  pending. Works in a process with many open files (a descriptor above 1024 is fine). Tested
  against pseudo-terminals, not real hardware.
- `serial.list`: the serial devices of the machine (`/dev/cu.*` and `/dev/tty.*` on macOS; `ttyS`, `ttyUSB`, `ttyACM`, `ttyAMA` and `rfcomm` on Linux),
  by name only: it never opens a device, so a Bluetooth pairing is listed even when nothing
  answers.
- `serial.watch`: a `Stream` of `PortEvent.Appeared` and `Disappeared`, from polling the
  device directory every `PollInterval` (at least 10 ms). What is there at the start is the
  baseline and is not reported.

Not there yet: a run on aarch64 Linux and on real hardware. The macOS custom-rate ioctl has only
been exercised against a pseudo-terminal, which refuses it. A Linux pseudo-terminal forces 8 data
bits and no parity, so those two settings are not checked on a pty there.

## Planned

- Running the tests on aarch64 Linux and on a real serial adapter.
- Running the Web Serial backend in a real browser, and Scala Native on Linux and Windows outside CI.
- Using the Windows backend with a real COM port. It is written (overlapped I/O through `kernel32`),
  tested against a fake, and the suite passes on a Windows CI runner, which has no port. The opt-in
  `WindowsPortSuite` is the first check against hardware. See `AGENTS.md`.

## Installing

Version 0.3.0 is on Maven Central for the JVM, Scala Native and Scala.js (0.1.0 was published as
`fs2-serial`, package `fs2.serial`, and is not updated):

```scala
libraryDependencies += "io.github.max-peroch" %% "serial4s" % "0.3.0"  // JVM
libraryDependencies += "io.github.max-peroch" %%% "serial4s" % "0.3.0" // a cross project
```

It is an early release: see the known gaps in `CHANGELOG.md`.

The JVM needs `--enable-native-access=ALL-UNNAMED` (see Requirements).

## Using it

```scala
import cats.effect.IO
import serial4s.Serial
import serial4s.settings.SerialSettings

Serial.make[IO].flatMap {
  case Left(error)   => IO.println(s"not supported here: $error")
  case Right(serial) =>
    serial.open("/dev/cu.usbmodem1", SerialSettings()).use {
      case Right(port) => port.reads.take(10).compile.toList.flatMap(IO.println)
      case Left(error) => IO.println(s"cannot open: $error")
    }
}
```

The public types are in `serial4s` (`Serial`), `serial4s.port` (`SerialPort`),
`serial4s.settings` (what you choose), `serial4s.errors` (what can go wrong) and
`serial4s.discovery` (`PortEvent`).

## Observability

`serial4s-otel4s` (not released yet) wraps a `Serial` with [otel4s](https://typelevel.org/otel4s/),
for the JVM, Scala Native and Scala.js:

```scala
import serial4s.otel4s.OtelSerial

Serial.make[IO].flatMap {
  case Left(error)   => IO.println(s"not supported here: $error")
  case Right(serial) =>
    OtelSerial(serial, tracer, meter).flatMap(_.open("/dev/cu.usbmodem1").use(...))
}
```

- **Spans:** `serial4s.open`, `serial4s.list` and `serial4s.write`, children of the current span.
  An error returned as a value fails the span, with the case as `error.type`. A read has no span: it
  waits for the device, so a port that listens all day would be one span that lasts all day.
- **Metrics:** `serial4s.operation.duration` (ms), `serial4s.operation.failures`,
  `serial4s.io.bytes` (by direction), `serial4s.ports.open` and `serial4s.port.events` (from `watch`).
- **Privacy:** the bytes are never recorded, only their count. The port's path and its line
  settings are attributes of the spans, never of the metrics, so a port that comes back under a new
  name does not multiply the series.

## Testing

`sbt testFull` runs the JVM, Scala Native and Scala.js suites. Scala Native needs clang, and the
Scala.js suites need Node.js and node-serialport: run `npm ci --ignore-scripts` first (its binding
ships prebuilt; no install script is needed).

`docker/test-linux.sh` runs the whole suite on Linux with glibc 2.42, in Docker: it needs a running
Docker daemon, and the first run pulls `ubuntu:25.10` and downloads the dependencies. The script
says how to remove what it creates.

## Requirements

### JVM

JDK 22 or newer. The library calls native code, so the JVM has to be told it may:

```
--enable-native-access=ALL-UNNAMED
```

Without it, JDK 25 prints a warning on the first native call, and a later JDK is expected to
refuse. For an executable jar, the manifest attribute `Enable-Native-Access: ALL-UNNAMED`
does the same.

### Scala Native

Scala Native 0.5, 64-bit only. Linking needs clang (16 or newer is what Scala Native asks for). On
Linux the same glibc 2.42 requirement holds. The binary is linked for one system: a macOS binary
has no Windows calls in it, and the other way round.

### Scala.js

**Node.js.** The program depends on node-serialport itself (`npm install serialport`, 13 or
newer); serial4s finds it at run time from the working directory, and Node 20.16, 22.3 or newer.
On Linux, node-serialport lists ports with `udevadm` (the `udev` package).
A program that cannot load it that way (an ES module bundle) passes the class in:
`Serial.fromNodeSerialPort[IO](SerialPort)`. Bytes a cancelled `write` handed over still go out:
node-serialport cannot take them back.

**Browser.** Web Serial (`navigator.serial`): Chromium browsers. A page sees only the ports the
user granted it, so ask first, in answer to a click:

```scala
import cats.effect.IO
import fs2.Chunk
import serial4s.Serial

def onClick: IO[Unit] =
  Serial.make[IO].flatMap {
    case Left(error)   => IO.println(s"no serial port here: $error")
    case Right(serial) =>
      Serial.requestWebSerialPort[IO]().flatMap {
        case None       => IO.println("no port chosen")
        case Some(name) => // like "usb:2341:0043"
          serial.open(name).use {
            case Right(port) => port.write(Chunk.array("AT\r".getBytes)).void
            case Left(error) => IO.println(s"cannot open $name: $error")
          }
      }
  }
```

Web Serial has no 5 or 6 data bits and no software flow control (`OpenError.InvalidSettings`), and
cannot tell "another program has the port" from other failures (`OpenError.Io` with the browser's
`NetworkError`). A port has no path: `list` names the granted ports `usb:<vendor>:<product>`,
`bluetooth:<uuid>` or `serial`, numbered `#2`, `#3` when the same.

## Inspiration

This project would not exist without two libraries it learned from:

- [akka-serial](https://github.com/jodersky/akka-serial) by Jakob Odersky: the design of a
  non-blocking port read with `select` and a self-pipe to cancel it, a reused off-heap
  buffer, an exclusive lock on open, and watching for ports that appear.
- [jSerialComm](https://github.com/Fazecast/jSerialComm) by Fazecast: the API this library
  sets out to replace, and the reference for what a serial library has to cover on every
  platform.

The code here is written from scratch. It does not copy theirs.

## License

Apache License 2.0. See [LICENSE](LICENSE).
