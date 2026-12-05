package serial4s.ffi

import scala.scalanative.unsafe.*

/** The `kernel32` calls the Windows backend makes, declared for Scala Native.
  * The signatures are Microsoft's (`fileapi.h`, `handleapi.h`, `synchapi.h`,
  * `ioapiset.h`, `winbase.h`), checked against Scala Native's own
  * `scala.scalanative.windows` declarations.
  *
  * Only 64-bit targets are supported: a `HANDLE` is passed as a `Long`, a
  * `DWORD` and a `BOOL` as a `CInt`, and the structs as raw bytes at the
  * offsets of [[serial4s.win32]]. Nothing refers to this object unless the
  * binary is linked for Windows ([[Kernel32.load]]), so a macOS or Linux binary
  * never needs `kernel32`.
  *
  * A call that can wait is `@blocking`, for the reason given on [[CLib]].
  * `ReadFile`, `WriteFile` and `CancelIoEx` are not: on a handle opened for
  * overlapped I/O they return at once, and the wait is
  * `WaitForMultipleObjects`. `GetLastError` is read right after each call;
  * leaving a `@blocking` call makes no Windows call that could change it
  * (`MutatorThread_switchState` in Scala Native's GC only stores a pointer).
  */
@link("kernel32")
@extern
private[ffi] object WinApi {

  def GetLastError(): CInt = extern

  @blocking
  def CreateFileW(
      name: Ptr[CChar16],
      access: CInt,
      share: CInt,
      security: Ptr[Byte],
      disposition: CInt,
      flags: CInt,
      template: Long
  ): Long = extern

  @blocking
  def CloseHandle(handle: Long): CInt = extern

  @blocking
  def GetCommState(handle: Long, dcb: Ptr[Byte]): CInt = extern

  @blocking
  def SetCommState(handle: Long, dcb: Ptr[Byte]): CInt = extern

  @blocking
  def SetCommTimeouts(handle: Long, timeouts: Ptr[Byte]): CInt = extern

  @blocking
  def PurgeComm(handle: Long, flags: CInt): CInt = extern

  def CreateEventW(
      attributes: Ptr[Byte],
      manualReset: CInt,
      initialState: CInt,
      name: Ptr[CChar16]
  ): Long = extern

  def SetEvent(event: Long): CInt = extern

  def ResetEvent(event: Long): CInt = extern

  def ReadFile(
      handle: Long,
      buffer: Ptr[Byte],
      count: CInt,
      read: Ptr[CInt],
      overlapped: Ptr[Byte]
  ): CInt = extern

  def WriteFile(
      handle: Long,
      buffer: Ptr[Byte],
      count: CInt,
      written: Ptr[CInt],
      overlapped: Ptr[Byte]
  ): CInt = extern

  @blocking
  def GetOverlappedResult(
      handle: Long,
      overlapped: Ptr[Byte],
      transferred: Ptr[CInt],
      wait: CInt
  ): CInt = extern

  def CancelIoEx(handle: Long, overlapped: Ptr[Byte]): CInt = extern

  @blocking
  def WaitForMultipleObjects(
      count: CInt,
      handles: Ptr[Long],
      waitAll: CInt,
      milliseconds: CInt
  ): CInt = extern

  @blocking
  def QueryDosDeviceW(
      device: Ptr[CChar16],
      target: Ptr[CChar16],
      max: CInt
  ): CInt = extern
}
