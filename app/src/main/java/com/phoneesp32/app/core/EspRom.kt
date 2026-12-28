package com.phoneesp32.app.core

/** The serial port as the flasher sees it. */
interface SerialLink {
    fun write(data: ByteArray)
    /** Returns whatever arrived within the timeout, possibly nothing. */
    fun read(timeoutMs: Int): ByteArray
    fun setDtr(on: Boolean)
    fun setRts(on: Boolean)
    fun setBaud(baud: Int)
    fun flushInput()
}

object Slip {
    private const val END = 0xC0.toByte()
    private const val ESC = 0xDB.toByte()

    fun encode(packet: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(packet.size + 16)
        out.write(0xC0)
        packet.forEach {
            when (it) {
                END -> { out.write(0xDB); out.write(0xDC) }
                ESC -> { out.write(0xDB); out.write(0xDD) }
                else -> out.write(it.toInt())
            }
        }
        out.write(0xC0)
        return out.toByteArray()
    }

    class Decoder {
        private val current = java.io.ByteArrayOutputStream()
        private var inside = false
        private var escaped = false

        fun feed(data: ByteArray): List<ByteArray> {
            val done = ArrayList<ByteArray>()
            for (b in data) {
                if (b == END) {
                    if (inside && current.size() > 0) { done.add(current.toByteArray()); current.reset(); inside = false }
                    else { inside = true; current.reset() }
                    escaped = false
                } else if (inside) {
                    if (escaped) { current.write(if (b == 0xDC.toByte()) 0xC0 else 0xDB); escaped = false }
                    else if (b == ESC) escaped = true
                    else current.write(b.toInt())
                }
                if (current.size() > 70000) { current.reset(); inside = false }
            }
            return done
        }
    }
}

/**
 * Talks to the mask-ROM serial bootloader (no uploaded stub), following Espressif's
 * documented serial protocol. A flash is only reported good once the chip's own MD5
 * of every written region matches.
 */
class EspRom(private val link: SerialLink, private val log: (String) -> Unit, private val sleep: (Long) -> Unit = { Thread.sleep(it) }) {
    private val decoder = Slip.Decoder()
    private val queue = ArrayDeque<ByteArray>()
    var chip: Chip? = null
        private set
    var flashSize: Long? = null
        private set
    @Volatile var cancelled = false

    private class Reply(val value: Long, val body: ByteArray)

    private fun packet(timeoutMs: Int): ByteArray? {
        val end = System.currentTimeMillis() + timeoutMs
        while (queue.isEmpty()) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            queue.addAll(decoder.feed(link.read(left.coerceAtMost(100).toInt())))
        }
        return queue.removeFirst()
    }

    private fun send(op: Int, data: ByteArray, checksum: Int = 0) {
        val head = byteArrayOf(0, op.toByte(), data.size.toByte(), (data.size shr 8).toByte()) + le32(checksum.toLong())
        link.write(Slip.encode(head + data))
    }

    /** @param resultBytes how many data bytes precede the status bytes in the response. */
    private fun command(op: Int, data: ByteArray, what: String, checksum: Int = 0, timeoutMs: Int = 3000, resultBytes: Int = 0): Reply {
        send(op, data, checksum)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val p = packet((end - System.currentTimeMillis()).toInt().coerceAtLeast(1)) ?: break
            if (p.size < 8 || p[0].toInt() != 1 || (p[1].toInt() and 0xff) != op) continue
            val body = p.copyOfRange(8, p.size)
            // A short body on failure still carries status and error first.
            if (body.size < resultBytes + 2) {
                if (body.size >= 2 && body[0].toInt() != 0) fail("$what was refused by the chip (error 0x${(body[1].toInt() and 0xff).toString(16)})")
                fail("$what returned a malformed response")
            }
            if (body[resultBytes].toInt() != 0) fail("$what was refused by the chip (error 0x${(body[resultBytes + 1].toInt() and 0xff).toString(16)})")
            return Reply(p.u32(4), body.copyOfRange(0, resultBytes))
        }
        fail("$what timed out. Check the cable and power.")
    }

    private fun resetIntoBootloader(usbJtag: Boolean, delay: Long) {
        if (usbJtag) {
            link.setRts(false); link.setDtr(false); sleep(100)
            link.setDtr(true); link.setRts(false); sleep(100)
            link.setRts(true); link.setDtr(false); link.setRts(true); sleep(100)
            link.setDtr(false); link.setRts(false)
        } else {
            link.setDtr(false); link.setRts(true); sleep(100)
            link.setDtr(true); link.setRts(false); sleep(delay)
            link.setDtr(false)
        }
    }

    private fun trySync(): Boolean {
        link.flushInput()
        queue.clear()
        val data = byteArrayOf(7, 7, 18, 32) + ByteArray(32) { 0x55 }
        repeat(5) {
            send(0x08, data)
            val p = packet(150)
            if (p != null && p.size >= 8 && p[0].toInt() == 1 && p[1].toInt() == 0x08) {
                while (packet(60) != null) Unit // the ROM answers SYNC several times
                return true
            }
        }
        return false
    }

    fun readReg(address: Long): Long = command(0x0A, le32(address), "Register read").value
    private fun writeReg(address: Long, value: Long) { command(0x09, le32(address, value, 0xFFFFFFFFL, 0), "Register write") }

    fun connect(usbJtag: Boolean, autoReset: Boolean): Chip {
        val attempts = if (autoReset) 6 else 20
        var synced = trySync()
        var i = 0
        while (!synced && i < attempts) {
            if (cancelled) fail("Cancelled")
            if (autoReset) resetIntoBootloader(usbJtag, if (i % 2 == 0) 50 else 550)
            synced = trySync()
            i++
        }
        if (!synced) fail("No answer from the ESP32 bootloader. Hold BOOT, tap RESET (EN), release BOOT, then try again. Also check that the cable carries data.")
        val magic = readReg(0x40001000L)
        val found = Chip.fromMagic(magic) ?: securityChip() ?: fail("Unsupported chip (ID register 0x${magic.toString(16)})")
        chip = found
        checkSecurity(found)
        command(0x0D, le32(0, 0), "SPI flash attach")
        flashSize = runCatching { detectFlash(found) }.getOrNull()
        log("Connected to ${found.label}" + (flashSize?.let { ", ${it / 1048576} MB flash" } ?: ", flash size unknown"))
        return found
    }

    private fun securityInfo(): ByteArray? = runCatching { command(0x14, ByteArray(0), "Security info", resultBytes = 20, timeoutMs = 600).body }.getOrNull()
    private fun securityChip(): Chip? = securityInfo()?.let { Chip.fromImageId(it.u32(12).toInt()) }

    private fun checkSecurity(c: Chip) {
        if (c == Chip.ESP32 || c == Chip.S2) return
        val info = securityInfo() ?: return
        val flags = info.u32(0)
        if (flags and 1L != 0L) fail("Secure Boot is enabled on this board. PE32C will not flash it, to avoid making it unbootable.")
        if (Integer.bitCount(info[4].toInt() and 0xff) % 2 == 1) fail("Flash encryption is enabled on this board. PE32C cannot flash it safely.")
    }

    /** Runs the flash chip's JEDEC ID command through the SPI peripheral. */
    private fun detectFlash(c: Chip): Long? {
        val base = c.spiBase
        val old = c == Chip.ESP32
        val usr = base + if (old) 0x1c else 0x18
        val usr2 = base + if (old) 0x24 else 0x20
        val miso = base + if (old) 0x2c else 0x28
        val w0 = base + if (old) 0x80 else 0x58
        val savedUsr = readReg(usr)
        val savedUsr2 = readReg(usr2)
        writeReg(miso, 23)
        writeReg(usr, (1L shl 31) or (1L shl 28))
        writeReg(usr2, (7L shl 28) or 0x9F)
        writeReg(w0, 0)
        writeReg(base, 1L shl 18)
        var tries = 0
        while (readReg(base) and (1L shl 18) != 0L) if (++tries > 20) return null
        val id = readReg(w0)
        writeReg(usr, savedUsr)
        writeReg(usr2, savedUsr2)
        val capacity = ((id shr 16) and 0xff).toInt()
        return if (capacity in 0x12..0x1C) 1L shl capacity else null
    }

    fun changeBaud(baud: Int) {
        if (baud == 115200) return
        command(0x0F, le32(baud.toLong(), 0), "Baud change")
        link.setBaud(baud)
        sleep(60)
        link.flushInput()
        readReg(0x40001000L) // proves both ends agree on the new speed
    }

    private fun check(plan: FlashPlan) {
        val c = chip ?: fail("Not connected")
        if (plan.chip != c) fail("This firmware is for ${plan.chip.label}, but the connected board is ${c.label}")
        val size = flashSize
        if (size != null && ((plan.flashSize ?: 0) > size || plan.segments.any { it.offset + it.data.size > size } ||
                plan.table.orEmpty().any { it.offset + it.size > size }))
            fail("This firmware needs more flash than the board has (${size / 1048576} MB)")
    }

    private val block = 0x400

    fun flash(plan: FlashPlan, progress: (Float) -> Unit) {
        check(plan)
        val c = chip!!
        val size = flashSize ?: plan.flashSize ?: (4L * 1024 * 1024)
        command(0x0B, le32(0, size, 0x10000, 0x1000, 0x100, 0xFFFF), "Flash configuration")
        val total = plan.segments.sumOf { it.data.size.toLong() }
        var done = 0L
        // The partition table goes last, so an interrupted write does not look complete.
        for (s in plan.segments.sortedBy { if (it.offset == 0x8000L) 1 else 0 }) {
            val blocks = (s.data.size + block - 1) / block
            log("Writing ${s.name}: ${s.data.size} bytes at 0x${s.offset.toString(16)}")
            val begin = le32(s.data.size.toLong(), blocks.toLong(), block.toLong(), s.offset)
            command(0x02, if (c == Chip.ESP32) begin else begin + le32(0), "Erase for ${s.name}",
                timeoutMs = 10_000 + s.data.size / 1024 * 40)
            for (i in 0 until blocks) {
                if (cancelled) fail("Cancelled. The board is partly written; flash again before using it.")
                val chunk = ByteArray(block) { 0xFF.toByte() }
                s.data.copyInto(chunk, 0, i * block, minOf((i + 1) * block, s.data.size))
                var sum = 0xEF
                chunk.forEach { sum = sum xor (it.toInt() and 0xff) }
                command(0x03, le32(block.toLong(), i.toLong(), 0, 0) + chunk, "Writing ${s.name} block ${i + 1}/$blocks", sum)
                done += minOf(block, s.data.size - i * block)
                progress(done.toFloat() / total)
            }
        }
    }

    /** Compares the chip's MD5 of each region with the file's. */
    fun verify(plan: FlashPlan, progress: (Float) -> Unit) {
        check(plan)
        plan.segments.forEachIndexed { i, s ->
            val reply = command(0x13, le32(s.offset, s.data.size.toLong(), 0, 0), "Verifying ${s.name}",
                timeoutMs = 8000 + s.data.size / 1024 * 8, resultBytes = 32)
            val actual = String(reply.body).lowercase()
            if (actual != md5(s.data).hex()) fail("Verification failed: ${s.name} on the board does not match the file. Flash again.")
            log("Verified ${s.name}")
            progress((i + 1f) / plan.segments.size)
        }
    }

    /** Restarts into the new firmware. Native-USB boards may drop the connection here. */
    fun reset() {
        runCatching {
            link.setDtr(false)
            link.setRts(true)
            sleep(150)
            link.setRts(false)
        }
    }
}
