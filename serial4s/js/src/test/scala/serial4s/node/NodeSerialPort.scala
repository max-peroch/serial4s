package serial4s.node

import scala.scalajs.js

/** The `serialport` package the tests run against (see package.json). */
private[serial4s] object NodeSerialPort {

  lazy val module: js.Dynamic =
    NodeModules
      .load("serialport")
      .fold(reason => throw new IllegalStateException(reason), identity)

  def mockClass: js.Dynamic = module.SerialPortMock

  /** `MockBinding`: its ports exist once created, and reset between tests. */
  def mock: js.Dynamic = module.SerialPortMock.binding

  /** `SerialPortStream`: the stream class over any binding. */
  lazy val streamClass: js.Dynamic =
    NodeModules
      .load("@serialport/stream")
      .fold(reason => throw new IllegalStateException(reason), identity)
      .SerialPortStream
}
