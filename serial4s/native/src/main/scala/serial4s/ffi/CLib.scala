package serial4s.ffi

import scala.scalanative.unsafe.*

/** The C library calls the POSIX backend makes, declared for Scala Native.
  * Structs are passed as raw bytes: their layout is
  * [[serial4s.platform.Platform]]'s (checked against the headers), as on the
  * JVM. `open`, `fcntl` and `ioctl` are variadic in C and are declared so: on
  * Apple Silicon a variadic argument is passed differently from a fixed one.
  *
  * Only 64-bit targets are supported, where C's `long` is 8 bytes: it is
  * declared as `Long`. `speed_t` is 8 bytes on macOS and 4 on Linux: the speed
  * is passed as 8 bytes (the upper half of a 4-byte argument is ignored) and
  * the result of `cfgetospeed` is masked by the caller where it is 4 bytes.
  *
  * A call that can wait is `@blocking`: Scala Native's garbage collector waits
  * for every thread to reach a safepoint, and a thread inside a call it was not
  * told about never does. `select` waits by design; `open` and `close` can wait
  * on a terminal (`close` drains the output); `read` and `write` do not on a
  * non-blocking descriptor, but are marked anyway. Without it, a collection
  * during a `select` aborted the process after 60 s.
  */
@extern
private[ffi] object CLib {

  @blocking
  def open(path: CString, flags: CInt, mode: Any*): CInt = extern

  @blocking
  def close(fd: CInt): CInt = extern

  @blocking
  def read(fd: CInt, buffer: Ptr[Byte], count: CSize): CSSize = extern

  @blocking
  def write(fd: CInt, buffer: Ptr[Byte], count: CSize): CSSize = extern

  def pipe(ends: Ptr[CInt]): CInt = extern

  def fcntl(fd: CInt, command: CInt, argument: Any*): CInt = extern

  def flock(fd: CInt, operation: CInt): CInt = extern

  def tcgetattr(fd: CInt, termios: Ptr[Byte]): CInt = extern

  def tcsetattr(fd: CInt, when: CInt, termios: Ptr[Byte]): CInt = extern

  def tcflush(fd: CInt, queue: CInt): CInt = extern

  def cfmakeraw(termios: Ptr[Byte]): Unit = extern

  def cfsetspeed(termios: Ptr[Byte], speed: Long): CInt = extern

  def cfgetospeed(termios: Ptr[Byte]): Long = extern

  def ioctl(fd: CInt, request: Long, argument: Any*): CInt = extern

  /** Linux, and macOS for a bitmap of the standard size. */
  @blocking
  def select(
      nfds: CInt,
      read: Ptr[Byte],
      write: Ptr[Byte],
      error: Ptr[Byte],
      timeout: Ptr[Byte]
  ): CInt = extern

  /** macOS's `select` that accepts a bitmap bigger than the standard `fd_set`:
    * [[serial4s.platform.MacOs.selectSymbol]].
    */
  @name("select$DARWIN_EXTSN")
  @blocking
  def selectDarwin(
      nfds: CInt,
      read: Ptr[Byte],
      write: Ptr[Byte],
      error: Ptr[Byte],
      timeout: Ptr[Byte]
  ): CInt = extern
}
