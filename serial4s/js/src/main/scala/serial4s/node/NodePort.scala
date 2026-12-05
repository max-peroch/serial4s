package serial4s.node

import scala.scalajs.js
import serial4s.interop.JsBytes

import scala.scalajs.js.typedarray.Uint8Array

/** The part of node-serialport's `SerialPortStream` this library uses: a Node
  * `Duplex` stream over a binding. Read in paused mode (`read()`), so the bytes
  * nobody has asked for stay in the stream's buffer.
  *
  * From `@serialport/stream` 13.0.0 (`dist/index.js`).
  */
@js.native
private[serial4s] trait NodePort extends js.Object {

  /** Opens the port; the callback gets `null` or the `Error`. */
  def open(callback: js.Function1[js.Any, Unit]): Unit = js.native

  /** Closes the port; the callback gets `null` or the `Error`. */
  def close(callback: js.Function1[js.Any, Unit]): Unit = js.native

  /** Open, and not being closed. */
  def isOpen: Boolean = js.native

  /** The stream was torn down (after a failed write, for one). */
  def destroyed: Boolean = js.native

  /** What the stream holds, as a `Buffer`, or `null` if it holds nothing. */
  def read(): Uint8Array | Null = js.native

  /** Queues `data`; the callback runs once the binding has taken it. */
  def write(data: Uint8Array, callback: js.Function1[js.Any, Unit]): Boolean =
    js.native

  def on(event: String, listener: js.Function): NodePort = js.native

  def removeListener(event: String, listener: js.Function): NodePort =
    js.native
}

/** Node's `Buffer`, a global in Node. */
@js.native
@js.annotation.JSGlobal("Buffer")
private[serial4s] object NodeBuffer extends js.Object {
  def from(
      buffer: js.typedarray.ArrayBuffer,
      offset: Int,
      length: Int
  ): Uint8Array = js.native
}

private[serial4s] object NodeBytes {

  /** `bytes` as a Node `Buffer`, copied: node-serialport takes nothing else. */
  def buffer(bytes: Array[Byte]): Uint8Array = {
    val array = JsBytes.uint8Array(bytes)
    NodeBuffer.from(array.buffer, 0, array.length)
  }
}
