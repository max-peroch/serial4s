package serial4s

import serial4s.backend.posix.PosixBackend
import serial4s.backend.windows.WindowsBackend
import serial4s.errors.PlatformError
import serial4s.ffi.{Libc, WindowsLib}
import serial4s.platform.{Host, NativeUnavailable, Os, Platform}
import cats.effect.Async
import cats.syntax.all.*
import fs2.io.file.Files

/** The way to the operating system on the JVM and on Scala Native: the C
  * library (macOS, Linux) or `kernel32` (Windows). The JVM binds them through
  * the Foreign Function & Memory API, Scala Native links them into the binary;
  * `Libc` and `Kernel32` are the two platforms' own.
  */
private[serial4s] trait SerialPlatform {

  /** Binds the C library of this machine, or says why that cannot be done. */
  def make[F[_]](using F: Async[F]): F[Either[PlatformError, Serial[F]]] =
    makeFor[F](() => Host.detect())

  /** [[make]] for a host chosen by the caller: how the backend is picked, from
    * both the operating system and the architecture.
    */
  private[serial4s] def makeFor[F[_]](
      detect: () => Either[NativeUnavailable, Host]
  )(using F: Async[F]): F[Either[PlatformError, Serial[F]]] =
    F.delay(detect()).flatMap {
      case Left(unavailable) => unsupported(unavailable.reason)
      case Right(Host(Os.Windows, architecture)) =>
        windowsBackend[F](architecture)
      case Right(host) => posixBackend[F](host)
    }

  private def unsupported[F[_]](reason: String)(using
      F: Async[F]
  ): F[Either[PlatformError, Serial[F]]] =
    F.pure(Left(PlatformError.Unsupported(reason)))

  /** Windows: `kernel32`, bound once. Only the 64-bit targets: the structures
    * the backend lays out are the 64-bit ones.
    */
  private def windowsBackend[F[_]](architecture: String)(using
      F: Async[F]
  ): F[Either[PlatformError, Serial[F]]] =
    architecture match {
      case "amd64" | "x86_64" | "aarch64" =>
        WindowsLib.load[F].map {
          case Left(unavailable) =>
            Left(PlatformError.Unsupported(unavailable.reason))
          case Right(win32) =>
            Right(new Serial.Live[F](new WindowsBackend[F](win32)))
        }
      case other =>
        unsupported(s"unsupported Windows architecture: $other")
    }

  /** macOS and Linux: the POSIX calls for this host, bound once. */
  private def posixBackend[F[_]](host: Host)(using
      F: Async[F]
  ): F[Either[PlatformError, Serial[F]]] =
    Platform.forHost(host) match {
      case Left(unavailable) => unsupported(unavailable.reason)
      case Right(platform)   =>
        given Files[F] = Files.forAsync[F]
        Libc.load[F](platform).map {
          case Left(unavailable) =>
            Left(PlatformError.Unsupported(unavailable.reason))
          case Right(posix) =>
            Right(new Serial.Live[F](new PosixBackend[F](posix, platform)))
        }
    }

}
