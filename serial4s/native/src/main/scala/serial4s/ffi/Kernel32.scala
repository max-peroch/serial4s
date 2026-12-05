package serial4s.ffi

import serial4s.errors.{WindowsError, WindowsErrorName}
import serial4s.platform.NativeUnavailable
import serial4s.settings.SerialSettings
import serial4s.win32.{
  Awaited,
  CommTimeouts,
  Constants,
  Dcb,
  DcbFields,
  Event,
  Handle,
  Started,
  WindowsErrors
}

import scala.annotation.tailrec
import scala.scalanative.libc.{stdlib, string}
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** `kernel32`, through Scala Native's `extern` calls: plain blocking calls that
  * run when they are invoked. The impure edge on Windows, as the FFM `Kernel32`
  * is on the JVM, with the same methods: [[WindowsLib]] suspends it into `F`.
  * `GetLastError` is read right after each call, on the same thread.
  *
  * Nothing here has run on Windows yet. On a binary linked for another system
  * [[Kernel32.load]] is a `Left`, and none of the calls is linked in.
  */
private[serial4s] final class Kernel32 private () {

  private[ffi] def lastError(): WindowsError =
    WindowsErrors.named(WinApi.GetLastError())

  /** A call that returns a `BOOL`: zero is failure. */
  private def bool(result: CInt): Either[WindowsError, Unit] =
    if (result == 0) Left(lastError()) else Right(())

  // ---- the device --------------------------------------------------------

  def createFile(path: String): Either[WindowsError, Handle] =
    Zone.acquire { implicit zone =>
      val result = WinApi.CreateFileW(
        Kernel32.wide(path),
        Constants.GenericRead | Constants.GenericWrite,
        0, // exclusive: this is the lock
        null,
        Constants.OpenExisting,
        Constants.FileFlagOverlapped,
        0L
      )
      if (result == Constants.InvalidHandle) Left(lastError())
      else Right(Handle(result))
    }

  def closeHandle(handle: Long): Either[WindowsError, Unit] =
    bool(WinApi.CloseHandle(handle))

  private def readDcb(dcb: Ptr[Byte]): DcbFields =
    DcbFields(
      baudRate = (dcb + Dcb.BaudRateOffset).asInstanceOf[Ptr[CInt]](0),
      flags = (dcb + Dcb.FlagsOffset).asInstanceOf[Ptr[CInt]](0),
      byteSize = dcb(Dcb.ByteSizeOffset) & 0xff,
      parity = dcb(Dcb.ParityOffset) & 0xff,
      stopBits = dcb(Dcb.StopBitsOffset) & 0xff,
      xonChar = dcb(Dcb.XonCharOffset) & 0xff,
      xoffChar = dcb(Dcb.XoffCharOffset) & 0xff
    )

  private def writeDcb(dcb: Ptr[Byte], fields: DcbFields): Unit = {
    (dcb + Dcb.BaudRateOffset).asInstanceOf[Ptr[CInt]](0) = fields.baudRate
    (dcb + Dcb.FlagsOffset).asInstanceOf[Ptr[CInt]](0) = fields.flags
    dcb(Dcb.ByteSizeOffset) = fields.byteSize.toByte
    dcb(Dcb.ParityOffset) = fields.parity.toByte
    dcb(Dcb.StopBitsOffset) = fields.stopBits.toByte
    dcb(Dcb.XonCharOffset) = fields.xonChar.toByte
    dcb(Dcb.XoffCharOffset) = fields.xoffChar.toByte
  }

  /** `GetCommState` into a fresh, zeroed `DCB` whose length field is set. */
  private def getDcb(handle: Handle)(using
      Zone
  ): Either[WindowsError, Ptr[Byte]] = {
    val dcb = alloc[Byte](Dcb.Size)
    (dcb + Dcb.LengthOffset).asInstanceOf[Ptr[CInt]](0) = Dcb.Size
    bool(WinApi.GetCommState(handle.value, dcb)).map(_ => dcb)
  }

  def configure(
      handle: Handle,
      settings: SerialSettings
  ): Either[WindowsError, Unit] =
    Zone.acquire { implicit zone =>
      val timeouts = alloc[CInt](CommTimeouts.values.size)
      CommTimeouts.values.zipWithIndex.foreach { case (value, index) =>
        timeouts(index) = value
      }
      for {
        dcb <- getDcb(handle)
        _ = writeDcb(dcb, Dcb.merge(settings, readDcb(dcb)))
        _ <- bool(WinApi.SetCommState(handle.value, dcb))
        _ <- bool(
          WinApi.SetCommTimeouts(handle.value, timeouts.asInstanceOf[Ptr[Byte]])
        )
        _ <- bool(WinApi.PurgeComm(handle.value, Constants.PurgeAll))
      } yield ()
    }

  def readSettings(handle: Handle): Either[WindowsError, SerialSettings] =
    Zone.acquire { implicit zone =>
      getDcb(handle).flatMap(dcb => Dcb.decode(readDcb(dcb)))
    }

  // ---- events and transfers ----------------------------------------------

  def createEvent(): Either[WindowsError, Event] = {
    // manual-reset, not signalled
    val result = WinApi.CreateEventW(null, 1, 0, null)
    if (result == 0L) Left(lastError()) else Right(Event(result))
  }

  def setEvent(event: Event): Either[WindowsError, Unit] =
    bool(WinApi.SetEvent(event.value))

  def resetEvent(event: Event): Either[WindowsError, Unit] =
    bool(WinApi.ResetEvent(event.value))

  /** A transfer with its own event; `Left` if the event cannot be made. Its
    * memory is outside the garbage-collected heap, zeroed, and stays where it
    * is until [[KernelOperation.close]]: the driver writes into it.
    */
  def operation(size: Int): Either[WindowsError, KernelOperation] =
    createEvent().map { event =>
      val bytes = KernelOperation.BufferOffset.toLong + size
      val block = stdlib.calloc(bytes.toCSize, 1.toCSize)
      new KernelOperation(this, block, size, event)
    }

  // ---- listing -----------------------------------------------------------

  /** `QueryDosDeviceW(NULL, ...)`: the names of all DOS devices, in the
    * double-NUL-terminated form. The buffer doubles until it is big enough.
    */
  def dosDevices(): Either[WindowsError, String] = {
    @tailrec
    def attempt(chars: Int): Either[WindowsError, String] = {
      val outcome = Zone.acquire { implicit zone =>
        val buffer  = alloc[CChar16](chars)
        val written = WinApi.QueryDosDeviceW(null, buffer, chars)
        if (written > 0)
          Right(
            new String(Array.tabulate(written)(i => buffer(i).toInt.toChar))
          )
        else Left(lastError())
      }
      outcome match {
        case Left(error)
            if error.name == WindowsErrorName.ERROR_INSUFFICIENT_BUFFER &&
              chars < (1 << 20) =>
          attempt(chars * 2)
        case other => other
      }
    }
    attempt(4096)
  }
}

/** One overlapped transfer: its memory, its `OVERLAPPED`, and its event. The
  * memory is one block: the `OVERLAPPED`, the two handles a wait watches, the
  * transferred count, then the buffer, each at an 8-byte boundary.
  */
private[ffi] final class KernelOperation(
    k: Kernel32,
    block: Ptr[Byte],
    val size: Int,
    event: Event
) {

  private val overlapped: Ptr[Byte] = block
  private val waitArray: Ptr[Long]  =
    (block + KernelOperation.WaitOffset).asInstanceOf[Ptr[Long]]
  private val count: Ptr[CInt] =
    (block + KernelOperation.CountOffset).asInstanceOf[Ptr[CInt]]
  private val buffer: Ptr[Byte] = block + KernelOperation.BufferOffset

  def fill(bytes: Array[Byte], from: Int, n: Int): Unit = {
    val offset = Math.max(0, Math.min(from, bytes.length))
    val taken  = Math.max(0, Math.min(n, Math.min(size, bytes.length - offset)))
    if (taken > 0) string.memcpy(buffer, bytes.at(offset), taken.toCSize)
    ()
  }

  def bytes(n: Int): Array[Byte] = {
    val taken = Math.max(0, Math.min(n, size))
    val out   = new Array[Byte](taken)
    if (taken > 0) string.memcpy(out.at(0), buffer, taken.toCSize)
    out
  }

  /** Clears the `OVERLAPPED` and points it at this operation's event. */
  private def arm(): Unit = {
    string.memset(overlapped, 0, Constants.OverlappedSize.toCSize)
    (overlapped + Constants.OverlappedEventOffset).asInstanceOf[Ptr[Long]](0) =
      event.value
    k.resetEvent(event)
    ()
  }

  private def start(
      handle: Handle,
      n: Int,
      reading: Boolean
  ): Either[WindowsError, Started] =
    if (n <= 0 || n > size)
      Left(WindowsErrors.of(WindowsErrorName.ERROR_INVALID_PARAMETER))
    else {
      arm()
      val result =
        if (reading) WinApi.ReadFile(handle.value, buffer, n, null, overlapped)
        else WinApi.WriteFile(handle.value, buffer, n, null, overlapped)
      if (result != 0) Right(Started.Done)
      else {
        val error = k.lastError()
        if (error.name == WindowsErrorName.ERROR_IO_PENDING)
          Right(Started.Pending)
        else Left(error)
      }
    }

  def startRead(handle: Handle, n: Int): Either[WindowsError, Started] =
    start(handle, n, reading = true)

  def startWrite(handle: Handle, n: Int): Either[WindowsError, Started] =
    start(handle, n, reading = false)

  /** Waits for this transfer's event or `wake`: the lower index wins, so a
    * finished transfer is preferred over a wake.
    */
  def await(wake: Event): Either[WindowsError, Awaited] = {
    waitArray(0) = event.value
    waitArray(1) = wake.value
    WinApi.WaitForMultipleObjects(2, waitArray, 0, Constants.Infinite) match {
      case Constants.WaitObject0               => Right(Awaited.Finished)
      case i if i == Constants.WaitObject0 + 1 => Right(Awaited.Woken)
      case Constants.WaitFailed                => Left(k.lastError())
      case _ => Left(WindowsErrors.of(WindowsErrorName.ERROR_INVALID_PARAMETER))
    }
  }

  /** `GetOverlappedResult`: the bytes moved, or the error it failed with. */
  private def result(
      handle: Handle,
      wait: Boolean
  ): Either[WindowsError, Int] = {
    count(0) = 0
    val ok = WinApi.GetOverlappedResult(
      handle.value,
      overlapped,
      count,
      if (wait) 1 else 0
    )
    if (ok != 0) Right(count(0)) else Left(k.lastError())
  }

  def complete(handle: Handle): Either[WindowsError, Int] =
    result(handle, wait = false)

  /** `CancelIoEx`, then wait for the transfer to stop. `ERROR_NOT_FOUND` from
    * the cancel means it had already finished; `ERROR_OPERATION_ABORTED` from
    * the result means it was cancelled, and the bytes it had moved still count.
    */
  def cancel(handle: Handle): Either[WindowsError, Int] = {
    val cancelError =
      if (WinApi.CancelIoEx(handle.value, overlapped) != 0) None
      else
        Some(k.lastError()).filter(_.name != WindowsErrorName.ERROR_NOT_FOUND)
    cancelError.toLeft(()).flatMap { _ =>
      result(handle, wait = true) match {
        case Left(error)
            if error.name == WindowsErrorName.ERROR_OPERATION_ABORTED =>
          Right(count(0))
        case other => other
      }
    }
  }

  def close(): Unit = {
    k.closeHandle(event.value)
    stdlib.free(block)
  }
}

private[ffi] object KernelOperation {
  val WaitOffset: Int   = Constants.OverlappedSize
  val CountOffset: Int  = WaitOffset + 16
  val BufferOffset: Int = CountOffset + 8
}

private[serial4s] object Kernel32 {

  /** `kernel32` of this machine, or why it cannot be used. On a binary linked
    * for another system this is a `Left`, decided when the binary is linked.
    */
  def load(): Either[NativeUnavailable, Kernel32] =
    if (LinktimeInfo.isWindows) Right(new Kernel32())
    else
      Left(
        NativeUnavailable(
          "cannot load kernel32: this binary was not linked for Windows"
        )
      )

  /** `path` as a NUL-terminated UTF-16 string. */
  private[ffi] def wide(path: String)(using Zone): Ptr[CChar16] = {
    val out = alloc[CChar16](path.length + 1)
    path.indices.foreach(i => out(i) = path.charAt(i).toInt.toUShort)
    out(path.length) = 0.toUShort
    out
  }
}
