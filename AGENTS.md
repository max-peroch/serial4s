# AGENTS.md

serial4s is a serial port library for Scala 3, on cats-effect and fs2, cross-built for the JVM,
Scala Native and Scala.js. It replaces jSerialComm and akka-serial: it talks to the operating
system directly, through the Java Foreign Function & Memory API (`java.lang.foreign`) on the JVM
and through `extern` C calls on Scala Native, with no C code to build, no JNI and no Akka. On
Scala.js it runs over node-serialport (Node.js) or Web Serial (a browser).

## Layout

`serial4s/` is an sbt `crossProject` (`CrossType.Full`): `shared/` for every platform, `jvm/`,
`native/` and `js/` for one each, and `jvm-native/` for what the JVM and Scala Native share
(picking the POSIX or Windows backend, `WindowsLib` over `Kernel32`, and the suites that run
against the real C calls). The sbt projects are `serial4sJVM`, `serial4sNative` and `serial4sJS`.
Each platform has its own `ffi` with the same class names and methods (`Syscalls`, `Libc`,
`Kernel32`), so the code above it is shared.

`serial4s-otel4s/` (`CrossType.Full`; sbt projects `serial4sOtel4sJVM`, `serial4sOtel4sNative`,
`serial4sOtel4sJS`) is `OtelSerial(serial, tracer, meter): F[Serial[F]]`, a decorator over the
public `Serial` and `SerialPort`, in the package `serial4s.otel4s`. Everything is in `shared/`; its
tests are in `jvm/` only, since they read spans through the OpenTelemetry Java testkit. They run over
a fake `Backend` and `Device`, no port. Metric attributes stay few and fixed (operation, result,
`error.type`, direction): the path goes on spans only. Never record bytes. It has no
`againstLastRelease` until the first release of the artifact: add it then.

The style rules are in [`.claude/rules/`](.claude/rules): follow them. They are written
with concrete `IO`, but the library API is generic in `F[_]` (tagless final): read `IO` in
a rule as `F`. Ask for the weakest typeclass that does the job (`Sync`, `Async` where
a callback or `poll` needs it, `Concurrent` for a `Stream`); NEVER mention `IO` in `main`.
Tests use `IO` through `CatsEffectSuite`. `/scala-audit` reviews code against the rules.

## What this project is about

Explicit intent, pure functional programming, and type safety. The code says what it means
in its types, and a mistake is a compile error, not a run-time surprise.

- **Explicit intent.** A value never carries a meaning that only a comment explains. No
  sentinel (`0` for end of file, `None` for "wait for ever", `Right(())` for "try again"),
  no `String` for a kind of thing (an errno, a direction), no `Boolean` mode. Name it:
  `ReadOutcome.EndOfFile`, `WaitLimit.Unlimited`, `Wakeup.Retry`, `ErrnoName.EAGAIN`.
- **Pure functional.** An effect is a value of `F` that does nothing until run. Nothing
  runs at object initialisation or in a plain method that returns `Unit`. The impure code is
  the edge in front of the system (`ffi/Syscalls` and `ffi/Kernel32` on the JVM and Scala
  Native, the JavaScript calls in `node` and `web`), and it is reached only through `F`
  (`Posix[F]`, `Win32[F]`, `Device[F]`). Lifecycles are `Resource`s, released in reverse
  order of acquisition, never a hand-written `close`. Tests do not mutate: use `Ref`.
- **fs2 first.** The streaming API is shaped like fs2-io's `Socket` (`read` and `write` are the
  effects; `reads`, `writes` and `duplex` are the stream and the pipes), and built from fs2:
  `concurrently` in `duplex`, `unchunks` in `reads`, `awakeEvery` and `evalMapAccumulate` in the
  watcher, `Files.forAsync` for listing. Reach for an fs2 or fs2-io construct before writing a loop.
  Two places fs2 does not fit, on purpose: the native wait that must be cancelled promptly (a blocking
  `select` needs a fiber and a wake), and errors as values (fs2's error channel is a `Throwable`, so
  the streams raise `SerialException` while `read` and `write` return the scoped error).
- **The shared layer owns the invariants.** `ManagedPort` keeps the fact that no call reaches the
  device once the port is being released, so a backend cannot get it wrong (a Windows `HANDLE` number
  is reused by the next file the process opens). A rule every backend must obey belongs in the shared
  layer, with a test over a fake `Device`, not in each backend's documentation.
- **Type safety.** Closed sets are `enum`s, so a match is checked and a misspelling does
  not compile. A value that must satisfy a rule is an opaque type with a smart constructor.

## Packages

Each package has one job. A package depends only on those listed after its arrow, never the
other way round (checked from the imports; there is no cycle).

```
serial4s            Serial[F], Serial.make      composition root: made once, it picks the backend
  -> settings, errors, port, backend, discovery, platform, ffi
serial4s.settings   BaudRate, CharSize, Parity, StopBits, FlowControl, SerialSettings,
                      SettingError, PollInterval   what a caller chooses: valid values only
serial4s.errors     OpenError, ReadError, WriteError, ListError, PlatformError, SerialException,
                      SystemError (Posix | Windows), Errno, ErrnoName, WindowsError, WindowsErrorName
                                                   what can go wrong, as values
serial4s.port       SerialPort, ManagedPort      what every OS shares: one read and one write
  -> backend, errors, settings                     at a time, closing, streams
serial4s.backend    Backend[F], Device[F]        the seam to an operating system
  -> errors, settings
serial4s.backend.posix  PosixBackend, PosixDevice, PortOpener, IoErrors
  -> posix, discovery, platform, backend, errors, settings   macOS and Linux: select, wake pipe
serial4s.backend.windows  WindowsBackend, WindowsDevice, WindowsOpener, WindowsIoErrors
  -> win32, backend, errors, settings   Windows: overlapped I/O, wake event
serial4s.win32      Win32[F], Operation[F], Dcb, CommTimeouts, WindowsErrors   the Windows calls as an algebra, plus pure data
  -> errors, settings
serial4s.discovery  PortEvent, PortLister, PortWatcher      finding ports
  -> platform, errors, settings
serial4s.posix      Posix[F], IoBuffer[F], Fd, Selection, WaitLimit, ReadOutcome   the POSIX calls as an algebra
  -> errors, settings
serial4s.ffi        Libc, Syscalls, Kernel32, WindowsLib, TermiosCodec   the only code that calls
  -> posix, win32, platform, errors, settings      into C (FFM on the JVM, `extern` on Native);
                                                   TermiosCodec is the shared, pure arithmetic
serial4s.node       NodeBackend, NodeDevice, NodeErrors, NodeModules   Scala.js on Node.js:
  -> interop, backend, errors, settings            node-serialport, found at run time
serial4s.web        WebSerialBackend, WebSerialDevice, WebSerialNames, WebSerialFilter
  -> interop, backend, errors, settings            Scala.js in a browser: Web Serial
serial4s.interop    JsBytes, JsErrors, JsPromises  typed arrays, errors and promises (Scala.js)
serial4s.platform   Platform, MacOs, Linux, Os, Host, Width, NonStandardRates, NativeUnavailable
                                                   per-OS data: no code
  -> errors, settings
```

Test helpers are in `serial4s.testing`. A test sits in the package of what it tests.

**`java.lang.foreign` and `scala.scalanative.unsafe` live only in `ffi`** (the tests'
`PseudoTerminal` helpers aside), and `scala.scalajs.js` only in `node`, `web`, `interop` and the JS
`SerialPlatform`. `Posix`
hands out an `IoBuffer[F]` instead of a pointer, and `platform` is plain data. Keep it that way:
a new import of `java.lang.foreign` outside `ffi` is a design error.

**Known gaps.** `platform/Linux.scala` requires glibc 2.42 or newer on purpose: the project is
bleeding edge, and the older speed-code conventions are not supported. It was checked on x86_64
glibc 2.42 (Ubuntu 25.10 in Docker): a C probe confirmed every constant, and the whole suite
passes. aarch64 has not been run. On Linux, run the suite with the Docker recipe below. A Linux
pty forces 8 data bits and no parity, so `LibcSuite` expects that there. The macOS custom-rate ioctl (`IOSSIOSPEED`) has only met a
pseudo-terminal, which refuses it; it needs a USB serial adapter to be exercised.

**Running the tests on Linux.** `docker/test-linux.sh` builds `docker/Dockerfile` (`ubuntu:25.10`,
because glibc 2.42 is the oldest the Linux backend supports, and the usual JDK images are older),
runs the format checks and every test as root, then the two permission suites as a normal user
(they skip themselves as root). It mounts the project read-only and keeps the caches in Docker
volumes. The image has `gcc` for the C programs that print platform constants (rule 1); it is not
part of the build. The first run pulls the base image: never pull or run an image the maintainer
has not approved.

## Scala Native

The same backends as the JVM, through `@extern` objects (`native/.../ffi/CLib.scala`,
`WinApi.scala`). Constants and struct layouts come from `Platform`, as on the JVM. What is
particular:

- **A call that can wait is `@blocking`** (`select`, `open`, `close`, `read`, `write`,
  `WaitForMultipleObjects`, ...). Scala Native's garbage collector waits for every thread to reach
  a safepoint; a thread in an unmarked C call never does, and the process aborts after 60 s.
  `LibcSuite` has a test for it. The overlapped `ReadFile`, `WriteFile` and `CancelIoEx` are not
  marked: they return at once, and `GetLastError` must survive to the next line.
- **Link-time choices.** `LinktimeInfo.isMac` picks `select$DARWIN_EXTSN`, and
  `LinktimeInfo.isWindows` keeps the POSIX calls out of a Windows binary and `kernel32` out of the
  others. Check with `nm -u` on the test binary after a change, or generate a Windows target's
  LLVM IR with `nativeConfig ~= (_.withTargetTriple("x86_64-pc-windows-msvc"))` and grep its
  `declare` lines (then delete `target/out/native0.5`: the objects of the other target stay in the
  incremental cache and break the next link).
- C's `long` is declared as `Long` (64-bit targets only), never `CLong`, which is `Size`.
- The tests need `libraryDependencySchemes` for `test-interface` (cats-effect-testkit's scalacheck
  is built against 0.5.8): see `build.sbt`.

## Scala.js

- **Node.js.** `NodeBackend` over node-serialport's stream class, read in paused mode, so unread
  bytes stay in the stream and a cancelled read loses none. `serialport` is never imported
  statically (a browser build must link without it): `NodeModules` finds it at run time.
  node-serialport reports errors as text only: `NodeErrors` classifies the exact messages of
  `@serialport/bindings-cpp` (cite the source file when adding one).
- **Browser.** `WebSerialBackend` over `navigator.serial`. Check behaviour against the Web Serial
  specification's source (`index.bs` in WICG/serial; the rendered page needs JavaScript). One
  `reader.read()` is kept in flight across cancelled reads; a non-fatal read error drops the
  reader so the next read takes the port's new stream; release cancels the reader and releases
  both locks before `close()`.
- JavaScript has one thread: the devices keep plain `var` state that only changes inside one
  `delay` or one callback. That is the exception to rule 3 for `node` and `web`; `null` is
  allowed there too, at the JavaScript boundary only.
- Tests: `NodeBackendSuite` (node-serialport's `SerialPortMock`, plus `ScriptedBinding` for an
  unplug), `NodeRealBindingSuite` (the real binding, never a device), and `WebSerialBackendSuite`
  over `FakeWebSerial`, which follows the specification's steps. They need
  `npm ci --ignore-scripts` (`package.json` pins `serialport`; its binding ships prebuilt).

## Windows

Written, on the JVM and on Scala Native. The suite passes on a Windows CI runner (no COM port); it has never been used with a real port (`backend.windows`, `win32`, `ffi/Kernel32`, `ffi/WindowsLib`; 64-bit only). It is tested over a fake `Win32` and by the opt-in `WindowsPortSuite` (env `SERIAL4S_TEST_PORT`). The design: `Backend`/`Device` are the seam, `ManagedPort` is shared,
`SystemError.Windows` exists, and `Serial.make` dispatches on `Os`. Nothing in `posix`, `ffi` or `platform` fits Windows: it has handles, not descriptors,
and overlapped I/O, not `select`. A Windows backend is a new `backend.windows` plus its own calls
(`CreateFileW`, `Get/SetCommState`, `SetCommTimeouts`, overlapped `ReadFile`/`WriteFile`,
`WaitForMultipleObjects`, `CancelIoEx`, `PurgeComm`, `ClearCommError`, `CloseHandle`, and
`QueryDosDevice` or the `SERIALCOMM` registry key for listing), loaded from `kernel32` explicitly
(FFM's default lookup is the C runtime only). Decisions already made: `ERROR_ACCESS_DENIED` on open
means `PortBusy` (a COM port has no per-user permissions); open `\\.\COMn`, always, for ports above 9;
`WindowsErrorName` has names only and takes its numbers from `winerror.h` with the backend.

I cannot run anything on Windows: the maintainer runs the Windows tests and pastes the output. A test that opens a real COM port is opt-in (`SERIAL4S_TEST_PORT` names the port, and the test is skipped when it is absent). Tell the maintainer before it opens the port (rule 11), send only harmless commands (`AT`, `ATI`, `ATE0`, `ATE1`), and NEVER dial (`ATD`), answer (`ATA`) or store a profile (`AT&W`). What still cannot be checked: hot unplug (unless the device is USB), and two ends of a link. Struct sizes and constants (`DCB`,
`COMMTIMEOUTS`, `OVERLAPPED`) can also be printed with a `mingw-w64` probe in Docker; installing mingw
or Wine in the image needs the maintainer's approval, like any other image. Do not claim a Windows
backend works on hardware until it has run against a real COM port.

## Rules

1. **OS behaviour.** ALWAYS check termios, `select`, `fcntl` and `flock` behaviour
   against the man pages or POSIX text, and check constants and struct layouts
   against the platform headers (macOS and Linux differ), and JavaScript APIs against their
   specification or the library's source: print them with a small C
   program built against the SDK, as `platform/MacOs.scala` documents. NEVER write them from
   memory, and never fix a mapping on a guess: run the call and look at the `errno`. Cite the page in the doc comment (`tcsetattr(3)`). If you cannot read the
   part that matters, say so.
2. **One responsibility per package.** See "Packages" below. The public API is pure Scala
   on cats-effect and fs2. `Syscalls` makes the calls, `Libc[F]` suspends them behind
   `Posix[F]`, and everything above uses only `Posix[F]`, so it is tested with a pure
   fake. Code for one platform goes in that platform's folder; code two platforms share goes in
   `jvm-native/` or `shared/`, never copied. Dependencies point inward only; a new import that closes a cycle is a design
   error: move the type instead. `java.lang.foreign` belongs in `ffi`: see "Known
   leaks" below for where it still is not.
3. **Types.** NEVER use `throw`, `null`, `return`, `???` or a Boolean mode flag.
   NEVER add a `var` outside a marked hot loop. Failures are values (`Either`, an enum
   of errors). Make invalid values unrepresentable: opaque types, enums and smart
   constructors (`BaudRate`, `CharSize`, `Parity`, `StopBits`).
   **Scoped errors.** One error enum per operation, never one `SerialError` for all:
   `OpenError` (`NoSuchPort`, `AccessDenied`, `PortBusy`, `InvalidSettings`, `Io`),
   `ReadError` and `WriteError` (`Disconnected`, `Closed`, `Io`), `ListError`
   (`NoSuchDirectory`, `AccessDenied`, `Unreadable`, `Unsupported`). A
   signature says what can fail. Return them in `Either` (`F[Either[OpenError, A]]`,
   `EitherT` for a long chain), and fail a stream with its scoped type
   (`SerialException`). A case that comes from the OS carries an `Errno`: its number and an
   `ErrnoName` enum case (`EACCES`), never a `String`. Only the `port` package maps
   `errno` to these types, in one place. A state that means a bug (`EBADF`,
   `EFAULT`) is a defect that fails the effect: do not widen the enums for it.
4. **Native resources.** Every file descriptor, pipe end and `Arena` is acquired in a
   `Resource` and released on cancel and on error, in reverse order of acquisition. NEVER
   close a descriptor while a read or write is using it: the last thing acquired is the
   finalizer that stops them (wake-up pipe, flag, locks), so it runs first. Check every
   return value and `errno`.
5. **Reads and writes.** Reads block in `select` on the port and a wake-up pipe (not `poll`: macOS's man page says
   it "does not support devices"), on the
   blocking pool, with no timer polling. A stream only reads when downstream pulls.
   Writes loop until all bytes are written and wait until `select` says the port is
   writable on `EAGAIN`. `ReadOutcome.EndOfFile` is a disconnect: fail the stream, never spin.
6. **Tests.** Every change ships with tests. ALWAYS plant the bug the test is for,
   see it fail, and restore the file: a green first run proves little. A mutation that
   leaves a value unused fails to compile (`-Werror`) and proves nothing, so keep the
   value in use. Use a pseudo-terminal pair (`openpty` or `posix_openpt`) so tests run
   without hardware. Test time with `TestControl` where the code has no real I/O. NEVER
   sleep for a fixed time to wait for a port or a byte. Test cancellation and
   release, not only the happy path.
7. **Build.** Run `sbt` from the repository root only, and put settings in
   `build.sbt`. Use `-Wunused:all -Werror`. The JDK is 22 or newer (FFM is final).
   `sbt testFull` runs the three platforms: Scala Native needs clang, Scala.js needs Node.js and
   `npm ci --ignore-scripts`. NEVER run npm install scripts.
   Forked tests set `--enable-native-access=ALL-UNNAMED`, and a run with
   `--illegal-native-access=deny` must pass. NEVER add sbt-jni or any C build step.
   scalafmt runs on compile and re-wraps lines: read a file again before you edit it twice.
   A test run that times out can leave the sbt server spinning: check `ps` and restart
   sbt before you measure anything.
8. **Performance.** ALWAYS measure. Run `uptime` first, and compare allocation and CPU
   time, not latency, on a busy machine. Reuse one off-heap read buffer per port; do
   not allocate per read. Say what you did not measure.
   The syscall path keeps one `errno` segment per thread, so a call allocates no arena or
   segment (the ~105 B left are its result objects). Measured: about 105 B and 450-500 ns per
   call, down from 304-424 B and 630 ns, on a busy machine, so trust the bytes more than the
   times. A test checks
   that threads do not share it. Reads and writes use `delay`, not `blocking`: every descriptor
   is non-blocking, and only `select` waits.
9. **Safety.** Native calls can crash the JVM: NEVER pass a pointer or size that was
   not checked, and bound every buffer. Open ports with `O_NOCTTY | O_NONBLOCK`, take
   an exclusive `flock`, and set `CLOCAL | CREAD`. Start from `tcgetattr` or a zeroed
   `termios`, never an uninitialised one.
10. **Documentation.** Change `README.md` and `CHANGELOG.md` (`[Unreleased]`) with a
    user-visible change. Document the non-obvious: why, limits, and what is not done
    (platforms, custom baud rates, flow control). State the `--enable-native-access`
    requirement. NEVER keep a running log of work in the repository: git has it.
11. **Hardware.** Tests never need a real device. NEVER open a real port such as
    `/dev/cu.*` or `/dev/ttyUSB*` in a test or a script unless the maintainer says so,
    and tell them first.
12. **Language.** Write short, plain sentences. State results with the numbers, and say
    what was not verified or not done. Name people with they/them unless their
    pronouns are known.
13. **Commits.** Commit only when asked. List the paths (`git commit -- path ...`):
    NEVER `git add -A` or `git commit -a`. A commit says what changed and why. NEVER
    touch files in `.claude/` that are staged but not part of your change.
14. **Pinned versions.** Scala stays on 3.9.0 (LTS). Change a pinned version only when
    asked, and say why.
15. **Releasing.** Push a tag `vX.Y.Z` on `main`: the `publish` job in `ci.yml` runs `sbt ci-release`
    (sbt-ci-release; the version comes from the tag) once the Linux, macOS and Windows jobs pass. It needs
    the secrets `PGP_SECRET`, `PGP_PASSPHRASE`, `SONATYPE_USERNAME` and `SONATYPE_PASSWORD`. Move
    the `[Unreleased]` notes in `CHANGELOG.md` under the version first. NEVER tag without being
    asked, and say in the notes that the Windows backend has not been used with a real COM port, until it has.
