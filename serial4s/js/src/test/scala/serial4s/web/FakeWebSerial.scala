package serial4s.web

import serial4s.interop.JsBytes

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array

/** `navigator.serial` for tests, on Node's own web streams. It follows the Web
  * Serial specification's steps for what the backend relies on:
  *
  *   - `open()` rejects with `InvalidStateError` unless the port is closed,
  *     with `TypeError` for data bits other than 7 or 8, and with
  *     `NetworkError` when the system's open fails;
  *   - `readable` and `writable` make a stream on first use; a break ends the
  *     read stream (`BreakError`) and the next access makes a new one; a
  *     disconnection (`NetworkError`) leaves the port with no stream;
  *   - `close()` cancels and aborts the streams, which fails while a reader or
  *     writer holds them.
  */
final class FakeWebSerial extends js.Object {

  val granted: js.Array[FakeWebSerial.Port] = js.Array()

  /** What `requestPort()` does next: grant this port, or reject (`None`, as
    * when the user closes the chooser).
    */
  var nextChoice: Option[FakeWebSerial.Port] = None

  def getPorts(): js.Promise[js.Array[FakeWebSerial.Port]] =
    js.Promise.resolve[js.Array[FakeWebSerial.Port]](granted.jsSlice())

  def requestPort(): js.Promise[FakeWebSerial.Port] =
    nextChoice match {
      case Some(port) =>
        if (!granted.contains(port)) granted.push(port)
        js.Promise.resolve[FakeWebSerial.Port](port)
      case None =>
        js.Promise.reject(
          FakeWebSerial.domException("No port selected", "NotFoundError")
        )
    }
}

object FakeWebSerial {

  def domException(message: String, name: String): js.Any =
    js.Dynamic.newInstance(js.Dynamic.global.DOMException)(message, name)

  private def rejected(error: js.Any): js.Promise[Unit] =
    js.Promise.reject(error)

  private val done: js.Promise[Unit] = js.Promise.resolve[Unit](())

  /** A port: USB if `vendor` is given. With `echo`, what is written is read
    * back.
    */
  final class Port(
      vendor: Option[Int] = Some(0x2341),
      product: Option[Int] = Some(0x0043),
      echo: Boolean = true
  ) extends js.Object {

    var state: String = "closed"

    /** The options of the last successful `open()`. */
    var openedWith: js.Dynamic | Null = null

    var openCalls: Int  = 0
    var closeCalls: Int = 0

    /** The system's open fails (another program has the port). */
    var failOpen: Boolean = false

    private var readFatal: Boolean  = false
    private var writeFatal: Boolean = false

    private var readStream: js.Dynamic | Null  = null
    private var writeStream: js.Dynamic | Null = null
    private var controller: js.Dynamic | Null  = null

    /** Bytes that came while no stream was there to take them. */
    private val backlog = mutable.ArrayBuffer.empty[Byte]

    def getInfo(): js.Object = {
      val info = js.Dynamic.literal()
      vendor.foreach(v => info.usbVendorId = v)
      product.foreach(p => info.usbProductId = p)
      info
    }

    def open(options: js.Dynamic): js.Promise[Unit] = {
      openCalls += 1
      val dataBits = options.dataBits.asInstanceOf[Int]
      if (state != "closed")
        rejected(domException("The port is already open.", "InvalidStateError"))
      else if (dataBits != 7 && dataBits != 8)
        rejected(
          js.Dynamic.newInstance(js.Dynamic.global.TypeError)("dataBits")
        )
      else if (failOpen)
        rejected(domException("Failed to open serial port.", "NetworkError"))
      else {
        state = "opened"
        openedWith = options
        done
      }
    }

    def readable: js.Any =
      if (readStream != null) readStream.asInstanceOf[js.Any]
      else if (state != "opened" || readFatal) null
      else {
        val source = js.Dynamic.literal(
          start = (c: js.Dynamic) => {
            controller = c
            if (backlog.nonEmpty) {
              c.enqueue(JsBytes.uint8Array(backlog.toArray))
              backlog.clear()
            }
          },
          cancel = () => {
            readStream = null
            controller = null
          }
        )
        val stream =
          js.Dynamic.newInstance(js.Dynamic.global.ReadableStream)(source)
        readStream = stream
        stream
      }

    def writable: js.Any =
      if (writeStream != null) writeStream.asInstanceOf[js.Any]
      else if (state != "opened" || writeFatal) null
      else {
        val sink = js.Dynamic.literal(
          write = (chunk: Uint8Array) =>
            if (writeFatal)
              rejected(
                domException("The device has been lost.", "NetworkError")
              )
            else {
              if (echo) receive(JsBytes.copy(chunk))
              done
            },
          abort = () => {
            writeStream = null
            done
          },
          close = () => {
            writeStream = null
            done
          }
        )
        val stream =
          js.Dynamic.newInstance(js.Dynamic.global.WritableStream)(sink)
        writeStream = stream
        stream
      }

    /** Bytes arrive from the device. */
    def receive(bytes: Array[Byte]): Unit =
      controller match {
        case null => backlog ++= bytes
        case c => c.asInstanceOf[js.Dynamic].enqueue(JsBytes.uint8Array(bytes))
      }

    /** A break on the line: the read stream ends with `BreakError`. */
    def break(): Unit = {
      controller match {
        case null => ()
        case c    =>
          c.asInstanceOf[js.Dynamic]
            .error(domException("Break received", "BreakError"))
      }
      controller = null
      readStream = null
    }

    /** The device is pulled out. */
    def unplug(): Unit = {
      readFatal = true
      writeFatal = true
      controller match {
        case null => ()
        case c    =>
          c.asInstanceOf[js.Dynamic]
            .error(domException("The device has been lost.", "NetworkError"))
      }
      controller = null
      readStream = null
      writeStream = null
    }

    def close(): js.Promise[Unit] =
      if (state != "opened")
        rejected(
          domException("The port is already closed.", "InvalidStateError")
        )
      else {
        val locked =
          (readStream != null && (readStream
            .asInstanceOf[js.Dynamic]
            .locked: Any) == true) ||
            (writeStream != null && (writeStream
              .asInstanceOf[js.Dynamic]
              .locked: Any) == true)
        if (locked)
          rejected(
            js.Dynamic
              .newInstance(js.Dynamic.global.TypeError)("a stream is locked")
          )
        else {
          readStream = null
          writeStream = null
          controller = null
          state = "closed"
          readFatal = false
          writeFatal = false
          closeCalls += 1
          done
        }
      }
  }
}
