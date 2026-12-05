package serial4s.node

import scala.scalajs.js

/** A node-serialport binding the test drives: one port, whose pending read can
  * be failed as a USB adapter that is pulled out fails it. node-serialport's
  * own mock cannot do that. The interface is `@serialport/bindings-interface`
  * 1.2's `BindingInterface` and `BindingPortInterface`.
  */
final class ScriptedBinding {

  private var pendingRead: Option[js.Function1[scala.Any, scala.Any]] = None

  private val port = new ScriptedBinding.Port(this)

  /** Fails the pending read with an I/O error, not marked as cancelled. */
  def unplug(): Unit = {
    val reject = pendingRead
    pendingRead = None
    reject.foreach(_(new js.Error("EIO: i/o error, read")))
  }

  private[node] def waitForData(
      reject: js.Function1[scala.Any, scala.Any]
  ): Unit = pendingRead = Some(reject)

  private[node] def closed(): Unit = {
    val reject = pendingRead
    pendingRead = None
    val canceled = new js.Error("port is closed")
    canceled.asInstanceOf[js.Dynamic].canceled = true
    reject.foreach(_(canceled))
  }

  /** The binding object node-serialport calls. */
  private val binding: js.Object = js.Dynamic.literal(
    list = () => js.Promise.resolve[js.Array[js.Any]](js.Array()),
    open = (_: js.Any) => js.Promise.resolve[ScriptedBinding.Port](port)
  )

  /** A class with `SerialPort`'s constructor: a `SerialPortStream` over this
    * binding. A plain `function` (not an arrow), so `new` can call it, and a
    * constructor that returns an object makes that object the result.
    */
  val portClass: js.Dynamic = {
    val construct: js.ThisFunction1[js.Any, js.Dynamic, js.Any] =
      (_: js.Any, options: js.Dynamic) => {
        options.binding = binding
        js.Dynamic.newInstance(NodeSerialPort.streamClass)(options)
      }
    val dynamic = construct.asInstanceOf[js.Dynamic]
    dynamic.list = () => js.Promise.resolve[js.Array[js.Any]](js.Array())
    dynamic
  }
}

object ScriptedBinding {

  /** The port. JavaScript passes arguments by position, so the methods leave
    * out the ones they ignore.
    */
  private final class Port(owner: ScriptedBinding) extends js.Object {

    var isOpen: Boolean = true

    val openOptions: js.Object = js.Dynamic.literal()

    def read(): js.Promise[js.Any] =
      new js.Promise[js.Any]((_, reject) => owner.waitForData(reject))

    def write(): js.Promise[Unit] = js.Promise.resolve[Unit](())

    def close(): js.Promise[Unit] = {
      isOpen = false
      owner.closed()
      js.Promise.resolve[Unit](())
    }

    def update(): js.Promise[Unit] =
      js.Promise.resolve[Unit](())

    def set(): js.Promise[Unit] = js.Promise.resolve[Unit](())

    def get(): js.Promise[js.Any] =
      js.Promise.resolve[js.Any](
        js.Dynamic.literal(cts = false, dsr = false, dcd = false)
      )

    def flush(): js.Promise[Unit] = js.Promise.resolve[Unit](())

    def drain(): js.Promise[Unit] = js.Promise.resolve[Unit](())
  }
}
