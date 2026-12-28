package auto.phone.sdk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.wireless.AA_WIRELESS_UUID
import net.prototux.aare.aap.wireless.JoinResult
import net.prototux.aare.aap.wireless.WifiCredentials
import net.prototux.aare.aap.wireless.WifiSecurity
import net.prototux.aare.aap.wireless.WirelessBootstrap
import java.io.IOException
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

@SuppressLint("MissingPermission") // The host grants the route's runtime permissions.
internal fun wirelessRoute(
    context: Context,
    device: BluetoothDevice,
    options: WirelessBootstrap.Options,
): ProjectionRoute = ProjectionRoute(ProjectionRoute.Kind.WIRELESS, true) { resources ->
    if (device.bondState != BluetoothDevice.BOND_BONDED) {
        throw SecurityException("Pair with the head unit before starting wireless projection")
    }
    val bluetooth = device.createRfcommSocketToServiceRecord(UUID.fromString(AA_WIRELESS_UUID))
    resources.add { bluetooth.close() }
    bluetooth.connect()
    var lease: WifiLease? = null
    val endpoint = CompletableFuture<WirelessEndpoint>()
    val manager = context.getSystemService(ConnectivityManager::class.java)
        ?: throw IOException("Android connectivity service is unavailable")
    val instanceId = options.instanceId ?: wirelessInstanceId(context)
    val bootstrap = WirelessBootstrap(
        bluetooth.inputStream, bluetooth.outputStream,
        object : WirelessBootstrap.Listener {
            override fun connectWifi(credentials: WifiCredentials): JoinResult {
                val wifi = joinAccessPoint(manager, credentials, resources)
                lease = wifi
                return JoinResult.Joined(wifi.address, wifi.gateway)
            }

            override fun onReady(ip: String, port: Int) {
                if (port !in 1..65535) throw IOException("head unit advertised an invalid port")
                endpoint.complete(WirelessEndpoint(checkNotNull(lease).network, ip, port))
            }
        },
        SilentLog, options.copy(
            holdLink = true,
            instanceId = instanceId,
            deviceName = options.deviceName ?: Build.MODEL,
            deviceSerial = options.deviceSerial ?: instanceId,
        ),
    )
    resources.add { bootstrap.close() }
    val worker = thread(start = false, name = "aa-sdk-wpp", isDaemon = true) {
        try {
            bootstrap.run()
        } catch (error: Exception) {
            endpoint.completeExceptionally(error)
        }
    }
    resources.add { worker.interrupt() }
    worker.start()
    val target = try {
        endpoint.get()
    } catch (error: ExecutionException) {
        throw (error.cause ?: error)
    }
    val transport = connectTcp(target.host, target.port, target.network, 10_000, resources)
    if (!bootstrap.sessionConnected()) throw IOException("the head unit restarted its wireless setup")
    transport
}

private fun wirelessInstanceId(context: Context): String {
    val preferences = context.getSharedPreferences("android-auto-wireless", Context.MODE_PRIVATE)
    return synchronized(preferences) {
        preferences.getString("installation-id", null) ?: UUID.randomUUID().toString().also {
            check(preferences.edit().putString("installation-id", it).commit())
        }
    }
}

private data class WirelessEndpoint(val network: Network, val host: String, val port: Int)

private data class WifiLease(val network: Network, val address: String, val gateway: String?)

@SuppressLint("MissingPermission")
private fun joinAccessPoint(
    manager: ConnectivityManager,
    credentials: WifiCredentials,
    resources: AttemptResources,
): WifiLease {
    val specifier = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid)
    credentials.bssid?.let { specifier.setBssid(MacAddress.fromString(it)) }
    when (credentials.security) {
        WifiSecurity.OPEN -> Unit
        WifiSecurity.WPA2_PERSONAL, WifiSecurity.WPA2_WPA3_PERSONAL -> specifier.setWpa2Passphrase(credentials.password)
        WifiSecurity.WPA3_PERSONAL -> specifier.setWpa3Passphrase(credentials.password)
        WifiSecurity.UNSUPPORTED -> throw IOException("unsupported head-unit Wi-Fi security")
    }
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .setNetworkSpecifier(specifier.build())
        .build()
    val connected = CompletableFuture<WifiLease>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val address = properties.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: return
            val gateway = properties.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
            connected.complete(WifiLease(network, address, gateway))
        }

        override fun onUnavailable() {
            connected.completeExceptionally(IOException("head-unit Wi-Fi unavailable or request declined"))
        }

        override fun onLost(network: Network) {
            if (connected.isDone && !connected.isCompletedExceptionally && connected.getNow(null)?.network == network) {
                resources.close()
            }
        }
    }
    manager.requestNetwork(request, callback, 40_000)
    resources.add { manager.unregisterNetworkCallback(callback) }
    return try {
        connected.get(41, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw IOException("timed out joining head-unit Wi-Fi", e)
    } catch (e: ExecutionException) {
        throw (e.cause ?: e)
    }
}
