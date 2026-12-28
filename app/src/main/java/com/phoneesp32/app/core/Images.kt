package com.phoneesp32.app.core

class ImageInfo(
    val chip: Chip, val flashSize: Long?, val length: Int,
    /** The appended SHA-256, which the running device reports back for its app partition. */
    val digest: String?
)

object Images {
    fun looksLikeImage(data: ByteArray) = data.size > 24 && data[0] == 0xE9.toByte()

    /** Checks magic, segment table, checksum and appended hash of a bootloader or app image. */
    fun parse(data: ByteArray, name: String): ImageInfo {
        if (!looksLikeImage(data)) fail("$name is not an ESP32 firmware image")
        val segments = data[1].toInt() and 0xff
        if (segments !in 1..16) fail("$name is corrupt: bad segment count")
        val chipId = data.u16(12)
        val chip = Chip.fromImageId(chipId) ?: fail("$name targets an unsupported chip (id $chipId)")
        var at = 24
        var checksum = 0xEF
        repeat(segments) {
            if (at + 8 > data.size) fail("$name is truncated")
            val size = data.u32(at + 4)
            at += 8
            if (size > data.size - at) fail("$name is truncated")
            for (i in at until at + size.toInt()) checksum = checksum xor (data[i].toInt() and 0xff)
            at += size.toInt()
        }
        val end = (at / 16 + 1) * 16
        if (end > data.size) fail("$name is truncated")
        if ((data[end - 1].toInt() and 0xff) != checksum) fail("$name is corrupt: checksum mismatch")
        var digest: String? = null
        var length = end
        if (data[23].toInt() == 1) {
            if (end + 32 > data.size) fail("$name is truncated")
            val stored = data.copyOfRange(end, end + 32)
            if (!stored.contentEquals(sha256(data.copyOfRange(0, end)))) fail("$name is corrupt: SHA-256 mismatch")
            digest = stored.hex()
            length = end + 32
        }
        val code = (data[3].toInt() and 0xff) shr 4
        return ImageInfo(chip, if (code <= 7) (1L shl code) * 1024 * 1024 else null, length, digest)
    }
}

data class Partition(val label: String, val type: Int, val subtype: Int, val offset: Long, val size: Long) {
    val isApp get() = type == 0
    val isOtaApp get() = type == 0 && subtype in 0x10..0x1f
    val isOtaData get() = type == 1 && subtype == 0
}

object Partitions {
    fun parseBinary(data: ByteArray): List<Partition> {
        val result = ArrayList<Partition>()
        var at = 0
        while (at + 32 <= data.size) {
            val magic = data.u16(at)
            if (magic == 0x50AA) {
                val label = String(data, at + 12, 16).substringBefore('\u0000')
                result.add(Partition(label, data[at + 2].toInt() and 0xff, data[at + 3].toInt() and 0xff, data.u32(at + 4), data.u32(at + 8)))
            } else if (magic == 0xEBEB) {
                val stored = data.copyOfRange(at + 16, at + 32)
                if (!stored.contentEquals(md5(data.copyOfRange(0, at)))) fail("Partition table is corrupt: MD5 mismatch")
            } else break
            at += 32
        }
        if (result.isEmpty()) fail("Partition table is empty or invalid")
        check(result)
        return result
    }

    fun parseCsv(text: String): List<Partition> {
        var next = 0x9000L
        val result = ArrayList<Partition>()
        text.lines().forEachIndexed { i, raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachIndexed
            val f = line.split(',').map { it.trim() }
            if (f.size < 5) fail("partitions.csv line ${i + 1}: expected 5 columns")
            val type = when (f[1].lowercase()) { "app" -> 0; "data" -> 1; else -> number(f[1], i).toInt() }
            val sub = when (val s = f[2].lowercase()) {
                "factory" -> 0
                "ota" -> 0
                "phy" -> 1
                "nvs" -> 2
                "coredump" -> 3
                "nvs_keys" -> 4
                "spiffs" -> 0x82
                "littlefs" -> 0x83
                "fat" -> 0x81
                else -> if (s.startsWith("ota_")) 0x10 + number(s.drop(4), i).toInt() else number(s, i).toInt()
            }
            val align = if (type == 0) 0x10000L else 0x1000L
            val offset = if (f[3].isEmpty()) (next + align - 1) / align * align else number(f[3], i)
            val size = number(f[4], i)
            if (type == 0 && offset % 0x10000 != 0L) fail("partitions.csv line ${i + 1}: app partitions must start on a 64 KB boundary")
            next = offset + size
            result.add(Partition(f[0], type, sub, offset, size))
        }
        if (result.none { it.isApp }) fail("partitions.csv has no app partition")
        check(result)
        return result
    }

    private fun number(s: String, line: Int): Long {
        val t = s.trim().lowercase()
        val unit = when { t.endsWith("k") -> 1024L; t.endsWith("m") -> 1024L * 1024; else -> 1L }
        val body = if (unit == 1L) t else t.dropLast(1)
        val v = if (body.startsWith("0x")) body.drop(2).toLongOrNull(16) else body.toLongOrNull()
        return (v ?: fail("partitions.csv line ${line + 1}: bad number '$s'")) * unit
    }

    private fun check(list: List<Partition>) {
        list.sortedBy { it.offset }.zipWithNext().forEach { (a, b) ->
            if (a.offset + a.size > b.offset) fail("Partitions '${a.label}' and '${b.label}' overlap")
        }
    }
}
