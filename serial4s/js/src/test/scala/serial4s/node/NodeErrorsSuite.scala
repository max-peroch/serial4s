package serial4s.node

import serial4s.errors.{OpenError, SystemError}
import munit.FunSuite

/** The messages are bindings-cpp 13.0's and binding-mock's, as their sources
  * format them.
  */
final class NodeErrorsSuite extends FunSuite {

  private val path = "/dev/ttyX"

  private def open(message: String, name: String = "Error"): OpenError =
    NodeErrors.open(path, name, message)

  test("a path that does not exist is NoSuchPort") {
    assertEquals(
      open("Error: No such file or directory, cannot open /dev/ttyX"),
      OpenError.NoSuchPort(path)
    )
    assertEquals(
      open("Opening COM9: File not found"),
      OpenError.NoSuchPort(path)
    )
    assertEquals(
      open("Opening COM9: Unknown error code 3"),
      OpenError.NoSuchPort(path)
    )
    assertEquals(
      open(
        "Port does not exist - please call MockBinding.createPort('/dev/ttyX') first"
      ),
      OpenError.NoSuchPort(path)
    )
  }

  test("a port the user may not open is AccessDenied") {
    assertEquals(
      open("Error: Permission denied, cannot open /dev/ttyX"),
      OpenError.AccessDenied(path)
    )
  }

  test("a port another process holds is PortBusy, on every system") {
    assertEquals(
      open("Error Resource temporarily unavailable Cannot lock port"),
      OpenError.PortBusy(path)
    )
    assertEquals(open("Opening COM3: Access denied"), OpenError.PortBusy(path))
    assertEquals(
      open("Opening COM3: Unknown error code 32"),
      OpenError.PortBusy(path)
    )
    assertEquals(open("Port is locked cannot open"), OpenError.PortBusy(path))
  }

  test("a Windows code is read whole: 31 and 33 are not 3, 320 is not 32") {
    List(31, 33, 320).foreach { code =>
      val message = s"Opening COM3: Unknown error code $code"
      assertEquals(
        open(message),
        OpenError.Io(path, SystemError.JavaScript("Error", message))
      )
    }
  }

  test("settings the port refuses are InvalidSettings, with the message") {
    List(
      "Invalid data bits setting 9",
      "Error baud rate of 12345 is not supported on your platform",
      "Error: Inappropriate ioctl for device setting custom baud rate of 12345",
      "Open (SetCommState): The parameter is incorrect"
    ).foreach { message =>
      assertEquals(
        open(message),
        OpenError.InvalidSettings(
          path,
          SystemError.JavaScript("Error", message)
        )
      )
    }
    assertEquals(
      open("\"baudRate\" must be a number: x", "TypeError"),
      OpenError.InvalidSettings(
        path,
        SystemError.JavaScript("TypeError", "\"baudRate\" must be a number: x")
      )
    )
  }

  test("anything else is Io, with the name and message") {
    assertEquals(
      open("Error: Input/output error, cannot open /dev/ttyX"),
      OpenError.Io(
        path,
        SystemError.JavaScript(
          "Error",
          "Error: Input/output error, cannot open /dev/ttyX"
        )
      )
    )
  }
}
