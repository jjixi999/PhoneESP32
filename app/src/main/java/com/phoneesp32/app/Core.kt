package com.phoneesp32.app

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Pure Kotlin logic (no Android imports) so it can be tested on any JVM. */

class Pin(val number: Int) {
    var output = false
        private set
    var high = false
        private set
    var duty = 0
        private set

    // GPIO 34-39 are input-only on the classic ESP32.
    val inputOnly get() = number >= 34

    fun setOutput(on: Boolean): Boolean {
        if (on && inputOnly) return false
        output = on
        high = false
        duty = 0
        return true
    }

    fun write(value: Boolean) {
        if (!output) return
        high = value
        duty = if (value) 255 else 0
    }

    fun pwm(value: Int) {
        if (!output) return
        duty = value.coerceIn(0, 255)
        high = duty > 0
    }

    /** Simulates an external signal applied to an input pin. */
    fun drive(value: Boolean) {
        if (!output) high = value
    }
}

object Zips {
    private const val MAX_BYTES = 100L * 1024 * 1024
    private const val MAX_ENTRIES = 3000

    /** Extracts into dest, rejecting path traversal and oversized archives. */
    fun extract(input: InputStream, dest: File): Int {
        val root = dest.canonicalFile
        root.mkdirs()
        var total = 0L
        var count = 0
        ZipInputStream(input).use { zip ->
            val buffer = ByteArray(8192)
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= MAX_ENTRIES) { "Too many files in ZIP" }
                val out = File(root, entry.name).canonicalFile
                require(out.path.startsWith(root.path + File.separator)) { "Unsafe path: ${entry.name}" }
                if (entry.isDirectory) {
                    out.mkdirs()
                    continue
                }
                out.parentFile?.mkdirs()
                out.outputStream().use { stream ->
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BYTES) { "ZIP expands beyond 100 MB" }
                        stream.write(buffer, 0, n)
                    }
                }
            }
        }
        require(count > 0) { "Not a ZIP file, or it is empty" }
        return count
    }
}

object PlatformIni {
    /** Parses sections and keys, including indented multi-line values. */
    fun parse(text: String): Map<String, Map<String, String>> {
        val result = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var section: LinkedHashMap<String, String>? = null
        var key: String? = null
        for (raw in text.lines()) {
            val line = raw.replace(Regex("(^|\\s)[;#].*$"), "").trimEnd()
            if (line.isBlank()) continue
            val trimmed = line.trim()
            if (!line[0].isWhitespace() && trimmed.startsWith("[") && trimmed.endsWith("]")) {
                section = result.getOrPut(trimmed.drop(1).dropLast(1)) { LinkedHashMap() }
                key = null
            } else if (line[0].isWhitespace() && key != null) {
                section?.let { s -> s[key!!] = listOf(s[key!!].orEmpty(), trimmed).filter { it.isNotEmpty() }.joinToString("\n") }
            } else if ('=' in trimmed) {
                key = trimmed.substringBefore('=').trim()
                section?.put(key!!, trimmed.substringAfter('=').trim())
            }
        }
        return result
    }
}

data class Finding(val file: String, val line: Int, val reason: String)

object RfScan {
    private val rules = listOf(
        Regex("\\besp_wifi_80211_tx\\b") to "Raw 802.11 frame injection",
        Regex("\\b(startConstCarrier|esp_phy_tx_contin|esp_phy_cbw40m_en)\\b|esp_phy_\\w*tx\\w*tone") to "Continuous carrier transmission",
        Regex("(?i)deauth") to "Deauthentication reference",
        Regex("(?i)\\bjam(mer|ming)?(_?\\w*)?\\s*\\(") to "Function that appears to jam"
    )
    private val sources = setOf("c", "cpp", "cc", "h", "hpp", "ino")

    /** Keyword heuristic only. A clean result does not prove firmware is safe. */
    fun scan(root: File): List<Finding> = root.walkTopDown()
        .filter { it.isFile && it.extension.lowercase() in sources && it.length() < 2_000_000 }
        .flatMap { file ->
            file.readLines().asSequence().withIndex().flatMap { (i, text) ->
                val code = text.substringBefore("//")
                rules.asSequence().filter { it.first.containsMatchIn(code) }
                    .map { Finding(file.relativeTo(root).path, i + 1, it.second) }
            }
        }.toList()
}

object Projects {
    /** Resolves a user-supplied name, refusing anything outside the project. */
    fun child(root: File, path: String): File {
        val base = root.canonicalFile
        val file = File(base, path).canonicalFile
        require(path.isNotBlank() && file.path.startsWith(base.path + File.separator)) { "Invalid name" }
        return file
    }

    fun tree(root: File): List<File> =
        root.walkTopDown().onEnter { it.name != ".pio" && it.name != ".git" }
            .filter { it != root }.sortedBy { it.path }.toList()
}
