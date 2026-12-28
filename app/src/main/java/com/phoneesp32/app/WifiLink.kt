@file:Suppress("DEPRECATION")

package com.phoneesp32.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phoneesp32.app.core.*
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL

/**
 * Opens a connection to a device on the local network. An ESP32 access point has no
 * internet, so Android would otherwise route the request over mobile data.
 */
fun openLocal(context: Context, url: URL): HttpURLConnection {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val prefix = url.host.substringBeforeLast('.') + "."
    val wifi = manager.allNetworks.firstOrNull { n ->
        manager.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            manager.getLinkProperties(n)?.linkAddresses?.any {
                it.address is Inet4Address && it.address.hostAddress?.startsWith(prefix) == true
            } == true
    }
    return (wifi?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
}

data class LanDevice(val name: String, val address: String)

class WifiUpdater(private val context: Context, private val settings: Settings, private val session: FirmwareSession) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    val found = mutableStateListOf<LanDevice>()
    var device by mutableStateOf<DeviceInfo?>(null)
        private set
    var address by mutableStateOf("")
    var searching by mutableStateOf(false)
        private set
    private var listener: NsdManager.DiscoveryListener? = null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private val timeout = Runnable { stop() }

    fun scan() {
        stop()
        found.clear()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onServiceFound(info: NsdServiceInfo) { main.post { pending.add(info); resolveNext() } }
            override fun onServiceLost(info: NsdServiceInfo) { main.post { found.removeAll { it.name == info.serviceName } } }
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                main.post { searching = false; session.status = Status.Failed; session.message = "Network search failed (code $code). Enter the address instead." }
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        runCatching { nsd.discoverServices("_pe32c._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
            .onSuccess {
                listener = l
                searching = true
                session.status = Status.Searching
                session.message = ""
                main.postDelayed(timeout, 12_000)
            }.onFailure { session.status = Status.Failed; session.message = it.message ?: "Network search failed" }
    }

    fun stop() {
        main.removeCallbacks(timeout)
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        if (searching && session.status == Status.Searching) {
            session.status = Status.Disconnected
            if (found.isEmpty()) session.message = "No device announced itself. Join its network, or type its address (access point mode: 192.168.4.1)."
        }
        searching = false
    }

    private fun resolveNext() {
        if (resolving) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) { main.post { resolving = false; resolveNext() } }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    val host = info.host?.hostAddress
                    if (host != null) {
                        val d = LanDevice(info.serviceName, "$host:${info.port}")
                        found.removeAll { it.name == d.name }
                        found.add(d)
                    }
                    resolving = false
                    resolveNext()
                }
            }
        })
    }

    private fun client(): WifiOta {
        val a = address.trim().removePrefix("http://").trimEnd('/')
        if (a.isEmpty()) fail("Choose a device or type its address")
        return WifiOta("http://$a", { openLocal(context, it) })
    }

    fun connect() {
        stop()
        session.run(Status.Connecting) {
            device = null
            val info = client().info()
            device = info
            status = Status.Connected
            message = "Connected to ${info.name} (${info.chip.label})"
            line(message)
        }
    }

    fun disconnect() {
        if (session.busy) return
        device = null
        session.status = Status.Disconnected
        session.message = ""
    }

    fun install() = session.run(Status.Flashing) {
        val plan = plan ?: fail("Import firmware first, and build it if it is source code")
        if (settings.deviceKey.isEmpty()) fail("Enter the device key set in the firmware")
        val result = client().install(plan, settings.deviceKey, { progress = it }, { status = Status.Verifying; progress = -1f })
        device = null
        if (result == OtaResult.VERIFIED) finished(Status.Completed, "The device restarted and is running the new firmware")
        else finished(Status.Unconfirmed, "The device accepted and checked the image, but did not report back after restarting. Check the board.")
    }
}
