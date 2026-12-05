package serial4s.node

import cats.effect.Async
import fs2.Chunk
import serial4s.backend.Device
import serial4s.errors.{ReadError, SystemError, WriteError}

import serial4s.interop.{JsBytes, JsErrors}

import scala.collection.mutable
import scala.scalajs.js

/** A [[Device]] over a node-serialport stream.
  *
  * JavaScript runs on one thread, so the state here is plain: every change
  * happens inside one `delay` or one callback, and nothing runs in between.
  *
  * A read takes what the stream holds, or waits for the stream to say it holds
  * more. Cancelling the wait removes the listener: the bytes stay in the
  * stream, so none is lost. A write hands the bytes to the stream and waits
  * until the binding has taken them. Cancelling that wait does not take them
  * back: they still go out, as bytes already handed to a kernel would.
  */
private[serial4s] final class NodeDevice[F[_]](port: NodePort)(using
    F: Async[F]
) extends Device[F] {

  private var stopped: Boolean = false

  /** What [[shutdown]] wakes: every wait that is pending. */
  private val waiting = mutable.LinkedHashSet.empty[() => Unit]

  /** The port went away under the stream: closed after an error, or torn down
    * after a failed write.
    */
  private def gone: Boolean = port.destroyed || !port.isOpen

  /** What a read can answer now, without waiting. */
  private def readNow(): Option[Either[ReadError, Chunk[Byte]]] =
    if (stopped) Some(Left(ReadError.Closed))
    else
      port.read() match {
        case null   => if (gone) Some(Left(ReadError.Disconnected)) else None
        case buffer =>
          Some(Right(Chunk.array(JsBytes.copy(buffer.asInstanceOf))))
      }

  def read: F[Either[ReadError, Chunk[Byte]]] =
    F.async[Either[ReadError, Chunk[Byte]]] { callback =>
      F.delay {
        readNow() match {
          case Some(result) =>
            callback(Right(result))
            None
          case None =>
            val wait = new ReadWait(result => callback(Right(result)))
            wait.listen()
            Some(F.delay(wait.stop()))
        }
      }
    }

  /** One read waiting for the stream: for more bytes, for the port to close, or
    * for [[shutdown]]. It listens again if the stream woke it with nothing.
    */
  private final class ReadWait(
      done: Either[ReadError, Chunk[Byte]] => Unit
  ) {
    private val wake: js.Function1[js.Any, Unit] = _ =>
      readNow() match {
        case Some(result) =>
          stop()
          done(result)
        case None => ()
      }

    private val wakeOnStop: () => Unit = () => wake(())

    def listen(): Unit = {
      port.on("readable", wake)
      port.on("close", wake)
      port.on("error", wake)
      waiting += wakeOnStop
    }

    def stop(): Unit = {
      port.removeListener("readable", wake)
      port.removeListener("close", wake)
      port.removeListener("error", wake)
      waiting -= wakeOnStop
    }
  }

  def write(chunk: Chunk[Byte]): F[Either[WriteError, Unit]] =
    if (chunk.isEmpty)
      F.delay(if (stopped) Left(WriteError.Closed) else Right(()))
    else
      F.async[Either[WriteError, Unit]] { callback =>
        F.delay {
          if (stopped) {
            callback(Right(Left(WriteError.Closed)))
            None
          } else if (gone) {
            callback(Right(Left(WriteError.Disconnected)))
            None
          } else {
            var pending                 = true
            lazy val onStop: () => Unit = () => finish(Left(WriteError.Closed))
            def finish(result: Either[WriteError, Unit]): Unit =
              if (pending) {
                pending = false
                waiting -= onStop
                callback(Right(result))
              }
            waiting += onStop
            port.write(
              NodeBytes.buffer(chunk.toArray),
              error => finish(writeOutcome(error))
            )
            Some(F.delay {
              pending = false
              waiting -= onStop
            })
          }
        }
      }

  /** A write's callback: `null` is success. A port closed under the write is
    * `Closed`; anything else is the port going away, as node-serialport itself
    * treats it (it closes the port on any other write error).
    */
  private def writeOutcome(error: js.Any): Either[WriteError, Unit] =
    if (JsErrors.isNull(error)) Right(())
    else if (stopped || JsErrors.canceled(error)) Left(WriteError.Closed)
    else if (gone) Left(WriteError.Disconnected)
    else
      Left(
        WriteError.Io(
          SystemError.JavaScript(JsErrors.name(error), JsErrors.message(error))
        )
      )

  def shutdown: F[Unit] =
    F.delay {
      stopped = true
      val wakes = waiting.toList
      waiting.clear()
      wakes.foreach(_())
    }
}
