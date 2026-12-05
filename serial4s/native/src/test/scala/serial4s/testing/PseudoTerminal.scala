package serial4s.testing

import serial4s.posix.{Fd, Posix}
import cats.effect.{IO, Resource}

import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe.*

/** A pseudo-terminal pair, on Scala Native: what is written to `master` is read
  * from the port opened at `slavePath`, and the other way round. No hardware
  * needed. `posix_openpt(3)`, `grantpt(3)`, `unlockpt(3)` and `ptsname(3)` are
  * in the C library on macOS and Linux (`openpty` needs `-lutil` on Linux).
  */
private[serial4s] object PseudoTerminal {

  final case class Pty(master: Fd, slave: Fd, slavePath: String)

  @extern
  private object Pt {
    def posix_openpt(flags: CInt): CInt = extern
    def grantpt(fd: CInt): CInt         = extern
    def unlockpt(fd: CInt): CInt        = extern
    def ptsname(fd: CInt): CString      = extern
    @blocking
    def open(path: CString, flags: CInt, mode: Any*): CInt = extern
    def close(fd: CInt): CInt                              = extern
  }

  def resource(posix: Posix[IO]): Resource[IO, Pty] =
    Resource.make(IO.blocking(create()).flatMap(IO.fromEither))(pty =>
      posix.close(pty.master) *> posix.close(pty.slave).void
    )

  /** `O_RDWR | O_NOCTTY`, from the platform data the library uses. */
  private def flags: Int = {
    val platform = serial4s.platform.Platform
      .detect()
      .fold(
        unavailable => throw new IllegalStateException(unavailable.reason),
        identity
      )
    platform.oRdwr | platform.oNoctty
  }

  /** None of the pseudo-terminal calls is linked into a Windows binary. */
  private def create(): Either[Throwable, Pty] =
    if (LinktimeInfo.isWindows)
      Left(new IllegalStateException("no pseudo-terminals on Windows"))
    else openPair()

  private def openPair(): Either[Throwable, Pty] = {
    val master = Pt.posix_openpt(flags)
    if (master < 0) Left(new IllegalStateException("posix_openpt failed"))
    else if (Pt.grantpt(master) != 0 || Pt.unlockpt(master) != 0) {
      Pt.close(master)
      Left(new IllegalStateException("grantpt or unlockpt failed"))
    } else {
      val name  = fromCString(Pt.ptsname(master))
      val slave =
        Zone.acquire(implicit zone => Pt.open(toCString(name), flags, 0))
      if (slave < 0) {
        Pt.close(master)
        Left(new IllegalStateException(s"cannot open $name"))
      } else Right(Pty(Fd(master), Fd(slave), name))
    }
  }
}
