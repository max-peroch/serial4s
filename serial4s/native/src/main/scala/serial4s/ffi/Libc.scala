package serial4s.ffi

import cats.effect.Resource
import cats.effect.kernel.Sync
import serial4s.errors.Errno
import serial4s.platform.{NativeUnavailable, Platform}
import serial4s.posix.{Fd, IoBuffer, Posix, Selection, WaitLimit}
import serial4s.settings.SerialSettings

import scala.scalanative.libc.stdlib
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsigned.*

/** [[Posix]] over [[Syscalls]], on Scala Native: every call is suspended, and
  * the ones that can wait run on the blocking pool. The same contract as the
  * JVM's `Libc`, so the same suites test both.
  */
private[serial4s] final class Libc[F[_]] private (calls: Syscalls)(using
    F: Sync[F]
) extends Posix[F] {

  def open(path: String): F[Either[Errno, Fd]] = F.blocking(calls.open(path))

  def close(fd: Fd): F[Either[Errno, Unit]] = F.blocking(calls.close(fd))

  def lock(fd: Fd): F[Either[Errno, Unit]] = F.blocking(calls.lock(fd))

  def configure(fd: Fd, settings: SerialSettings): F[Either[Errno, Unit]] =
    F.blocking(calls.configure(fd, settings))

  def readSettings(fd: Fd): F[Either[Errno, SerialSettings]] =
    F.blocking(calls.readSettings(fd))

  /** Native memory from `malloc`, freed with the buffer. */
  def buffer(size: Int): Resource[F, IoBuffer[F]] =
    Resource
      .make(F.delay(stdlib.calloc(1.toCSize, Math.max(size, 0).toCSize)))(
        memory => F.delay(stdlib.free(memory))
      )
      .map(memory => new NativeBuffer[F](calls, memory, Math.max(size, 0)))

  def pipe(): F[Either[Errno, (Fd, Fd)]] = F.blocking(calls.pipe())

  def select(
      read: List[Fd],
      write: List[Fd],
      limit: WaitLimit
  ): F[Either[Errno, Selection]] = F.blocking(calls.select(read, write, limit))
}

private[serial4s] object Libc {

  /** The C library of this machine. On Scala Native the calls are linked into
    * the binary, so this fails only on a binary linked for Windows, which has
    * no `termios`: there none of the calls is linked in, decided when the
    * binary is linked.
    */
  def load[F[_]](platform: Platform)(using
      F: Sync[F]
  ): F[Either[NativeUnavailable, Posix[F]]] =
    F.delay(
      if (LinktimeInfo.isWindows)
        Left(
          NativeUnavailable(
            "the POSIX serial calls are not linked into a Windows binary"
          )
        )
      else Right(new Libc[F](Syscalls(platform)))
    )
}
