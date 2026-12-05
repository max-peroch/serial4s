package serial4s.node

import cats.effect.IO
import munit.CatsEffectSuite
import serial4s.Serial
import serial4s.errors.OpenError

import scala.scalajs.js

/** The real node-serialport, with its native binding. Nothing here opens a
  * device: a path that does not exist, and the listing (which opens nothing).
  */
final class NodeRealBindingSuite extends CatsEffectSuite {

  private val missing: String =
    if (js.Dynamic.global.process.platform.asInstanceOf[String] == "win32")
      "COM255"
    else "/dev/serial4s-does-not-exist"

  private val serial: IO[Serial[IO]] =
    Serial
      .make[IO]
      .flatMap(
        _.fold(error => IO.raiseError(new AssertionError(s"$error")), IO.pure)
      )

  test("Serial.make finds the serialport package on Node") {
    Serial
      .make[IO]
      .map(made => assert(made.isRight, made.map(_ => ()).toString))
  }

  test("a port that does not exist is NoSuchPort, through the native binding") {
    serial
      .flatMap(_.open(missing).use(result => IO.pure(result.map(_ => ()))))
      .assertEquals(Left(OpenError.NoSuchPort(missing)))
  }

  test("the ports of this machine are listed") {
    serial
      .flatMap(_.list)
      .map(listed => assert(listed.isRight, listed.toString))
  }

  test("a package that is not there is a reason, not an exception") {
    IO(NodeModules.load("serial4s-no-such-package")).map { loaded =>
      assert(
        loaded.left.exists(
          _.startsWith("cannot load serial4s-no-such-package")
        ),
        loaded.toString
      )
    }
  }
}
