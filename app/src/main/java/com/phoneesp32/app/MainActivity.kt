package com.phoneesp32.app

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Virtual GPIO state. Changes are saved and restored automatically. */
class Board(private val store: Store) {
    val pins = List(40) { Pin(it) }
    var version by mutableIntStateOf(0)
        private set

    init {
        store.get("pins").forEach { entry ->
            val (n, duty) = entry.split(':').map { it.toInt() }
            pins[n].setOutput(true)
            pins[n].pwm(duty)
        }
    }

    fun change(action: () -> Unit) {
        action()
        version++
        store.put("pins", pins.filter { it.output }.map { "${it.number}:${it.duty}" }.toSet())
    }
}

/** Small HTTP dashboard for the virtual pins. Requires the random key in the URL. Runs only while the app is open. */
class WebServer(private val board: Board) {
    private val main = Handler(Looper.getMainLooper())
    private var socket: ServerSocket? = null
    var address by mutableStateOf<String?>(null)
    var message by mutableStateOf("")

    fun start() {
        stop()
        runCatching {
            val server = ServerSocket(8080)
            val key = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            socket = server
            val ip = NetworkInterface.getNetworkInterfaces().toList().filter { it.name.startsWith("wlan") || it.name.startsWith("ap") }
                .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.hostAddress ?: "127.0.0.1"
            address = "http://$ip:8080/?key=$key"
            message = ""
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: continue
                    thread(isDaemon = true) { runCatching { client.use { serve(it, key) } } }
                }
            }
        }.onFailure { message = "Server failed: ${it.message}" }
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
        address = null
    }

    private fun serve(client: Socket, key: String) {
        client.soTimeout = 5000
        val line = client.getInputStream().bufferedReader().readLine() ?: return
        val parts = line.split(' ')
        if (parts.size < 2) return
        val path = parts[1].substringBefore('?')
        val query = parts[1].substringAfter('?', "").split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
        fun reply(code: String, type: String, body: String) {
            val bytes = body.toByteArray()
            val out = client.getOutputStream()
            out.write("HTTP/1.1 $code\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
        }
        if (query["key"] != key) return reply("403 Forbidden", "text/plain", "Wrong or missing key")
        if (parts[0] == "POST" && path.startsWith("/api/pins/")) {
            val pin = path.substringAfterLast('/').toIntOrNull()?.let { board.pins.getOrNull(it) }
                ?: return reply("404 Not Found", "text/plain", "No such pin")
            val high = query["high"] == "1"
            val done = CountDownLatch(1)
            main.post { board.change { if (!pin.output) pin.setOutput(true); pin.write(high) }; done.countDown() }
            done.await(2, TimeUnit.SECONDS)
        }
        if (path.startsWith("/api/")) {
            val json = board.pins.joinToString(",", "[", "]") { "{\"pin\":${it.number},\"output\":${it.output},\"high\":${it.high},\"duty\":${it.duty}}" }
            return reply("200 OK", "application/json", json)
        }
        reply("200 OK", "text/html", PAGE)
    }
}

private const val PAGE = """<!doctype html><meta name="viewport" content="width=device-width">
<style>body{background:#030814;color:#fff;font:16px sans-serif}button{margin:4px;padding:12px;width:90px;border-radius:10px}.on{background:#22c55e}</style>
<h2>PhoneESP32 virtual GPIO</h2><p>Simulated pins only.</p><div id="p"></div>
<script>const q=location.search;async function load(u,m){const r=await fetch(u||'/api/pins'+q,{method:m||'GET'});const d=await r.json();
p.innerHTML='';d.slice(0,34).forEach(x=>{const b=document.createElement('button');b.textContent='GPIO '+x.pin;b.className=x.high?'on':'';
b.onclick=()=>load('/api/pins/'+x.pin+q+'&high='+(x.high?0:1),'POST');p.appendChild(b)})}load();setInterval(load,3000)</script>"""

@Composable
fun ServerPanel(server: WebServer) = Panel {
    Text("Local web dashboard", color = Cyan)
    val address = server.address
    if (address != null) Text(address, color = Green)
    Action(if (address == null) "Start web server" else "Stop web server") { if (address == null) server.start() else server.stop() }
    Note("Anyone on your network with this link can switch the virtual pins. Plain HTTP; use on trusted networks. WebSocket is not supported yet.")
    if (server.message.isNotEmpty()) Note(server.message)
}

@Composable
private fun PinList(board: Board) {
    val version = board.version
    board.pins.forEach { pin ->
        Panel {
            // Reading version keeps each card in step with the pin it shows.
            val state = version.let { Triple(pin.output, pin.high, pin.duty) }
            val (output, high, duty) = state
            Text("GPIO ${pin.number} ${if (high) "● HIGH" else "○ LOW"}", color = if (high) Green else Cyan, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (pin.inputOnly) "Input only  " else "Output  ")
                Switch(output, { on -> board.change { pin.setOutput(on) } }, enabled = !pin.inputOnly)
                Text("   High  ")
                Switch(high, { on -> board.change { if (pin.output) pin.write(on) else pin.drive(on) } })
            }
            if (output) {
                Text("PWM $duty/255", fontSize = 12.sp)
                Slider(duty.toFloat(), { v -> board.change { pin.pwm(v.toInt()) } }, valueRange = 0f..255f)
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private lateinit var workspace: Workspace
    private lateinit var board: Board
    private lateinit var server: WebServer
    private lateinit var wifi: WifiTools
    private lateinit var ble: Ble
    private lateinit var usb: Usb
    private var screen by mutableStateOf("home")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        store = Store(this)
        workspace = Workspace(this, store)
        board = Board(store)
        server = WebServer(board)
        wifi = WifiTools(this, store)
        ble = Ble(this, store)
        usb = Usb(this, store)
        // Restore the last session.
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        screen = prefs.getString("screen", "home")!!
        prefs.getString("project", null)?.let { java.io.File(it).takeIf { f -> f.isDirectory }?.let { f -> workspace.project = f } }
        prefs.getString("file", null)?.let { java.io.File(it).takeIf { f -> f.isFile }?.let { f -> workspace.open(f) } }
        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize(), color = Navy) {
                    Box(Modifier.safeDrawingPadding()) { Content() }
                }
            }
        }
    }

    @Composable
    private fun Content() {
        val home = { screen = "home" }
        BackHandler(screen != "home") { screen = "home" }
        when (screen) {
            "projects" -> ProjectsScreen(workspace, store, home) { screen = "editor" }
            "editor" -> EditorScreen(workspace, store) { screen = "projects" }
            "gpio" -> Page("GPIO (simulated)", home, store) {
                Note("No real voltage is produced: the phone has no GPIO pins.")
                PinList(board)
            }
            "wifi" -> WifiScreen(wifi, store, server, home)
            "bluetooth" -> BluetoothScreen(ble, store, home)
            "rf" -> RfScreen(wifi, ble, store, home)
            "repeater" -> RepeaterScreen(store, home)
            "sensors" -> SensorsScreen(store, home)
            "usb" -> UsbScreen(usb, store, home)
            "dashboard" -> Page("IoT Dashboard", home, store) {
                val version = board.version
                Panel {
                    Text("Active virtual outputs", color = Cyan)
                    val on = version.let { board.pins.filter { it.high } }
                    Text(if (on.isEmpty()) "None" else on.joinToString { "GPIO ${it.number}" }, color = Green)
                }
                listOf(2, 4, 13, 14).forEach { n ->
                    val pin = board.pins[n]
                    Panel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("💡 LED on GPIO $n   ")
                            Switch(version.let { pin.high }, { on -> board.change { if (!pin.output) pin.setOutput(true); pin.write(on) } })
                        }
                    }
                }
                ServerPanel(server)
            }
            "settings" -> Page("Settings", home, store) {
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Automatic saving  ")
                        Switch(store.autosave, { store.enableAutosave(it) })
                    }
                    Note("Covers editor changes, virtual pins, saved BLE devices and logs. Imports and file operations are always saved.")
                }
                Action("Clear Wi-Fi, Bluetooth and USB logs") { store.clearLogs() }
                Note("The app never asks for or stores Wi-Fi passwords. To back up a project, open it and tap Export ZIP.")
            }
            else -> HomeScreen()
        }
    }

    @Composable
    private fun HomeScreen() = Page("PhoneESP32", null, store) {
        Panel {
            Text("✅ Ready to develop", color = Green, fontSize = 18.sp)
            Note("Your phone is the controller. External hardware is optional.")
        }
        val items = listOf(
            Triple("📂", "Projects", "projects"), Triple("</>", "Code Editor", "editor"), Triple("🔲", "GPIO", "gpio"),
            Triple("📶", "Wi-Fi", "wifi"), Triple("🔵", "Bluetooth", "bluetooth"), Triple("📡", "RF Monitor", "rf"),
            Triple("🔁", "Repeater", "repeater"), Triple("📈", "Sensors", "sensors"), Triple("🔌", "USB OTG", "usb"),
            Triple("📊", "IoT Dashboard", "dashboard"), Triple("⚙️", "Settings", "settings")
        )
        items.chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (icon, label, target) ->
                    Box(Modifier.weight(1f).clickable { screen = target }) {
                        Panel {
                            Column(Modifier.fillMaxWidth().height(72.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                Text(icon, fontSize = 24.sp, color = Cyan)
                                Text(label, fontSize = 12.sp)
                            }
                        }
                    }
                }
                repeat(3 - row.size) { Box(Modifier.weight(1f)) }
            }
        }
        TextButton({ screen = "projects" }) { Text("Import an ESP32 project →", color = Cyan) }
    }

    override fun onStop() {
        super.onStop()
        if (store.autosave) workspace.saveAll()
        ble.stopScan()
        getSharedPreferences("session", MODE_PRIVATE).edit()
            .putString("screen", screen)
            .putString("project", workspace.project?.path)
            .putString("file", workspace.current?.file?.path)
            .apply()
    }

    override fun onDestroy() {
        server.stop()
        ble.disconnect()
        usb.close()
        super.onDestroy()
    }
}
