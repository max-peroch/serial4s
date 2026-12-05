package serial4s.ffi

import cats.effect.kernel.Sync
import serial4s.errors.Errno
import serial4s.posix.{Fd, IoBuffer, ReadOutcome}

import scala.scalanative.libc.string
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** An [[IoBuffer]] over `size` bytes of native memory, on Scala Native.
  *
  * Every descriptor this library reads or writes is non-blocking, so `readFrom`
  * and `writeTo` return at once and run with `delay`: the only call that waits
  * is `select`.
  */
private[ffi] final class NativeBuffer[F[_]](
    calls: Syscalls,
    memory: Ptr[Byte],
    val size: Int
)(using F: Sync[F])
    extends IoBuffer[F] {

  def fill(bytes: Array[Byte], from: Int, count: Int): F[Unit] =
    F.delay {
      val offset = Math.max(0, Math.min(from, bytes.length))
      val taken  =
        Math.max(0, Math.min(count, Math.min(size, bytes.length - offset)))
      if (taken > 0) string.memcpy(memory, bytes.at(offset), taken.toCSize)
      ()
    }

  def bytes(count: Int): F[Array[Byte]] =
    F.delay {
      val taken = Math.max(0, Math.min(count, size))
      val out   = new Array[Byte](taken)
      if (taken > 0) string.memcpy(out.at(0), memory, taken.toCSize)
      out
    }

  def readFrom(fd: Fd, count: Int): F[Either[Errno, ReadOutcome]] =
    F.delay(calls.read(fd, memory, size, count))

  def writeTo(fd: Fd, count: Int): F[Either[Errno, Int]] =
    F.delay(calls.write(fd, memory, size, count))
}
