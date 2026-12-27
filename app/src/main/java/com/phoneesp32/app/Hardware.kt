@file:Suppress("DEPRECATION", "MissingPermission")

package com.phoneesp32.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager

@Composable
fun SensorsScreen(store: Store, back: () -> Unit) {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    val kinds = remember {
        listOf(
            "Accelerometer (m/s²)" to Sensor.TYPE_ACCELEROMETER,
            "Gyroscope (rad/s)" to Sensor.TYPE_GYROSCOPE,
            "Magnetometer (µT)" to Sensor.TYPE_MAGNETIC_FIELD,
            "Proximity (cm)" to Sensor.TYPE_PROXIMITY,
            "Light (lux)" to Sensor.TYPE_LIGHT,
            "Pressure (hPa)" to Sensor.TYPE_PRESSURE,
            "Ambient temperature (°C)" to Sensor.TYPE_AMBIENT_TEMPERATURE,
            "Humidity (%)" to Sensor.TYPE_RELATIVE_HUMIDITY
        )
    }
    var selected by remember { mutableIntStateOf(Sensor.TYPE_ACCELEROMETER) }
    var reading by remember { mutableStateOf("Waiting for data") }
    val values = remember { mutableStateListOf<Float>() }
    LifecycleResumeEffect(selected) {
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val n = if (e.values.size >= 3 && selected != Sensor.TYPE_PRESSURE) 3 else 1
                reading = e.values.take(n).joinToString("   ") { "%.2f".format(it) }
                values.add(e.values[0])
                if (values.size > 100) values.removeAt(0)
            }
            override fun onAccuracyChanged(s: Sensor, accuracy: Int) {}
        }
        manager.getDefaultSensor(selected)?.let { manager.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
            ?: run { reading = "Not on this phone" }
        onPauseOrDispose { manager.unregisterListener(listener) }
    }

    var tracking by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf("Not started") }
    val locate = rememberPermissions(*locationPermissions) { tracking = true }
    LifecycleResumeEffect(tracking) {
        val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(l: Location) {
                position = "Lat %.5f  Lon %.5f  ±%.0f m".format(l.latitude, l.longitude, l.accuracy)
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) { position = "Location is switched off" }
            @Deprecated("Needed below Android 11")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        if (tracking) {
            position = "Waiting for a fix…"
            runCatching { locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f, listener) }
                .onFailure { position = it.message ?: "GPS unavailable" }
        }
        onPauseOrDispose { locations.removeUpdates(listener) }
    }

    val battery = remember(reading.length / 8) {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            "$level %, battery temperature ${it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0} °C"
        } ?: "Unavailable"
    }

    Page("Sensors", back, store) {
        Panel {
            Text(kinds.first { it.second == selected }.first, color = Cyan)
            Text(reading, fontSize = 22.sp)
            Graph(values.toList())
        }
        kinds.forEach { (name, type) ->
            val present = manager.getDefaultSensor(type) != null
            Action(if (present) name else "$name: not on this phone", enabled = present) {
                selected = type
                values.clear()
                reading = "Waiting for data"
            }
        }
        Panel {
            Text("GPS", color = Cyan)
            Text(position)
            TextButton({ if (tracking) tracking = false else locate() }) { Text(if (tracking) "Stop GPS" else "Start GPS") }
        }
        Panel { Text("Battery: $battery") }
    }
}

class Usb(private val context: Context, private val store: Store) {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val main = Handler(Looper.getMainLooper())
    var port by mutableStateOf<UsbSerialPort?>(null)
    private var io: SerialInputOutputManager? = null
    var output by mutableStateOf("")
    var message by mutableStateOf("")

    fun devices(): List<UsbDevice> = manager.deviceList.values.toList()

    fun permit(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent("com.phoneesp32.app.USB").setPackage(context.packageName)
        manager.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags))
    }

    fun connect(device: UsbDevice, baud: Int) {
        close()
        if (!manager.hasPermission(device)) {
            permit(device)
            message = "Allow access, then tap Connect again"
            return
        }
        runCatching {
            val driver = UsbSerialProber.getDefaultProber().probeDevice(device) ?: error("No serial driver for this device")
            val connection = manager.openDevice(device) ?: error("Could not open the device")
            val opened = driver.ports.first()
            opened.open(connection)
            opened.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // Keep ESP32 boards out of reset on adapters that wire these lines to EN and IO0.
            runCatching { opened.dtr = false; opened.rts = false }
            port = opened
            io = SerialInputOutputManager(opened, object : SerialInputOutputManager.Listener {
                override fun onNewData(data: ByteArray) {
                    main.post { output = (output + String(data)).takeLast(4000) }
                }
                override fun onRunError(e: Exception) {
                    main.post { message = "Connection lost: ${e.message}"; close() }
                }
            }).also { it.start() }
            message = "Connected at $baud baud"
            store.log("usb", "Connected ${device.deviceName} at $baud")
        }.onFailure { message = it.message ?: "Connection failed"; close() }
    }

    fun send(text: String) {
        runCatching { port?.write((text + "\n").toByteArray(), 1000) }
            .onSuccess { store.log("usb", "> $text") }
            .onFailure { message = it.message ?: "Write failed" }
    }

    fun close() {
        io?.stop()
        io = null
        runCatching { port?.close() }
        port = null
    }
}

@Composable
fun UsbScreen(usb: Usb, store: Store, back: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    var input by remember { mutableStateOf("") }
    var baud by remember { mutableStateOf("115200") }
    Page("USB OTG", back, store) {
        Action("Refresh device list") { refresh++ }
        val devices = remember(refresh) { usb.devices() }
        if (devices.isEmpty()) Note("No USB device detected. Connect one with an OTG adapter, then refresh.")
        OutlinedTextField(baud, { baud = it.filter(Char::isDigit) }, label = { Text("Baud rate") }, singleLine = true)
        devices.forEach { d ->
            Panel {
                Text(d.productName ?: d.deviceName)
                Note("Vendor %04X • Product %04X • ${d.manufacturerName ?: "unknown maker"}".format(d.vendorId, d.productId))
                TextButton({ usb.connect(d, baud.toIntOrNull() ?: 115200) }) { Text("Connect serial") }
            }
        }
        Note(usb.message)
        if (usb.port != null) {
            Action("Disconnect") { usb.close() }
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("Send line") }, singleLine = true)
            Action("Send") { usb.send(input); input = "" }
        }
        Panel { Text(usb.output.ifEmpty { "Serial output appears here" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        Note("Firmware flashing and USB SDR receivers are not supported yet.")
    }
}
