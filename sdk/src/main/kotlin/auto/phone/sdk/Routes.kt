package auto.phone.sdk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.net.Network
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.wireless.AA_WIRELESS_UUID
import net.prototux.aare.aap.wireless.WirelessBootstrap
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Socket

/** A reusable route. Each session attempt opens and owns a fresh connection. */
class ProjectionRoute internal constructor(
    val kind: Kind,
    internal val sendPings: Boolean,
    internal val open: (AttemptResources) -> Transport,
) {
    enum class Kind { USB, TCP, WIRELESS, CUSTOM }
}

object Routes {
    /** Attached Android Auto accessories, including ones awaiting USB permission. */
    fun usbAccessories(manager: UsbManager): List<UsbAccessory> =
        manager.accessoryList.orEmpty().filter {
            it.model == "Android Auto" || it.model == "Android Open Automotive Protocol"
        }

    /** The host asks for USB permission via UsbManager before starting the session. */
    fun usb(manager: UsbManager, accessory: UsbAccessory): ProjectionRoute =
        ProjectionRoute(ProjectionRoute.Kind.USB, false) { resources ->
            if (!manager.hasPermission(accessory)) throw SecurityException("USB accessory permission is required")
            val fd = manager.openAccessory(accessory) ?: throw IOException("USB accessory is unavailable")
            resources.add { fd.close() }
            object : Transport {
                override val name = "USB accessory"
                // FrameReader reads into a full transfer buffer. Buffer writes so that each
                // FrameWriter.flush() sends the header and body together to the USB endpoint.
                override val input = FileInputStream(fd.fileDescriptor)
                override val output = BufferedOutputStream(FileOutputStream(fd.fileDescriptor), 64 * 1024)
                override fun close() = resources.close()
            }
        }

    /** Connect to a head unit or bench receiver already reachable over TCP. */
    fun tcp(host: String, port: Int = 5277, network: Network? = null, timeoutMs: Int = 10_000): ProjectionRoute {
        require(host.isNotBlank() && port in 1..65535 && timeoutMs > 0)
        return ProjectionRoute(ProjectionRoute.Kind.TCP, true) { resources ->
            connectTcp(host, port, network, timeoutMs, resources)
        }
    }

    /** The device must already be bonded. Call from an app that can request a local Wi-Fi network. */
    fun wireless(
        context: Context,
        device: BluetoothDevice,
        options: WirelessBootstrap.Options = WirelessBootstrap.Options(),
    ): ProjectionRoute = wirelessRoute(context.applicationContext, device, options)

    /**
     * Returns bonded devices known by Android to advertise the Android Auto UUID. The
     * platform may have no cached UUIDs immediately after pairing. A selected bonded
     * device can also be passed to [wireless] directly.
     */
    @SuppressLint("MissingPermission")
    fun bondedWirelessHeadUnits(context: Context): List<BluetoothDevice> {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return adapter.bondedDevices.filter { device ->
            device.uuids.orEmpty().any { it.uuid.toString() == AA_WIRELESS_UUID }
        }
    }

    /** The factory runs on a worker and must honor interruption or use bounded waits. */
    fun custom(sendPings: Boolean = false, factory: () -> Transport): ProjectionRoute =
        ProjectionRoute(ProjectionRoute.Kind.CUSTOM, sendPings) { resources ->
            factory().also { transport -> resources.add { transport.close() } }
        }
}

internal fun connectTcp(
    host: String,
    port: Int,
    network: Network?,
    timeoutMs: Int,
    resources: AttemptResources,
): Transport {
    val socket = network?.socketFactory?.createSocket() ?: Socket()
    resources.add { socket.close() }
    val address = network?.getByName(host)?.let { InetSocketAddress(it, port) } ?: InetSocketAddress(host, port)
    socket.connect(address, timeoutMs)
    return SocketTransport(socket)
}

/** Each resource is released once, in reverse acquisition order, including on connection cancellation. */
internal class AttemptResources : Closeable {
    private val releases = ArrayDeque<() -> Unit>()
    private var closed = false

    fun add(release: () -> Unit) {
        synchronized(this) {
            if (!closed) {
                releases.addFirst(release)
                return
            }
        }
        runCatching(release)
        throw InterruptedIOException("connection attempt cancelled")
    }

    override fun close() {
        val actions = synchronized(this) {
            if (closed) return
            closed = true
            releases.toList().also { releases.clear() }
        }
        actions.forEach { runCatching(it) }
    }

    fun own(transport: Transport): Transport = object : Transport by transport {
        override fun close() = this@AttemptResources.close()
    }
}
