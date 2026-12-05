package serial4s.web

/** What a Web Serial port is called here. The API gives a port no path: only
  * what `getInfo()` says (Web Serial, "getInfo() method"), the USB vendor and
  * product, or the Bluetooth service class. The name is made from that, and
  * ports with the same name are numbered in the order `getPorts()` returns
  * them: `usb:2341:0043`, then `usb:2341:0043#2`.
  *
  * A name stays the same while the same ports are granted and plugged in. Two
  * identical adapters can swap numbers when they are plugged in again.
  */
private[serial4s] object WebSerialNames {

  /** What `getInfo()` reported, as plain values. */
  final case class Info(
      usbVendorId: Option[Int],
      usbProductId: Option[Int],
      bluetoothServiceClassId: Option[String]
  )

  private def hex(id: Int): String = f"${id & 0xffff}%04x"

  def base(info: Info): String =
    (info.usbVendorId, info.bluetoothServiceClassId) match {
      case (Some(vendor), _) =>
        s"usb:${hex(vendor)}:${info.usbProductId.fold("????")(hex)}"
      case (None, Some(service)) => s"bluetooth:$service"
      case (None, None)          => "serial"
    }

  /** The names of `ports`, in the same order. */
  def all(ports: List[Info]): List[String] =
    ports
      .foldLeft((Map.empty[String, Int], List.empty[String])) {
        case ((seen, names), info) =>
          val name  = base(info)
          val count = seen.getOrElse(name, 0) + 1
          val full  = if (count == 1) name else s"$name#$count"
          (seen.updated(name, count), full :: names)
      }
      ._2
      .reverse
}
