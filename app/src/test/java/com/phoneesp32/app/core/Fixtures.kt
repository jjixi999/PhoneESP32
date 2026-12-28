package com.phoneesp32.app.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds small but structurally real ESP32 images, tables and ZIPs. */
object Fixtures {
    fun image(chip: Chip, payload: ByteArray = ByteArray(600) { (it * 7).toByte() }, flashCode: Int = 2): ByteArray {
        val out = ByteArrayOutputStream()
        val head = ByteArray(24)
        head[0] = 0xE9.toByte(); head[1] = 1; head[2] = 2; head[3] = (flashCode shl 4).toByte()
        head[12] = chip.imageId.toByte(); head[23] = 1
        out.write(head)
        out.write(le32(0x3f400020, payload.size.toLong()))
        out.write(payload)
        var sum = 0xEF
        payload.forEach { sum = sum xor (it.toInt() and 0xff) }
        while (out.size() % 16 != 15) out.write(0)
        out.write(sum)
        out.write(sha256(out.toByteArray()))
        return out.toByteArray()
    }

    fun table(vararg parts: Partition): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach {
            out.write(byteArrayOf(0xAA.toByte(), 0x50, it.type.toByte(), it.subtype.toByte()))
            out.write(le32(it.offset, it.size))
            out.write(it.label.toByteArray().copyOf(16))
            out.write(le32(0))
        }
        val hash = md5(out.toByteArray())
        out.write(byteArrayOf(0xEB.toByte(), 0xEB.toByte()) + ByteArray(14) { 0xFF.toByte() } + hash)
        while (out.size() < 0xC00) out.write(0xFF)
        return out.toByteArray()
    }

    val otaTable = arrayOf(
        Partition("nvs", 1, 2, 0x9000, 0x5000), Partition("otadata", 1, 0, 0xe000, 0x2000),
        Partition("app0", 0, 0x10, 0x10000, 0x140000), Partition("app1", 0, 0x11, 0x150000, 0x140000)
    )

    fun tmp(name: String = "t"): File = java.nio.file.Files.createTempDirectory(name).toFile()

    fun zip(entries: Map<String, ByteArray>): File {
        val file = File(tmp(), "in.zip")
        ZipOutputStream(file.outputStream()).use { z ->
            entries.forEach { (n, d) -> z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() }
        }
        return file
    }

    fun project(files: Map<String, String>): File {
        val dir = tmp("p")
        files.forEach { (n, t) -> File(dir, n).apply { parentFile!!.mkdirs(); writeText(t) } }
        return dir
    }

    fun binaries(chip: Chip, appPayload: ByteArray = ByteArray(5000) { it.toByte() }): File {
        val dir = tmp("b")
        File(dir, "bootloader.bin").writeBytes(image(chip))
        File(dir, "partitions.bin").writeBytes(table(*otaTable))
        File(dir, "firmware.bin").writeBytes(image(chip, appPayload))
        return dir
    }
}
