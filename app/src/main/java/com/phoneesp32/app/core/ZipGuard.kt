package com.phoneesp32.app.core

import java.io.File
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Inspects an archive fully before anything is written, and never modifies the original. */
object ZipGuard {
    const val MAX_BYTES = 100L * 1024 * 1024
    const val MAX_ENTRIES = 3000

    fun inspect(zip: File): List<String> = open(zip).use { z ->
        val entries = z.entries().toList()
        if (entries.isEmpty()) fail("The ZIP is empty")
        if (entries.size > MAX_ENTRIES) fail("The ZIP holds more than $MAX_ENTRIES files")
        var total = 0L
        val seen = HashSet<String>()
        entries.forEach { e ->
            val name = e.name.replace('\\', '/')
            if (name.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(name) ||
                name.split('/').any { it == ".." } || '\u0000' in name
            ) fail("Unsafe path in ZIP: ${e.name}")
            if (!seen.add(name.trimEnd('/').lowercase()) && !e.isDirectory) fail("Duplicate entry in ZIP: ${e.name}")
            total += e.size.coerceAtLeast(0)
            if (total > MAX_BYTES) fail("The ZIP expands beyond 100 MB")
        }
        entries.map { it.name }
    }

    /** Extracts into an emptied dest. Declared sizes are not trusted, and CRCs are checked. */
    fun extract(zip: File, dest: File): Int {
        inspect(zip)
        dest.deleteRecursively()
        val root = dest.canonicalFile
        if (!root.mkdirs()) fail("Could not create the workspace")
        var total = 0L
        var count = 0
        try {
            open(zip).use { z ->
                val buffer = ByteArray(16384)
                z.entries().toList().forEach { e ->
                    val out = File(root, e.name.replace('\\', '/')).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator)) fail("Unsafe path in ZIP: ${e.name}")
                    if (e.isDirectory) { out.mkdirs(); return@forEach }
                    out.parentFile?.mkdirs()
                    val crc = java.util.zip.CRC32()
                    z.getInputStream(e).use { input ->
                        out.outputStream().use { o ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BYTES) fail("The ZIP expands beyond 100 MB")
                                crc.update(buffer, 0, n)
                                o.write(buffer, 0, n)
                            }
                        }
                    }
                    if (e.crc >= 0 && crc.value != e.crc) fail("Corrupted ZIP: ${e.name} failed its CRC check")
                    count++
                }
            }
        } catch (e: ZipException) {
            dest.deleteRecursively()
            fail("Corrupted ZIP: ${e.message}")
        } catch (e: Exception) {
            dest.deleteRecursively()
            throw e
        }
        return count
    }

    private fun open(zip: File) = try {
        ZipFile(zip)
    } catch (e: java.io.IOException) {
        fail("This is not a readable ZIP file (${e.message})")
    }
}
