package com.phoneesp32.app.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

/** A model of the ROM bootloader's replies. It is not a substitute for a real chip. */
class FakeRom(val chip: Chip, val capacity: Int = 0x16) : SerialLink {
    val flash = ByteArray(1 shl 22) { 0 }
    private val rx = Slip.Decoder()
    private val out = ByteArrayOutputStream()
    private val regs = HashMap<Long, Long>()
    private var writeAt = 0L
    private var seq = 0
    var corrupt = false
    var silent = false

    override fun setDtr(on: Boolean) {}
    override fun setRts(on: Boolean) {}
    override fun setBaud(baud: Int) {}
    override fun flushInput() { out.reset() }
    override fun read(timeoutMs: Int): ByteArray {
        if (out.size() == 0) Thread.sleep(1)
        return out.toByteArray().also { out.reset() }
    }

    private fun reply(op: Int, value: Long = 0, data: ByteArray = ByteArray(0), error: Int = 0) {
        val body = data + byteArrayOf(if (error == 0) 0 else 1, error.toByte(), 0, 0)
        out.write(Slip.encode(byteArrayOf(1, op.toByte(), body.size.toByte(), (body.size shr 8).toByte()) + le32(value) + body))
    }

    override fun write(data: ByteArray) {
        if (silent) return
        rx.feed(data).forEach { p ->
            val op = p[1].toInt() and 0xff
            val d = p.copyOfRange(8, p.size)
            when (op) {
                0x08 -> repeat(4) { reply(op) }
                0x0A -> {
                    val a = d.u32(0)
                    reply(op, when (a) {
                        0x40001000L -> mapOf(Chip.ESP32 to 0x00f01d83L, Chip.S2 to 0x7c6L, Chip.S3 to 9L, Chip.C3 to 0x1b31506fL, Chip.C6 to 0x2ce0806fL)[chip]!!
                        chip.spiBase + if (chip == Chip.ESP32) 0x80 else 0x58 -> (capacity.toLong() shl 16) or 0x40c8
                        chip.spiBase -> 0
                        else -> regs[a] ?: 0
                    })
                }
                0x09 -> { regs[d.u32(0)] = d.u32(4); reply(op) }
                0x14 -> if (chip == Chip.ESP32 || chip == Chip.S2) reply(op, error = 5)
                    else reply(op, data = le32(0) + ByteArray(8) + le32(chip.imageId.toLong(), 0))
                0x0B, 0x0D, 0x0F -> reply(op)
                0x02 -> {
                    assertEquals("FLASH_BEGIN length", if (chip == Chip.ESP32) 16 else 20, d.size)
                    writeAt = d.u32(12); seq = 0
                    flash.fill(0xFF.toByte(), writeAt.toInt(), writeAt.toInt() + ((d.u32(0).toInt() + 4095) / 4096) * 4096)
                    reply(op)
                }
                0x03 -> {
                    val chunk = d.copyOfRange(16, d.size)
                    var sum = 0xEF
                    chunk.forEach { sum = sum xor (it.toInt() and 0xff) }
                    if (sum.toLong() != p.u32(4) || d.u32(4).toInt() != seq) reply(op, error = 7)
                    else {
                        chunk.copyInto(flash, (writeAt + seq * 0x400L).toInt())
                        if (corrupt) flash[(writeAt + seq * 0x400L).toInt()] = 0x12
                        seq++
                        reply(op)
                    }
                }
                0x13 -> {
                    val from = d.u32(0).toInt()
                    reply(op, data = md5(flash.copyOfRange(from, from + d.u32(4).toInt())).hex().toByteArray())
                }
                else -> reply(op, error = 5)
            }
        }
    }
}

class TransportTest {
    private fun rom(r: FakeRom) = EspRom(r, {}, {})

    @Test fun slipRoundTrip() {
        val data = byteArrayOf(1, 0xC0.toByte(), 0xDB.toByte(), 2)
        val enc = Slip.encode(data)
        val d = Slip.Decoder()
        val got = d.feed(enc.copyOfRange(0, 3)) + d.feed(enc.copyOfRange(3, enc.size))
        assertArrayEquals(data, got.single())
    }

    @Test fun flashesAndVerifiesEveryFamily() {
        for (chip in Chip.entries) {
            val fake = FakeRom(chip)
            val esp = rom(fake)
            assertEquals(chip, esp.connect(usbJtag = false, autoReset = true))
            assertEquals(4L shl 20, esp.flashSize)
            val plan = FlashPlans.find(Fixtures.binaries(chip))!!
            var last = 0f
            esp.flash(plan) { last = it }
            esp.verify(plan) {}
            assertEquals(1f, last, 0.001f)
            plan.segments.forEach {
                assertArrayEquals(it.data, fake.flash.copyOfRange(it.offset.toInt(), it.offset.toInt() + it.data.size))
            }
        }
    }

    @Test fun badWriteFailsVerification() {
        val fake = FakeRom(Chip.ESP32)
        val esp = rom(fake)
        esp.connect(false, true)
        fake.corrupt = true
        val plan = FlashPlans.find(Fixtures.binaries(Chip.ESP32))!!
        esp.flash(plan) {}
        assertThrows(FirmwareException::class.java) { esp.verify(plan) {} }
    }

    @Test fun wrongChipSmallFlashAndSilenceRefused() {
        val esp = rom(FakeRom(Chip.S3))
        esp.connect(false, true)
        assertThrows(FirmwareException::class.java) { esp.flash(FlashPlans.find(Fixtures.binaries(Chip.ESP32))!!) {} }
        val small = rom(FakeRom(Chip.ESP32, capacity = 0x15))
        small.connect(false, true)
        assertThrows(FirmwareException::class.java) { small.flash(FlashPlans.find(Fixtures.binaries(Chip.ESP32))!!) {} }
        val dead = FakeRom(Chip.ESP32).apply { silent = true }
        assertThrows(FirmwareException::class.java) { rom(dead).connect(false, true) }
    }

    /** A tiny HTTP device implementing the PE32C update service. */
    private class Device(val key: String, val reportNewDigest: Boolean = true) {
        val server = ServerSocket(0)
        var digest = "old"
        var nonce = "n1"
        val url = "http://127.0.0.1:${server.localPort}"

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    s.use {
                        val input = it.getInputStream()
                        fun line(): String {
                            val b = StringBuilder()
                            while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) return b.toString().trimEnd(); b.append(c.toChar()) }
                        }
                        val first = line()
                        val headers = generateSequence { line().takeIf { l -> l.isNotEmpty() } }
                            .associate { l -> l.substringBefore(':').lowercase() to l.substringAfter(':').trim() }
                        var code = 200
                        val body = if (first.startsWith("GET")) {
                            """{"proto":1,"chip":"esp32","app_sha256":"$digest","slot_size":1310720,"flash_size":4194304,"nonce":"$nonce"}"""
                        } else {
                            val size = headers["x-pe32c-size"]!!.toInt()
                            val data = ByteArray(size)
                            var at = 0
                            while (at < size) { val n = input.read(data, at, size - at); if (n < 0) break; at += n }
                            val sha = sha256(data).hex()
                            if (headers["x-pe32c-auth"] != hmac(key, authMessage(nonce, size, sha)).hex()) { code = 401; "{}" }
                            else {
                                if (reportNewDigest) digest = Images.parse(data, "u").digest!!
                                nonce = "n2"
                                """{"ok":true}"""
                            }
                        }
                        it.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }
    }

    private val plan by lazy { FlashPlans.find(Fixtures.binaries(Chip.ESP32))!! }

    @Test fun wifiOtaVerifiedOnlyWhenDeviceRunsNewImage() {
        val d = Device("secret")
        assertEquals(OtaResult.VERIFIED, WifiOta(d.url, sleep = {}).install(plan, "secret", {}, {}))
        d.server.close()
        val rolled = Device("secret", reportNewDigest = false)
        assertThrows(FirmwareException::class.java) { WifiOta(rolled.url, sleep = {}).install(plan, "secret", {}, {}) }
        rolled.server.close()
    }

    @Test fun wifiOtaWrongKey() {
        val d = Device("secret")
        assertThrows(FirmwareException::class.java) { WifiOta(d.url, sleep = {}).install(plan, "nope", {}, {}) }
        assertEquals("old", d.digest)
        d.server.close()
    }

    private class FakeBle(val key: String, var drop: Int = -1) : BleLink {
        override val payload = 244
        val received = ByteArrayOutputStream()
        private var size = 0
        private var sha = ""
        private var reported = 0
        private var asked = false
        private var packets = 0
        private val queue = ArrayDeque<ByteArray>()
        private fun say(code: Int, at: Int = received.size()) { queue.add(byteArrayOf(code.toByte()) + le32(at.toLong())) }
        override fun readInfo() = """{"proto":1,"chip":"esp32","app_sha256":"old","slot_size":1310720,"flash_size":4194304,"nonce":"abc"}"""
        override fun status(timeoutMs: Long) = queue.removeFirstOrNull()
        override fun control(data: ByteArray) {
            if (data[0].toInt() == 1) {
                size = data.u32(1).toInt()
                sha = data.copyOfRange(5, 37).hex()
                val ok = data.copyOfRange(37, 69).contentEquals(hmac(key, authMessage("abc", size, sha)))
                say(if (ok) BleStatus.READY else 0x80)
            } else if (data[0].toInt() == 2) say(if (sha256(received.toByteArray()).hex() == sha) BleStatus.DONE else 0x83)
        }
        override fun data(data: ByteArray) {
            if (packets++ == drop) return
            if (data.u32(0).toInt() != received.size()) {
                if (!asked) { asked = true; say(BleStatus.RESEND) }
                return
            }
            asked = false
            received.write(data, 4, data.size - 4)
            if (received.size() - reported >= 4096 || received.size() == size) { reported = received.size(); say(BleStatus.PROGRESS) }
        }
    }

    @Test fun bleTransferSurvivesLostPacket() {
        val big = FlashPlans.find(Fixtures.binaries(Chip.ESP32, ByteArray(40_000) { (it % 253).toByte() }))!!
        val last = (big.app.data.size + 239) / 240 - 1
        for (drop in listOf(-1, 5, 60, last)) {
            val link = FakeBle("k", drop)
            BleOta(link).transfer(big, "k") {}
            assertArrayEquals(big.app.data, link.received.toByteArray())
        }
        assertThrows(FirmwareException::class.java) { BleOta(FakeBle("k")).transfer(big, "wrong") {} }
    }
}
