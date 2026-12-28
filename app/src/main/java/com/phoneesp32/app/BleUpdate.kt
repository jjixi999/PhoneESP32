@file:Suppress("DEPRECATION", "MissingPermission")

package com.phoneesp32.app

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phoneesp32.app.core.*
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private fun uuid(n: Int) = UUID.fromString("50453332-4300-4f54-a000-00000000000$n")
private val SERVICE = uuid(0)
private val CONTROL = uuid(1)
private val DATA = uuid(2)
private val INFO = uuid(3)
private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Blocking wrapper around Android GATT. Use only from a background thread. */
private class GattLink(context: Context, device: BluetoothDevice) : BleLink {
    private class Event(val kind: String, val ok: Boolean, val value: ByteArray? = null, val mtu: Int = 23)

    private val events = LinkedBlockingQueue<Event>()
    private val notes = LinkedBlockingQueue<ByteArray>()
    private var mtu = 23
    @Volatile private var lost = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) events.add(Event("connect", true))
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { lost = true; events.add(Event("connect", false)) }
        }
        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) { events.add(Event("mtu", status == 0, mtu = value)) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { events.add(Event("services", status == 0)) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { events.add(Event("descriptor", status == 0)) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { events.add(Event("write", status == 0)) }
        @Deprecated("Needed below Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            events.add(Event("read", status == 0, c.value?.copyOf()))
        }
        @Deprecated("Needed below Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { c.value?.let { notes.add(it.copyOf()) } }
    }

    private val gatt: BluetoothGatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        ?: fail("Bluetooth connection could not start")

    private fun await(kind: String, seconds: Long = 10): Event {
        val end = System.currentTimeMillis() + seconds * 1000
        while (true) {
            val e = events.poll((end - System.currentTimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
                ?: fail("Bluetooth timed out ($kind)")
            if (e.kind == "connect" && !e.ok) fail("The Bluetooth connection was lost")
            if (e.kind == kind) {
                if (!e.ok) fail("Bluetooth $kind failed")
                return e
            }
        }
    }

    private fun characteristic(id: UUID) = gatt.getService(SERVICE)?.getCharacteristic(id)
        ?: fail("This device has no PE32C BLE update service. Install it once over USB, then BLE updates will work.")

    fun prepare() {
        await("connect", 15)
        if (!gatt.requestMtu(247)) fail("Could not negotiate the Bluetooth packet size")
        mtu = await("mtu").mtu
        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        if (!gatt.discoverServices()) fail("Service discovery could not start")
        await("services")
        val control = characteristic(CONTROL)
        gatt.setCharacteristicNotification(control, true)
        val d = control.getDescriptor(CCCD) ?: fail("The update service cannot send notifications")
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!gatt.writeDescriptor(d)) fail("Could not enable notifications")
        await("descriptor")
    }

    override val payload get() = mtu - 3

    override fun readInfo(): String {
        if (!gatt.readCharacteristic(characteristic(INFO))) fail("Could not read the device information")
        return String(await("read").value ?: fail("Empty device information"))
    }

    private fun send(id: UUID, bytes: ByteArray, type: Int) {
        if (lost) fail("The Bluetooth connection was lost")
        val c = characteristic(id)
        c.writeType = type
        c.value = bytes
        var tries = 0
        while (!gatt.writeCharacteristic(c)) {
            if (++tries > 100) fail("Bluetooth stayed busy")
            Thread.sleep(10)
        }
        await("write")
    }

    override fun control(data: ByteArray) = send(CONTROL, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    override fun data(data: ByteArray) = send(DATA, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
    override fun status(timeoutMs: Long): ByteArray? = notes.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun close() {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }
}

data class BleFound(val name: String, val rssi: Int, val updatable: Boolean)

class BleUpdater(private val context: Context, private val settings: Settings, private val session: FirmwareSession) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val main = Handler(Looper.getMainLooper())
    val found = mutableStateMapOf<String, BleFound>()
    var device by mutableStateOf<DeviceInfo?>(null)
        private set
    var selected by mutableStateOf<String?>(null)
        private set
    var scanning by mutableStateOf(false)
        private set
    private var link: GattLink? = null
    private val stopLater = Runnable { stop() }

    private val scanner = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val record = result.scanRecord
            val updatable = record?.serviceUuids?.any { it.uuid == SERVICE } == true
            found[result.device.address] = BleFound(record?.deviceName ?: "(no name)", result.rssi, updatable)
        }
        override fun onScanFailed(errorCode: Int) {
            scanning = false
            session.status = Status.Failed
            session.message = "Bluetooth scan failed (code $errorCode)"
        }
    }

    fun scan() {
        val adapter = manager.adapter
        if (adapter?.isEnabled != true) {
            session.status = Status.Failed
            session.message = "Turn Bluetooth on first"
            return
        }
        runCatching {
            stop()
            found.clear()
            adapter.bluetoothLeScanner.startScan(scanner)
            scanning = true
            session.status = Status.Searching
            session.message = ""
            main.postDelayed(stopLater, 12_000)
        }.onFailure { session.status = Status.Failed; session.message = it.message ?: "Scan failed" }
    }

    fun stop() {
        main.removeCallbacks(stopLater)
        if (!scanning) return
        scanning = false
        runCatching { manager.adapter.bluetoothLeScanner.stopScan(scanner) }
        if (session.status == Status.Searching) {
            session.status = Status.Disconnected
            if (found.isEmpty()) session.message = "No devices found. Check that the board is powered and, below Android 12, that Location is on."
        }
    }

    private fun open(address: String): GattLink {
        val l = GattLink(context, manager.adapter.getRemoteDevice(address))
        try {
            l.prepare()
        } catch (e: Exception) {
            l.close()
            throw e
        }
        return l
    }

    fun connect(address: String) {
        stop()
        session.run(Status.Connecting) {
            close()
            selected = address
            val l = open(address)
            link = l
            val info = BleOta(l).info()
            device = info
            status = Status.Connected
            message = "Connected to ${info.name} (${info.chip.label})"
            line(message)
        }
    }

    private fun close() {
        link?.close()
        link = null
        device = null
    }

    fun disconnect() {
        if (session.busy) return
        close()
        selected = null
        session.status = Status.Disconnected
        session.message = ""
    }

    fun install() = session.run(Status.Flashing) {
        val plan = plan ?: fail("Import firmware first, and build it if it is source code")
        if (settings.deviceKey.isEmpty()) fail("Enter the device key set in the firmware")
        val address = selected ?: fail("Connect to a device first")
        val l = link ?: fail("Connect to a device first")
        try {
            val ota = BleOta(l)
            cancel = { ota.cancelled = true }
            ota.transfer(plan, settings.deviceKey) { progress = it }
        } finally {
            close()
        }
        // The transfer alone proves nothing: reconnect and ask what is actually running.
        status = Status.Verifying
        progress = -1f
        var running: String? = null
        for (attempt in 1..5) {
            Thread.sleep(4000)
            running = runCatching {
                val again = open(address)
                try { BleOta(again).info().appDigest } finally { again.close() }
            }.getOrNull()
            if (running != null) break
        }
        when {
            running == null -> finished(Status.Unconfirmed, "The device accepted and checked the image, but could not be reached after restarting. Check the board.")
            running.equals(plan.appInfo.digest, true) -> finished(Status.Completed, "The device restarted and is running the new firmware")
            else -> fail("The device restarted on different firmware, so the update did not take effect")
        }
    }
}
