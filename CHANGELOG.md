# Changelog

## [Unreleased]

### Added

- **`serial4s-otel4s`**: `OtelSerial(serial, tracer, meter)` reports a `Serial` to OpenTelemetry
  through otel4s, on the JVM, Scala Native and Scala.js. Spans for `open`, `list` and `write`;
  metrics for duration, failures, bytes, open ports and port events. The bytes are never recorded.
  Its tests run on the JVM only (they read the spans through the OpenTelemetry Java testkit).

## [0.3.0] - 2026-12-05

serial4s for Scala Native and Scala.js.

### Added

- **Scala Native and Scala.js builds.** The artifact is cross-built (`%%%`).
  - Scala Native: the same backends as the JVM (POSIX on macOS and Linux, `kernel32` on Windows),
    through `extern` calls. The calls that wait are `@blocking`, so a garbage collection never
    waits for a `select`.
  - Scala.js on Node.js: over node-serialport 13 (`Serial.make`, or `Serial.fromNodeSerialPort`).
  - Scala.js in a browser: over Web Serial (`Serial.make`, `Serial.requestWebSerialPort` to show
    the chooser, `Serial.fromWebSerial`, `serial4s.web.WebSerialFilter`).
- `SystemError.JavaScript(name, message)`: an error a JavaScript library reported, as text.

### Known gaps

- **Windows has not been used with a real COM port**, on the JVM or on Scala Native. Its suites
  pass on a Windows CI runner, which has no port.
- Scala Native has been run against pseudo-terminals on macOS and Linux, and on a Windows CI
  runner; never against a real serial adapter.
- Web Serial has run only against a fake that follows the specification, never in a browser.
- node-serialport has run against its mock, and against the real binding without a device (macOS,
  Linux, Windows).
- Linux aarch64 has not been run on any platform.

## [0.2.0] - 2026-12-03

The first release as serial4s.

### Changed

- **Renamed to serial4s.** The artifact is `io.github.max-peroch %% serial4s` (0.1.0 was published
  as `fs2-serial`, which stays on Maven Central and is not updated), the package is `serial4s`
  (was `fs2.serial`), and the repository is `max-peroch/serial4s`. The test environment variables
  are `SERIAL4S_TEST_PORT` and `SERIAL4S_TEST_BAUD` (were `FS2_SERIAL_...`).
- Updated fs2-io to 3.16.0 and sbt to 2.1.2.

### Known gaps

- **Windows has not been used with a real COM port.** Reads, writes, line settings and unplug are
  untested on real hardware. Which Windows errors mean "device gone" is a guess.
- Linux aarch64 has not been run. Linux needs glibc 2.42 or newer.
- No real USB serial adapter has been tried on any platform from this library's own tests.

## [0.1.0] - 2026-11-13

First release.

### Added

- `Serial.make[F]`: binds the C library once and gives a `Serial[F]` (or a `PlatformError` on an
  unsupported machine). A `Serial` that exists can work on this machine.
- `serial.open`: opens a serial port as a `Resource` (`serial.openStream` as a stream of one port), locked exclusively, giving a `SerialPort[F]`
  with `read` and `write`, a pull-based `reads` stream, a `writes` pipe and a `duplex` pipe, named
  like fs2-io's `Socket`. Reads and writes are
  cancellable, and releasing the port is safe while one is pending. A path containing a NUL is
  refused. A descriptor above 1024 works: the `select` bitmap is sized to it.
- `serial.list` and `serial.watch`: the serial devices of the machine, and a stream of
  `PortEvent.Appeared` and `PortEvent.Disappeared`, polled every `PollInterval`.
- Settings: `BaudRate`, `CharSize`, `Parity`, `StopBits`, `FlowControl`, `SerialSettings`.
- Baud rates from 50 to 4,000,000. A rate that is not standard is set through `termios` on Linux
  and through the `IOSSIOSPEED` ioctl on macOS.
- Errors scoped per operation, as values: `OpenError`, `ReadError`, `WriteError`, `ListError`.
  Streams fail with `SerialException`.
- macOS backend, tested against pseudo-terminals. The suite passes on x86_64 and, in CI, on Apple Silicon.
- Linux backend (x86_64 and aarch64, glibc 2.42 or newer). The whole test suite passes on x86_64
  with glibc 2.42 (Ubuntu 25.10, in Docker), against pseudo-terminals. aarch64 is untested.
- `docker/Dockerfile` and `docker/test-linux.sh`: run the whole test suite on Linux (glibc 2.42) in
  Docker.

- The backend seam: `Backend` and `Device` separate what every operating system shares (one read and
  one write at a time, closing, streams) from how it waits. Errors carry a `SystemError`, `Posix` or
  `Windows`. `Serial.make` reports an unsupported system as a `PlatformError`.
- Windows backend (amd64 and aarch64): overlapped I/O through `kernel32` over FFM, `\\.\COMn` paths,
  exclusive open (a second open is `PortBusy`), listing with `QueryDosDeviceW`. It is tested against
  a fake `Win32`, and the whole suite passes on GitHub's Windows runner, which has no COM port.
  On that runner the real `kernel32` calls are checked too: it loads and binds, lists devices,
  reports a missing port as `NoSuchPort`, and makes and signals events.
  Struct layouts come from the mingw-w64 headers, not from a probe. Mark/space parity and 1.5 stop
  bits are unsupported.
- Continuous integration on Linux (glibc 2.42, in Docker), macOS and Windows, and publishing to
  Maven Central from a version tag.

### Known gaps

- **Windows has not been used with a real COM port.** Reads, writes, line settings and unplug are
  untested on real hardware. Which Windows errors mean "device gone" is a guess.
- Linux aarch64 has not been run. Linux needs glibc 2.42 or newer.
- The macOS custom-baud-rate ioctl (`IOSSIOSPEED`) has only met a pseudo-terminal, which refuses it.
  No real USB serial adapter has been tried on any platform.
- A Linux pseudo-terminal forces 8 data bits and no parity, so those settings are not checked there.

### Notes

- Needs JDK 22 or newer and `--enable-native-access=ALL-UNNAMED`.
- No C code, no JNI, no Akka: the C library is called through the Java Foreign Function and
  Memory API.

[Unreleased]: https://github.com/max-peroch/serial4s/compare/v0.3.0...HEAD
[0.3.0]: https://github.com/max-peroch/serial4s/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/max-peroch/serial4s/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/max-peroch/serial4s/releases/tag/v0.1.0
