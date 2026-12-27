@file:Suppress("DEPRECATION", "MissingPermission")

package com.phoneesp32.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.UUID

fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

@Composable
fun rememberPermissions(vararg names: String, then: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) then()
    }
    return { if (names.all { context.granted(it) }) then() else launcher.launch(arrayOf(*names)) }
}

val locationPermissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

private val blePermissions =
    if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, *locationPermissions)
    else locationPermissions

data class Network(val ssid: String, val bssid: String, val rssi: Int, val frequency: Int)

fun channel(mhz: Int) = when {
    mhz == 2484 -> 14
    mhz in 2412..2472 -> (mhz - 2407) / 5
    mhz in 5000..5895 -> (mhz - 5000) / 5
    mhz > 5950 -> (mhz - 5950) / 5
    else -> 0
}

class WifiTools(private val context: Context, private val store: Store) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val networks = mutableStateListOf<Network>()
    var message by mutableStateOf("")

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            read(intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false))
        }
    }

    fun listen() = ContextCompat.registerReceiver(
        context, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED
    )

    fun stop() = runCatching { context.unregisterReceiver(receiver) }

    fun scan() {
        message = if (wifi.startScan()) "Scanning…" else {
            read(false)
            "Android refused a new scan (it limits how often). Showing cached results."
        }
    }

    private fun read(fresh: Boolean) {
        runCatching { wifi.scanResults }.onSuccess { results ->
            networks.clear()
            networks.addAll(results.sortedByDescending { it.level }.map { Network(it.SSID.ifEmpty { "(hidden)" }, it.BSSID, it.level, it.frequency) })
            message = "${networks.size} networks" + if (fresh) "" else " (cached)"
            if (results.isEmpty()) message += ". Check that Location is switched on."
            if (fresh) store.log("wifi", "Scan: ${networks.size} networks; " + networks.take(5).joinToString { "${it.ssid} ${it.rssi}dBm" })
        }.onFailure { message = "Scan needs the location permission" }
    }

    fun status(): List<Pair<String, String>> {
        val network = connectivity.activeNetwork
        val caps = connectivity.getNetworkCapabilities(network)
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
            return listOf("Wi-Fi" to if (wifi.isWifiEnabled) "Not connected" else "Off")
        val info = wifi.connectionInfo
        val ssid = info.ssid.trim('"').takeIf { it != "<unknown ssid>" } ?: "Hidden (grant location)"
        return listOf(
            "Wi-Fi" to "Connected",
            "SSID" to ssid,
            "Signal" to "${info.rssi} dBm",
            "Frequency" to "${info.frequency} MHz (channel ${channel(info.frequency)})",
            "Link speed" to "${info.linkSpeed} Mbps",
            "IP" to (connectivity.getLinkProperties(network)?.linkAddresses?.joinToString { it.address.hostAddress ?: "" } ?: "?"),
            "5 GHz supported" to if (wifi.is5GHzBandSupported) "Yes" else "No"
        )
    }
}

class Ble(private val context: Context, private val store: Store) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val main = Handler(Looper.getMainLooper())
    val found = mutableStateMapOf<String, Pair<String, Int>>()
    val characteristics = mutableStateListOf<BluetoothGattCharacteristic>()
    val saved = mutableStateListOf<String>().apply { addAll(store.get("ble")) }
    var message by mutableStateOf("")
    var scanning by mutableStateOf(false)
    var connected by mutableStateOf<String?>(null)
    var lines by mutableIntStateOf(0)
    private var gatt: BluetoothGatt? = null
    private val stopLater = Runnable { stopScan() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: "(no name)"
            found[result.device.address] = name to result.rssi
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            message = "Scan failed (code $errorCode)"
        }
    }

    fun startScan() {
        val adapter = manager.adapter
        if (adapter?.isEnabled != true) {
            message = "Turn Bluetooth on first"
            return
        }
        runCatching {
            stopScan()
            found.clear()
            adapter.bluetoothLeScanner.startScan(scanCallback)
            scanning = true
            message = "Scanning for 12 seconds…"
            main.postDelayed(stopLater, 12_000)
        }.onFailure { message = it.message ?: "Scan failed" }
    }

    fun stopScan() {
        main.removeCallbacks(stopLater)
        if (!scanning) return
        scanning = false
        runCatching { manager.adapter.bluetoothLeScanner.stopScan(scanCallback) }
        message = "Found ${found.size} devices"
        store.log("ble", "Scan found ${found.size} devices")
    }

    private fun log(text: String) = main.post {
        message = text
        store.log("ble", text)
        lines++
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                log("Connected ${g.device.address}")
                g.discoverServices()
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                main.post { disconnect() }
                log("Disconnected (status $status)")
            }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                characteristics.clear()
                characteristics.addAll(g.services.flatMap { it.characteristics })
            }
        }
        @Deprecated("Needed below Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            log("Read ${short(c.uuid)}: ${render(c.value)}")
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            log("Write ${short(c.uuid)}: " + if (status == BluetoothGatt.GATT_SUCCESS) "OK" else "failed ($status)")
        }
        @Deprecated("Needed below Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            log("Notify ${short(c.uuid)}: ${render(c.value)}")
        }
    }

    private fun render(data: ByteArray?): String {
        if (data == null) return "(empty)"
        val hex = data.joinToString(" ") { "%02X".format(it) }
        val text = String(data).filter { !it.isISOControl() }
        return "$hex  \"$text\""
    }

    fun connect(address: String) {
        stopScan()
        disconnect()
        runCatching {
            val device = manager.adapter.getRemoteDevice(address)
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            connected = address
            message = "Connecting…"
            if (address !in saved) {
                saved.add(address)
                store.put("ble", saved.toSet())
            }
        }.onFailure { message = it.message ?: "Connection failed" }
    }

    fun forget(address: String) {
        saved.remove(address)
        store.put("ble", saved.toSet())
    }

    fun disconnect() {
        runCatching { gatt?.disconnect(); gatt?.close() }
        gatt = null
        connected = null
        characteristics.clear()
    }

    fun read(c: BluetoothGattCharacteristic) {
        if (gatt?.readCharacteristic(c) != true) log("Read could not start")
    }

    fun write(c: BluetoothGattCharacteristic, text: String) {
        c.value = text.toByteArray()
        if (gatt?.writeCharacteristic(c) != true) log("Write could not start")
    }

    fun subscribe(c: BluetoothGattCharacteristic) {
        val g = gatt ?: return
        g.setCharacteristicNotification(c, true)
        val config = c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (config == null) return
        config.value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0)
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        g.writeDescriptor(config)
        log("Subscribed ${short(c.uuid)}")
    }
}

fun short(uuid: UUID): String {
    val s = uuid.toString()
    return if (s.endsWith("-0000-1000-8000-00805f9b34fb")) "0x" + s.substring(4, 8).uppercase() else s.take(8)
}

@Composable
fun WifiScreen(wifi: WifiTools, store: Store, server: WebServer, back: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(wifi) {
        wifi.listen()
        onPauseOrDispose { wifi.stop() }
    }
    val scan = rememberPermissions(*locationPermissions) { wifi.scan(); tick++ }
    Page("Wi-Fi", back, store) {
        Panel {
            remember(tick, wifi.message) { wifi.status() }.forEach { (k, v) -> Text("$k: $v") }
            TextButton({ tick++ }) { Text("Refresh status") }
        }
        Action("Scan networks", onClick = scan)
        if (wifi.message.isNotEmpty()) Note(wifi.message)
        wifi.networks.take(30).forEach {
            Panel {
                Text("${it.ssid}  ${it.rssi} dBm")
                Note("${it.bssid} • ${it.frequency} MHz • channel ${channel(it.frequency)}")
            }
        }
        ServerPanel(server)
        Text("Saved history", color = Cyan)
        remember(tick, wifi.message, store.status) { store.history("wifi") }.forEach { Note(it) }
    }
}

@Composable
fun BluetoothScreen(ble: Ble, store: Store, back: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val scan = rememberPermissions(*blePermissions) { ble.startScan() }
    var target by remember { mutableStateOf("") }
    val connect = rememberPermissions(*blePermissions) { ble.connect(target) }
    Page("Bluetooth LE", back, store) {
        Action(if (ble.scanning) "Stop scan" else "Scan BLE devices") { if (ble.scanning) ble.stopScan() else scan() }
        Note(ble.message)
        if (ble.connected != null) {
            Text("Device ${ble.connected}", color = Green)
            Action("Disconnect") { ble.disconnect() }
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("Text to write") })
            ble.characteristics.forEach { c ->
                val p = c.properties
                Panel {
                    Text("Service ${short(c.service.uuid)} • Char ${short(c.uuid)}", fontSize = 13.sp)
                    Row {
                        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) TextButton({ ble.read(c) }) { Text("Read") }
                        if (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                            TextButton({ ble.write(c, input) }) { Text("Write") }
                        if (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
                            TextButton({ ble.subscribe(c) }) { Text("Subscribe") }
                    }
                }
            }
        }
        if (ble.saved.isNotEmpty()) Text("Saved devices", color = Cyan)
        ble.saved.toList().forEach { address ->
            Row {
                TextButton({ target = address; connect() }) { Text("Connect $address") }
                TextButton({ ble.forget(address) }) { Text("Forget", color = Red) }
            }
        }
        ble.found.entries.sortedByDescending { it.value.second }.take(40).forEach { (address, info) ->
            Action("${info.first}  ${info.second} dBm\n$address") { target = address; connect() }
        }
        Text("Communication log", color = Cyan)
        remember(ble.lines, ble.scanning) { store.history("ble") }.forEach { Note(it) }
    }
}

@Composable
fun RfScreen(wifi: WifiTools, ble: Ble, store: Store, back: () -> Unit) {
    LifecycleResumeEffect(wifi) {
        wifi.listen()
        onPauseOrDispose { wifi.stop() }
    }
    val scanWifi = rememberPermissions(*locationPermissions) { wifi.scan() }
    val scanBle = rememberPermissions(*blePermissions) { ble.startScan() }
    Page("RF Monitor", back, store) {
        Note("Receive-only. This shows signal strength the phone's radios report. It is not a spectrum analyzer and cannot see non-Wi-Fi, non-Bluetooth signals.")
        Action("Scan Wi-Fi", onClick = scanWifi)
        Action("Scan BLE advertisements", onClick = scanBle)
        Note(wifi.message)
        Text("Strongest Wi-Fi per channel", color = Cyan)
        wifi.networks.groupBy { channel(it.frequency) to it.frequency }.entries.sortedBy { it.key.second }.forEach { (key, list) ->
            val best = list.maxOf { it.rssi }
            Text("Channel ${key.first} (${key.second} MHz): $best dBm, ${list.size} AP", fontSize = 13.sp)
            LinearProgressIndicator(progress = { ((best + 100) / 70f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
        Text("BLE advertisements", color = Cyan)
        ble.found.entries.sortedByDescending { it.value.second }.take(20).forEach { (address, info) ->
            Text("${info.first} $address: ${info.second} dBm", fontSize = 13.sp)
            LinearProgressIndicator(progress = { ((info.second + 100) / 70f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun RepeaterScreen(store: Store, back: () -> Unit) {
    val context = LocalContext.current
    var result by remember { mutableStateOf<List<String>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    fun open(intent: Intent) = runCatching { context.startActivity(intent) }.isSuccess
    Page("Repeater / Hotspot", back, store) {
        Action("Run compatibility test") {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val concurrent = when {
                Build.VERSION.SDK_INT < 30 -> "Unknown (needs Android 11+ to check)"
                wifi.isStaApConcurrencySupported -> "Reported as supported"
                else -> "Not supported"
            }
            result = listOf(
                "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
                "Wi-Fi client + hotspot at once: $concurrent"
            )
            store.log("repeater", result.joinToString("; "))
        }
        result.forEach { Text(it) }
        Action("Open hotspot & tethering settings") {
            val tether = Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings")
            if (!open(tether) && !open(Intent(Settings.ACTION_WIRELESS_SETTINGS))) message = "Open Settings > Hotspot manually"
        }
        Note(message)
        Note("This app cannot turn the phone into a true Wi-Fi repeater. Android only lets you switch on hotspot sharing yourself. Some phones can share a Wi-Fi connection through the hotspot; a support result above does not guarantee it. Client lists and data usage are shown in Android settings, not here.")
    }
}
