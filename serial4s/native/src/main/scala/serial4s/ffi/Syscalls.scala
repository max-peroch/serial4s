package serial4s.ffi

import serial4s.errors.{Errno, ErrnoName}
import serial4s.platform.{NonStandardRates, Platform, Width}
import serial4s.posix.{Fd, ReadOutcome, Selection, WaitLimit}
import serial4s.settings.{BaudRate, SerialSettings}

import scala.annotation.tailrec
import scala.scalanative.libc.errno
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** The C library, through Scala Native's `extern` calls: plain blocking calls
  * that run when they are invoked. The impure edge on Scala Native, as the FFM
  * `Syscalls` is on the JVM, and with the same behaviour: [[Libc]] suspends it
  * into `F`, and the structs are read and written at [[Platform]]'s offsets.
  *
  * `errno` is read right after each call, on the same thread: nothing runs in
  * between on Scala Native.
  */
private[serial4s] final class Syscalls private (platform: Platform) {

  private val openFlags: Int =
    platform.oRdwr | platform.oNonblock | platform.oNoctty | platform.oCloexec

  private val invalidArgument: Errno =
    Errno(platform.code(ErrnoName.EINVAL), ErrnoName.EINVAL)

  def open(path: String): Either[Errno, Fd] =
    Zone.acquire { implicit zone =>
      val cPath = toCString(path)
      call(CLib.open(cPath, openFlags, 0).toLong)(r => Fd(r.toInt))
    }

  def close(fd: Fd): Either[Errno, Unit] =
    call(CLib.close(fd.value).toLong)(_ => ())

  def lock(fd: Fd): Either[Errno, Unit] =
    call(
      CLib.flock(fd.value, platform.lockEx | platform.lockNb).toLong
    )(_ => ())

  def configure(fd: Fd, settings: SerialSettings): Either[Errno, Unit] =
    Zone.acquire { implicit zone =>
      val termios = alloc[Byte](platform.termiosSize)
      for {
        _ <- call(CLib.tcgetattr(fd.value, termios).toLong)(_ => ())
        _ <- edit(termios, settings)
        _ <- call(CLib.tcflush(fd.value, platform.tcioflush).toLong)(_ => ())
        _ <- call(
          CLib.tcsetattr(fd.value, platform.tcsanow, termios).toLong
        )(_ => ())
        _ <- setNonStandardRate(fd, settings.baudRate)
      } yield ()
    }

  def readSettings(fd: Fd): Either[Errno, SerialSettings] =
    Zone.acquire { implicit zone =>
      val termios = alloc[Byte](platform.termiosSize)
      call(CLib.tcgetattr(fd.value, termios).toLong)(_ => ()).flatMap(_ =>
        TermiosCodec.decode(
          platform,
          readFlag(termios, platform.cflagOffset),
          readFlag(termios, platform.iflagOffset),
          readSpeed(termios),
          invalidArgument
        )
      )
    }

  /** A transfer of `count` bytes, bounded by the buffer: zero or less is
    * `EINVAL`, not a zero-length call (a read of zero bytes returns 0, which
    * would look like end of file).
    */
  private def boundedSize(size: Int, count: Int): Either[Errno, Int] =
    if (count <= 0 || size == 0) Left(invalidArgument)
    else Right(Math.min(count, size))

  def read(
      fd: Fd,
      buffer: Ptr[Byte],
      size: Int,
      count: Int
  ): Either[Errno, ReadOutcome] =
    boundedSize(size, count).flatMap(n =>
      call(CLib.read(fd.value, buffer, n.toCSize).toLong)(read =>
        if (read == 0L) ReadOutcome.EndOfFile else ReadOutcome.Data(read.toInt)
      )
    )

  def write(
      fd: Fd,
      buffer: Ptr[Byte],
      size: Int,
      count: Int
  ): Either[Errno, Int] =
    boundedSize(size, count).flatMap(n =>
      call(CLib.write(fd.value, buffer, n.toCSize).toLong)(_.toInt)
    )

  def pipe(): Either[Errno, (Fd, Fd)] =
    Zone.acquire { implicit zone =>
      val ends = alloc[CInt](2)
      call(CLib.pipe(ends).toLong)(_ => (Fd(ends(0)), Fd(ends(1)))).flatMap {
        case (readEnd, writeEnd) =>
          val prepared = for {
            _ <- nonBlockingCloexec(readEnd)
            _ <- nonBlockingCloexec(writeEnd)
          } yield (readEnd, writeEnd)
          prepared.left.foreach { _ =>
            close(readEnd)
            close(writeEnd)
          }
          prepared
      }
    }

  @tailrec
  def select(
      read: List[Fd],
      write: List[Fd],
      timeout: WaitLimit
  ): Either[Errno, Selection] =
    selectOnce(read, write, timeout) match {
      case Left(errno) if errno.name == ErrnoName.EINTR =>
        select(read, write, timeout)
      case outcome => outcome
    }

  /** One `select(2)`, with fresh descriptor sets: after `EINTR` the old ones
    * are undefined.
    */
  private def selectOnce(
      read: List[Fd],
      write: List[Fd],
      timeout: WaitLimit
  ): Either[Errno, Selection] = {
    val asked = read ++ write
    if (asked.exists(_.value < 0)) Left(invalidArgument)
    else
      Zone.acquire { implicit zone =>
        val bytes    = TermiosCodec.bitmapBytes(platform, asked).toInt
        val readSet  = fdSet(read, bytes)
        val writeSet = fdSet(write, bytes)
        val limit    = timeout match {
          case WaitLimit.Unlimited  => null
          case WaitLimit.UpTo(wait) =>
            val timeval = alloc[Byte](platform.timevalSize)
            writeTimeval(timeval, wait.toMicros)
            timeval
        }
        val nfds = asked.map(_.value).maxOption.fold(0)(_ + 1)
        callOnce(selectCall(nfds, readSet, writeSet, limit).toLong)(ready =>
          // A count of 0 is a timeout. The bits are not trusted then: a kernel
          // may clamp `nfds` and leave the bits of a descriptor it ignored set.
          if (ready == 0L) Selection(Nil, Nil)
          else
            Selection(
              read.filter(isSet(readSet, _)),
              write.filter(isSet(writeSet, _))
            )
        )
      }
  }

  /** `select` by the symbol this platform needs: decided when the binary is
    * linked, so a Linux binary never refers to the macOS symbol.
    */
  private def selectCall(
      nfds: Int,
      readSet: Ptr[Byte],
      writeSet: Ptr[Byte],
      limit: Ptr[Byte]
  ): CInt =
    if (LinktimeInfo.isMac)
      CLib.selectDarwin(nfds, readSet, writeSet, null, limit)
    else CLib.select(nfds, readSet, writeSet, null, limit)

  private def fdSet(fds: List[Fd], bytes: Int)(using Zone): Ptr[Byte] = {
    val set = alloc[Byte](bytes)
    fds.foreach { fd =>
      val index = fd.value / 8
      set(index) = (set(index) | (1 << (fd.value % 8))).toByte
    }
    set
  }

  private def isSet(set: Ptr[Byte], fd: Fd): Boolean =
    (set(fd.value / 8) & (1 << (fd.value % 8))) != 0

  private def nonBlockingCloexec(fd: Fd): Either[Errno, Unit] =
    for {
      flags <- call(CLib.fcntl(fd.value, platform.fGetfl, 0).toLong)(_.toInt)
      _     <- call(
        CLib.fcntl(fd.value, platform.fSetfl, flags | platform.oNonblock).toLong
      )(_ => ())
      _ <- call(
        CLib.fcntl(fd.value, platform.fSetfd, platform.fdCloexec).toLong
      )(_ => ())
    } yield ()

  /** Raw mode, then the settings. `cfmakeraw` clears echo, line editing and
    * translation.
    */
  private def edit(
      termios: Ptr[Byte],
      settings: SerialSettings
  ): Either[Errno, Unit] = {
    CLib.cfmakeraw(termios)
    writeFlag(
      termios,
      platform.cflagOffset,
      TermiosCodec.control(
        platform,
        readFlag(termios, platform.cflagOffset),
        settings
      )
    )
    writeFlag(
      termios,
      platform.iflagOffset,
      TermiosCodec.input(
        platform,
        readFlag(termios, platform.iflagOffset),
        settings
      )
    )
    termios(platform.ccOffset + platform.vmin) = 1.toByte
    termios(platform.ccOffset + platform.vtime) = 0.toByte
    setSpeed(termios, TermiosCodec.termiosSpeed(platform, settings.baudRate))
  }

  private def readFlag(termios: Ptr[Byte], offset: Int): Long =
    platform.flagWidth match {
      case Width.Bits32 =>
        Integer.toUnsignedLong((termios + offset).asInstanceOf[Ptr[CInt]](0))
      case Width.Bits64 => (termios + offset).asInstanceOf[Ptr[Long]](0)
    }

  private def writeFlag(termios: Ptr[Byte], offset: Int, value: Long): Unit =
    platform.flagWidth match {
      case Width.Bits32 =>
        (termios + offset).asInstanceOf[Ptr[CInt]](0) = value.toInt
      case Width.Bits64 =>
        (termios + offset).asInstanceOf[Ptr[Long]](0) = value
    }

  /** `cfgetospeed`, with the upper half dropped where `speed_t` is 4 bytes: it
    * is not part of the result there.
    */
  private def readSpeed(termios: Ptr[Byte]): Long = {
    val speed = CLib.cfgetospeed(termios)
    platform.speedWidth match {
      case Width.Bits32 => speed & 0xffffffffL
      case Width.Bits64 => speed
    }
  }

  private def writeTimeval(timeval: Ptr[Byte], micros: Long): Unit = {
    timeval.asInstanceOf[Ptr[Long]](0) = micros / 1000000L
    val microsPart = micros % 1000000L
    val usec       = timeval + platform.timevalUsecOffset
    platform.timevalUsecWidth match {
      case Width.Bits32 => usec.asInstanceOf[Ptr[CInt]](0) = microsPart.toInt
      case Width.Bits64 => usec.asInstanceOf[Ptr[Long]](0) = microsPart
    }
  }

  /** Sets the speed and reads it back: a library that took the call but kept
    * another speed is an error, not a success.
    */
  private def setSpeed(termios: Ptr[Byte], baud: Int): Either[Errno, Unit] =
    for {
      _ <- call(CLib.cfsetspeed(termios, baud.toLong).toLong)(_ => ())
      _ <- Either.cond(readSpeed(termios) == baud.toLong, (), invalidArgument)
    } yield ()

  /** After `tcsetattr`, a rate that has no `B` constant and cannot go through
    * `termios` is set by the platform's ioctl, with the speed passed by
    * pointer.
    */
  private def setNonStandardRate(
      fd: Fd,
      rate: BaudRate
  ): Either[Errno, Unit] =
    platform.nonStandardRates match {
      case NonStandardRates.ThroughIoctl(request) if !rate.isStandard =>
        Zone.acquire { implicit zone =>
          val speed = alloc[Byte](8)
          platform.speedWidth match {
            case Width.Bits32 => speed.asInstanceOf[Ptr[CInt]](0) = rate.value
            case Width.Bits64 =>
              speed.asInstanceOf[Ptr[Long]](0) = rate.value.toLong
          }
          call(CLib.ioctl(fd.value, request, speed).toLong)(_ => ())
        }
      case _ => Right(())
    }

  /** A call that fails with -1 and `errno`. Retried while it is interrupted by
    * a signal.
    */
  @tailrec
  private def call[A](invoke: => Long)(ok: Long => A): Either[Errno, A] =
    callOnce(invoke)(ok) match {
      case Left(errno) if errno.name == ErrnoName.EINTR => call(invoke)(ok)
      case outcome                                      => outcome
    }

  private def callOnce[A](invoke: => Long)(ok: Long => A): Either[Errno, A] = {
    val result = invoke
    if (result == -1L) {
      val code = errno.errno
      Left(Errno(code, platform.errnoName(code)))
    } else Right(ok(result))
  }
}

private[serial4s] object Syscalls {

  /** Nothing to bind: the calls are linked into the binary. */
  def apply(platform: Platform): Syscalls = new Syscalls(platform)
}
