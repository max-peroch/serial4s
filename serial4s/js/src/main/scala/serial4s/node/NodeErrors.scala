package serial4s.node

import serial4s.errors.{OpenError, SystemError}

/** What a failed open means, from node-serialport's message: it reports text,
  * not a number. The texts are `@serialport/bindings-cpp` 13.0's
  * (`src/serialport_unix.cpp`, `src/serialport_win.cpp`), with `strerror`'s
  * wording (the same on glibc and macOS), and `@serialport/binding-mock`'s.
  */
private[serial4s] object NodeErrors {

  private def has(message: String, parts: String*): Boolean =
    parts.exists(message.contains)

  /** The Windows error number at the end of bindings-cpp's "Unknown error code
    * N", if that is what the message is.
    */
  private val UnknownCode = "Unknown error code (\\d+)$".r.unanchored

  private def windowsCode(message: String): Option[Int] =
    message match {
      case UnknownCode(code) => code.toIntOption
      case _                 => None
    }

  def open(path: String, name: String, message: String): OpenError = {
    val cause = SystemError.JavaScript(name, message)
    if (
      has(
        message,
        "No such file or directory",        // ENOENT
        "Not a directory",                  // ENOTDIR
        ": File not found",                 // ERROR_FILE_NOT_FOUND
        "Port does not exist"               // the mock
      ) || windowsCode(message).contains(3) // ERROR_PATH_NOT_FOUND
    ) OpenError.NoSuchPort(path)
    else if (has(message, "Permission denied", "Operation not permitted"))
      OpenError.AccessDenied(path)
    // A COM port has no per-user permissions: "access denied" on Windows means
    // another process has it, as in the Windows backend (32 is
    // ERROR_SHARING_VIOLATION).
    else if (
      has(
        message,
        "Cannot lock port",
        "Resource busy",
        ": Access denied",
        "Port is locked" // the mock
      ) || windowsCode(message).contains(32)
    ) OpenError.PortBusy(path)
    else if (
      name == "TypeError" ||
      has(
        message,
        "Invalid data bits",
        "Invalid parity",
        "Invalid stop bits",
        "baud rate",
        "Inappropriate ioctl", // ENOTTY: not a terminal
        "Invalid argument",    // EINVAL
        "(GetCommState)",
        "(SetCommState)",
        "(SetCommTimeouts)"
      )
    ) OpenError.InvalidSettings(path, cause)
    else OpenError.Io(path, cause)
  }
}
