package serial4s.web

import cats.effect.Async
import cats.syntax.all.*
import fs2.Chunk
import serial4s.backend.Device
import serial4s.errors.{ReadError, SystemError, WriteError}
import serial4s.interop.{JsBytes, JsErrors, JsPromises}

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array

/** A [[Device]] over an open Web Serial `SerialPort`.
  *
  * JavaScript runs on one thread, so the state here is plain: every change
  * happens inside one `delay` or one promise reaction.
  *
  * A read is one `reader.read()`. If the caller gives up waiting, the call is
  * left running and the next read takes its result, so no chunk is lost. A
  * write is one `writer.write()`; giving up on it does not take the bytes back.
  *
  * The errors are the Web Serial specification's (the `readable` and `writable`
  * attributes): `NetworkError` is the port going away, and after it the port
  * has no stream. A break, framing, parity or overrun error ends the read
  * stream, and the next read starts a new one.
  */
private[serial4s] final class WebSerialDevice[F[_]](port: js.Dynamic)(using
    F: Async[F]
) extends Device[F] {

  private var stopped: Boolean = false

  private var reader: js.Dynamic | Null = null
  private var writer: js.Dynamic | Null = null

  /** The `reader.read()` that has not been taken yet, if one is running or has
    * settled with nobody waiting.
    */
  private var pendingRead: js.Promise[js.Dynamic] | Null = null

  /** What [[shutdown]] wakes: every wait that is pending. */
  private val waiting = mutable.LinkedHashSet.empty[() => Unit]

  private def lost(error: Any): Boolean =
    JsErrors.name(error.asInstanceOf[js.Any]) == "NetworkError"

  private def cause(error: Any): SystemError =
    SystemError.JavaScript(
      JsErrors.name(error.asInstanceOf[js.Any]),
      JsErrors.message(error.asInstanceOf[js.Any])
    )

  /** The running read, or a new one. No stream is the port gone. */
  private def currentRead(): Either[ReadError, js.Promise[js.Dynamic]] =
    pendingRead match {
      case null =>
        val active: js.Dynamic | Null = reader match {
          case null =>
            val readable = port.readable
            if (JsErrors.isNull(readable)) null
            else {
              reader = readable.getReader()
              reader
            }
          case existing => existing
        }
        active match {
          case null => Left(ReadError.Disconnected)
          case r    =>
            val started =
              r.asInstanceOf[js.Dynamic]
                .read()
                .asInstanceOf[js.Promise[js.Dynamic]]
            pendingRead = started
            Right(started)
        }
      case running => Right(running.asInstanceOf[js.Promise[js.Dynamic]])
    }

  /** A stream that has failed or ended cannot be read again: let it go, so the
    * next read takes the port's new stream.
    */
  private def dropReader(): Unit = {
    reader match {
      case null => ()
      case r    => r.asInstanceOf[js.Dynamic].releaseLock()
    }
    reader = null
  }

  private def readResult(result: js.Dynamic): Either[ReadError, Chunk[Byte]] =
    if ((result.done: Any) == true) {
      dropReader()
      Left(if (stopped) ReadError.Closed else ReadError.Disconnected)
    } else
      Right(Chunk.array(JsBytes.copy(result.value.asInstanceOf[Uint8Array])))

  private def readFailure(error: Any): Either[ReadError, Chunk[Byte]] =
    if (stopped) Left(ReadError.Closed)
    else if (lost(error)) Left(ReadError.Disconnected)
    else {
      dropReader()
      Left(ReadError.Io(cause(error)))
    }

  def read: F[Either[ReadError, Chunk[Byte]]] =
    awaiting[ReadError, Chunk[Byte]](ReadError.Closed) {
      currentRead().map(promise =>
        (
          promise.asInstanceOf[js.Promise[Any]],
          (result: Any) => {
            pendingRead = null
            readResult(result.asInstanceOf[js.Dynamic])
          },
          (error: Any) => {
            pendingRead = null
            readFailure(error)
          }
        )
      )
    }

  def write(chunk: Chunk[Byte]): F[Either[WriteError, Unit]] =
    if (chunk.isEmpty)
      F.delay(if (stopped) Left(WriteError.Closed) else Right(()))
    else
      awaiting[WriteError, Unit](WriteError.Closed) {
        val active: js.Dynamic | Null = writer match {
          case null =>
            val writable = port.writable
            if (JsErrors.isNull(writable)) null
            else {
              writer = writable.getWriter()
              writer
            }
          case existing => existing
        }
        active match {
          case null => Left(WriteError.Disconnected)
          case w    =>
            val promise = w
              .asInstanceOf[js.Dynamic]
              .write(JsBytes.uint8Array(chunk.toArray))
              .asInstanceOf[js.Promise[Any]]
            Right(
              (
                promise,
                (_: Any) => Right(()),
                (error: Any) =>
                  if (stopped) Left(WriteError.Closed)
                  else if (lost(error)) Left(WriteError.Disconnected)
                  else Left(WriteError.Io(cause(error)))
              )
            )
        }
      }

  /** Waits for a promise that `start` makes, unless the device is stopped
    * first. Giving up on the wait leaves the promise alone.
    */
  private def awaiting[E, A](closed: E)(
      start: => Either[
        E,
        (js.Promise[Any], Any => Either[E, A], Any => Either[E, A])
      ]
  ): F[Either[E, A]] =
    F.async[Either[E, A]] { callback =>
      F.delay {
        if (stopped) {
          callback(Right(Left(closed)))
          None
        } else
          start match {
            case Left(error) =>
              callback(Right(Left(error)))
              None
            case Right((promise, fulfilled, rejected)) =>
              var active                  = true
              lazy val onStop: () => Unit = () => finish(Left(closed))
              def finish(result: => Either[E, A]): Unit =
                if (active) {
                  active = false
                  waiting -= onStop
                  callback(Right(result))
                }
              waiting += onStop
              JsPromises.onSettle(promise)(
                value => finish(fulfilled(value)),
                error => finish(rejected(error))
              )
              Some(F.delay {
                active = false
                waiting -= onStop
              })
          }
      }
    }

  def shutdown: F[Unit] =
    F.delay {
      stopped = true
      val wakes = waiting.toList
      waiting.clear()
      wakes.foreach(_())
    }

  /** Lets the streams go and closes the port, in the order the specification
    * needs: `close()` cancels the streams, which fails while a reader or a
    * writer holds them. A port that went away closes the same way. Nothing here
    * can fail the release. The streams are looked at when it runs, not when it
    * is built: they change as the port is used.
    */
  def release: F[Unit] = F.defer {
    def settled(promise: => js.Any): F[Unit] =
      F.fromPromise(F.delay(promise.asInstanceOf[js.Promise[Any]]))
        .void
        .handleError(_ => ())
    val cancelReader = reader match {
      case null => F.unit
      case r    =>
        val held = r.asInstanceOf[js.Dynamic]
        settled(held.cancel()) *> F.delay {
          held.releaseLock()
          reader = null
          pendingRead = null
        }
    }
    val releaseWriter = F.delay {
      writer match {
        case null => ()
        case w    => w.asInstanceOf[js.Dynamic].releaseLock()
      }
      writer = null
    }
    cancelReader.handleError(_ => ()) *> releaseWriter.handleError(_ => ()) *>
      settled(port.close())
  }
}
