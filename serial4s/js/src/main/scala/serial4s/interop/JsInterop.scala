package serial4s.interop

import scala.scalajs.js
import scala.scalajs.js.typedarray.{Int8Array, Uint8Array}

/** Bytes between Scala arrays and JavaScript's typed arrays. */
private[serial4s] object JsBytes {

  /** The bytes of a `Uint8Array` (or a Node `Buffer`), copied. */
  def copy(array: Uint8Array): Array[Byte] = {
    val view = new Int8Array(array.buffer, array.byteOffset, array.length)
    val out  = new Array[Byte](view.length)
    var i    = 0
    while (i < out.length) {
      out(i) = view(i)
      i += 1
    }
    out
  }

  /** `bytes` as a new `Uint8Array`, copied. */
  def uint8Array(bytes: Array[Byte]): Uint8Array = {
    val view = new Int8Array(bytes.length)
    var i    = 0
    while (i < bytes.length) {
      view(i) = bytes(i)
      i += 1
    }
    new Uint8Array(view.buffer, 0, view.length)
  }
}

/** The name and message of something JavaScript threw or passed to a callback.
  */
private[serial4s] object JsErrors {

  def isNull(value: js.Any): Boolean =
    value == null || js.isUndefined(value)

  private def text(value: js.Any): Option[String] =
    if (isNull(value)) None
    else
      (value: Any) match {
        case s: String => Some(s)
        case _         => None
      }

  def name(error: js.Any): String =
    if (isNull(error)) "Error"
    else text(error.asInstanceOf[js.Dynamic].name).getOrElse("Error")

  def message(error: js.Any): String =
    if (isNull(error)) ""
    else
      text(error.asInstanceOf[js.Dynamic].message)
        .getOrElse(error.toString)

  /** The binding's mark on an error from a port that was closed under it. */
  def canceled(error: js.Any): Boolean =
    !isNull(error) && (error.asInstanceOf[js.Dynamic].canceled: Any) == true
}

/** Reacting to a JavaScript promise inside one callback, as the devices need:
  * the reaction runs in the same turn the promise settles in.
  */
private[serial4s] object JsPromises {

  def onSettle[A](promise: js.Promise[A])(
      fulfilled: A => Unit,
      rejected: Any => Unit
  ): Unit = {
    val onFulfilled: js.Function1[A, Unit | js.Thenable[Unit]] =
      value => fulfilled(value)
    val onRejected: js.Function1[Any, Unit | js.Thenable[Unit]] =
      error => rejected(error)
    promise.`then`[Unit](onFulfilled, js.defined(onRejected))
    ()
  }
}
