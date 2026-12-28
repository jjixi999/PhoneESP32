@file:Suppress("MissingPermission")

package com.phoneesp32.app

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val blePermissions =
    if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, *locationPermissions)
    else locationPermissions

@Composable
private fun StatusBadge(status: Status) {
    val color = when (status) {
        Status.Connected, Status.Completed -> Green
        Status.Failed -> Red
        Status.Unconfirmed -> androidx.compose.ui.graphics.Color(0xFFFBBF24)
        Status.Disconnected -> androidx.compose.ui.graphics.Color(0xFF8492AE)
        else -> Cyan
    }
    Text(
        "● ${status.label}", color = color, fontWeight = FontWeight.Bold,
        modifier = Modifier.background(color.copy(alpha = 0.12f), RoundedCornerShape(50))
            .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

@Composable
private fun Heading(text: String) = Text(text, color = Cyan, fontWeight = FontWeight.Bold)

/** Import, inspect, build and progress: the same layout for all three workflows. */
@Composable
private fun FirmwarePage(
    session: FirmwareSession, store: Store, back: () -> Unit,
    connected: Boolean, install: String, onInstall: () -> Unit,
    device: @Composable () -> Unit, after: @Composable () -> Unit = {}
) {
    var confirm by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.import(uri)
    }
    Page(session.workflow.title, back, store) {
        StatusBadge(session.status)
        if (session.message.isNotEmpty()) Panel { Text(session.message, color = if (session.status == Status.Failed) Red else androidx.compose.ui.graphics.Color.White) }
        if (session.busy) {
            val p = session.progress
            if (p >= 0f) {
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                Text("${(p * 100).toInt()} %")
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            if (session.status == Status.Building || (session.status == Status.Flashing && session.workflow != com.phoneesp32.app.core.Workflow.WIFI)) TextButton({ session.cancel() }) { Text("Cancel", color = Red) }
        }
        device()
        Panel {
            Heading("Firmware package")
            Text(session.fileName ?: "No ZIP imported")
            Action("Import ZIP", enabled = !session.busy) { pick.launch(arrayOf("*/*")) }
        }
        session.analysis?.let { a ->
            Panel {
                Heading("Project inspection")
                Text("Framework: ${a.framework ?: "not identified"}")
                Text("Target: ${a.chip?.label ?: "not identified"}")
                Text("Contents: " + listOfNotNull("source code".takeIf { a.hasSource }, "compiled binaries".takeIf { a.plan != null }).joinToString().ifEmpty { "nothing usable" })
                Text("Detected: " + a.features.joinToString { it.label }.ifEmpty { "no radio features" })
                if (a.environments.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    a.environments.forEach { env -> FilterChip(env == a.environment, { session.selectEnvironment(env) }, { Text(env) }) }
                }
                a.errors.forEach { Text("✖ $it", color = Red, fontSize = 13.sp) }
                a.warnings.forEach { Text("⚠ $it", fontSize = 12.sp) }
            }
        }
        session.plan?.let { plan ->
            Panel {
                Heading("Ready to install: ${plan.chip.label}")
                plan.segments.forEach { Text("0x%05X  %s  (%d KB)".format(it.offset, it.name, (it.data.size + 1023) / 1024), fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                if (session.workflow != com.phoneesp32.app.core.Workflow.USB) Note("Wireless updates send only the application. The bootloader and partition table stay as they are.")
            }
        }
        if (session.analysis?.ok == true && session.analysis?.needsBuild == true) {
            Action("Build Firmware", enabled = !session.busy) { session.build() }
            Note("Building runs on your computer (tools/pe32c_build_server.py). Set its address in Settings. Building runs code from the project, so only build projects you trust.")
        }
        Action(install, enabled = !session.busy && session.plan != null && connected) {
            if (session.keepsUpdater()) onInstall() else confirm = true
        }
        after()
        if (session.log.isNotEmpty()) Panel {
            Heading("Log")
            Text(session.log.takeLast(60).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("This removes wireless updating") },
        text = { Text("The new firmware does not contain the PE32C ${session.workflow.title} update service. After installing it you will need USB for the next update, and PE32C cannot confirm that it booted.") },
        confirmButton = { TextButton({ confirm = false; onInstall() }) { Text("Install anyway", color = Red) } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}

@Composable
fun UsbFirmwareScreen(usb: UsbFlasher, session: FirmwareSession, store: Store, back: () -> Unit) {
    var devices by remember { mutableStateOf(usb.devices()) }
    LaunchedEffect(Unit) { while (true) { devices = usb.devices(); delay(1500) } }
    FirmwarePage(session, store, back, usb.board != null, "Flash Firmware", { usb.flash() },
        device = {
            Panel {
                Heading("Connect ESP32")
                if (devices.isEmpty()) Note("Searching. Plug the board into the phone with an OTG adapter and a data cable.")
                devices.forEach { d ->
                    Text(d.productName ?: d.deviceName)
                    Note("%04X:%04X • ".format(d.vendorId, d.productId) + usb.describe(d))
                    Action("Connect ESP32", enabled = !session.busy && usb.driver(d) != null) { usb.connect(d) }
                }
                usb.board?.let { Text("Board: $it", color = Green) }
                Note("If it will not connect: hold BOOT, tap RESET (EN), release BOOT. Phones supply limited power, so use a powered hub if the board keeps disconnecting.")
            }
        },
        after = {
            Action("Verify Flash", enabled = !session.busy && session.plan != null && usb.board != null) { usb.verify() }
            Action("Disconnect", enabled = !session.busy && usb.board != null) { usb.disconnect() }
        })
}

@Composable
private fun DeviceKey(settings: Settings) =
    OutlinedTextField(
        settings.deviceKey, { settings.deviceKey = it }, Modifier.fillMaxWidth(),
        label = { Text("Device key (set in the firmware)") }, singleLine = true, visualTransformation = PasswordVisualTransformation()
    )

@Composable
fun WifiFirmwareScreen(wifi: WifiUpdater, session: FirmwareSession, settings: Settings, store: Store, back: () -> Unit) {
    DisposableEffect(wifi) { onDispose { wifi.stop() } }
    FirmwarePage(session, store, back, wifi.device != null, "Install over Wi-Fi (OTA)", { wifi.install() },
        device = {
            Panel {
                Heading("ESP32 on your network")
                Action(if (wifi.searching) "Stop search" else "Search for devices", enabled = !session.busy) { if (wifi.searching) wifi.stop() else wifi.scan() }
                wifi.found.forEach { d -> TextButton({ wifi.address = d.address; wifi.connect() }, enabled = !session.busy) { Text("${d.name}  ${d.address}") } }
                OutlinedTextField(wifi.address, { wifi.address = it }, Modifier.fillMaxWidth(), label = { Text("Address, e.g. 192.168.4.1") }, singleLine = true)
                Action("Connect", enabled = !session.busy) { wifi.connect() }
                DeviceKey(settings)
                wifi.device?.let {
                    Text("${it.name}: ${it.chip.label}", color = Green)
                    Note("OTA slot ${it.slotSize / 1024} KB • flash ${it.flashSize / 1048576} MB")
                    TextButton({ wifi.disconnect() }) { Text("Disconnect") }
                }
                Note("The board must already run the PE32C Wi-Fi update service. Install it once over USB (see firmware/wifi). Traffic is plain HTTP, so use a network you trust.")
            }
        })
}

@Composable
fun BleFirmwareScreen(ble: BleUpdater, session: FirmwareSession, settings: Settings, store: Store, back: () -> Unit) {
    DisposableEffect(ble) { onDispose { ble.stop() } }
    val scan = rememberPermissions(*blePermissions) { ble.scan() }
    var target by remember { mutableStateOf("") }
    val connect = rememberPermissions(*blePermissions) { ble.connect(target) }
    FirmwarePage(session, store, back, ble.device != null, "Install over Bluetooth", { ble.install() },
        device = {
            Panel {
                Heading("Bluetooth devices")
                Action(if (ble.scanning) "Stop search" else "Search for devices", enabled = !session.busy) { if (ble.scanning) ble.stop() else scan() }
                ble.found.entries.sortedWith(compareByDescending<Map.Entry<String, BleFound>> { it.value.updatable }.thenByDescending { it.value.rssi })
                    .take(20).forEach { (address, d) ->
                        TextButton({ target = address; connect() }, enabled = !session.busy) {
                            Text("${if (d.updatable) "★ " else ""}${d.name}  ${d.rssi} dBm\n$address")
                        }
                    }
                DeviceKey(settings)
                ble.device?.let {
                    Text("${it.name}: ${it.chip.label}", color = Green)
                    Note("OTA slot ${it.slotSize / 1024} KB")
                    TextButton({ ble.disconnect() }) { Text("Disconnect") }
                }
                Note("★ marks boards offering the PE32C update service. Others cannot be updated over Bluetooth: install the service once with USB OTG (see firmware/bluetooth). ESP32-S2 has no Bluetooth.")
            }
        })
}
