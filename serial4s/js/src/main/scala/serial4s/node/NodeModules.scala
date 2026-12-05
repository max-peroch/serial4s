package serial4s.node
import serial4s.interop.JsErrors

import scala.scalajs.js

/** Finds a Node package at run time, whatever module kind the program was
  * linked as. The library does not import `serialport` statically: a program
  * for the browser must link without it.
  *
  * `require` where the program has one (CommonJS); otherwise Node's
  * `module.createRequire` (Node 20.16 and 22.3 or newer), resolving from the
  * working directory, as a program run from its own folder expects.
  */
private[serial4s] object NodeModules {

  def isNode: Boolean =
    js.typeOf(js.Dynamic.global.process) != "undefined" &&
      !js.isUndefined(js.Dynamic.global.process.versions) &&
      !js.isUndefined(js.Dynamic.global.process.versions.node)

  private def requireFunction: Either[String, js.Dynamic] =
    if (js.typeOf(js.Dynamic.global.require) == "function")
      Right(js.Dynamic.global.require)
    else if (
      js.typeOf(js.Dynamic.global.process.getBuiltinModule) == "function"
    ) {
      val process = js.Dynamic.global.process
      val module  = process.getBuiltinModule("module")
      val path    = process.getBuiltinModule("path")
      Right(module.createRequire(path.join(process.cwd(), "index.js")))
    } else
      Left(
        "this Node has neither require nor process.getBuiltinModule (Node 20.16 or 22.3 and newer)"
      )

  /** `require(name)`, or why it failed. */
  def load(name: String): Either[String, js.Dynamic] =
    if (!isNode) Left("not running on Node.js")
    else
      requireFunction.flatMap { require =>
        try Right(require(name))
        catch {
          case js.JavaScriptException(error) =>
            Left(s"cannot load $name: ${JsErrors.message(error.asInstanceOf)}")
        }
      }
}
