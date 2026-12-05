package serial4s.ffi

import serial4s.errors.Errno
import serial4s.platform.{NonStandardRates, Platform}
import serial4s.posix.Fd
import serial4s.settings.{
  BaudRate,
  CharSize,
  FlowControl,
  Parity,
  SerialSettings,
  StopBits
}

/** The arithmetic of `termios(4)` and `select(2)` that every way of calling the
  * C library shares (FFM on the JVM, `extern` on Scala Native): which bits the
  * settings set, how to read them back, and how big the descriptor bitmap is.
  * Pure: reading and writing the structs is the caller's job, at the offsets
  * [[Platform]] gives.
  */
private[serial4s] object TermiosCodec {

  /** `c_cflag` for `settings`, from the value `cfmakeraw` left: the size,
    * stop-bit, parity and hardware flow bits replaced, and the receiver on and
    * the modem lines ignored (`CREAD | CLOCAL`).
    */
  def control(
      platform: Platform,
      current: Long,
      settings: SerialSettings
  ): Long = {
    val stopBits = settings.stopBits match {
      case StopBits.One => 0L
      case StopBits.Two => platform.cstopb
    }
    val parity = settings.parity match {
      case Parity.NoParity => 0L
      case Parity.Even     => platform.parenb
      case Parity.Odd      => platform.parenb | platform.parodd
    }
    val hardware = settings.flowControl match {
      case FlowControl.Hardware => platform.crtscts
      case _                    => 0L
    }
    val mask =
      platform.csize | platform.cstopb | platform.parenb | platform.parodd |
        platform.crtscts
    (current & ~mask) | platform.cread | platform.clocal |
      platform.charSizeBits(settings.charSize) | stopBits | parity | hardware
  }

  /** `c_iflag` for `settings`: software flow control on or off. */
  def input(
      platform: Platform,
      current: Long,
      settings: SerialSettings
  ): Long = {
    val software = settings.flowControl match {
      case FlowControl.Software => platform.ixon | platform.ixoff
      case _                    => 0L
    }
    (current & ~(platform.ixon | platform.ixoff | platform.ixany)) | software
  }

  /** The settings a line has, from its flags and output speed. A speed or a
    * character size the library does not know is `invalid`.
    */
  def decode(
      platform: Platform,
      control: Long,
      input: Long,
      speed: Long,
      invalid: Errno
  ): Either[Errno, SerialSettings] =
    for {
      rate     <- Either.cond(speed.isValidInt, speed.toInt, invalid)
      baud     <- BaudRate(rate).left.map(_ => invalid)
      charSize <- CharSize.values
        .find(platform.charSizeBits(_) == (control & platform.csize))
        .toRight(invalid)
    } yield SerialSettings(
      baudRate = baud,
      charSize = charSize,
      parity =
        if ((control & platform.parenb) == 0L) Parity.NoParity
        else if ((control & platform.parodd) != 0L) Parity.Odd
        else Parity.Even,
      stopBits =
        if ((control & platform.cstopb) != 0L) StopBits.Two else StopBits.One,
      flowControl =
        if ((control & platform.crtscts) == platform.crtscts)
          FlowControl.Hardware
        else if ((input & (platform.ixon | platform.ixoff)) != 0L)
          FlowControl.Software
        else FlowControl.Off
    )

  /** The speed `tcsetattr` is given. A non-standard rate goes through `termios`
    * only where the platform allows it; elsewhere `tcsetattr` gets a standard
    * placeholder and the real rate is set afterwards with the platform's ioctl.
    */
  def termiosSpeed(platform: Platform, rate: BaudRate): Int =
    platform.nonStandardRates match {
      case NonStandardRates.ThroughTermios  => rate.value
      case NonStandardRates.ThroughIoctl(_) =>
        if (rate.isStandard) rate.value else BaudRate.B38400.value
    }

  /** The size of the descriptor bitmap: the standard `fd_set`, or bigger, in
    * whole 8-byte words, if a descriptor does not fit in it.
    */
  def bitmapBytes(platform: Platform, fds: List[Fd]): Long =
    Math.max(
      platform.fdSetBytes.toLong,
      (fds.map(_.value).maxOption.getOrElse(0) / 64L + 1L) * 8L
    )
}
