package com.phoneesp32.app

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

    /** Writes the project folder, including its name, into a ZIP. */
    fun create(root: File, out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            root.walkTopDown().filter { it != root }.forEach { file ->
                val name = root.name + "/" + file.relativeTo(root).invariantSeparatorsPath
                zip.putNextEntry(ZipEntry(if (file.isDirectory) "$name/" else name))
                if (file.isFile) file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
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

object Analyze {
    private val include = Regex("^\\s*#\\s*include\\s*[<\"]([^>\"]+)[>\"]")

    fun summary(root: File): List<Pair<String, String>> {
        val files = Projects.tree(root).filter { it.isFile }
        val ext = files.map { it.extension.lowercase() }
        val languages = listOfNotNull(
            "Arduino sketch".takeIf { "ino" in ext },
            "C++".takeIf { "cpp" in ext || "cc" in ext },
            "C".takeIf { "c" in ext },
            "Python".takeIf { "py" in ext }
        )
        val headers = files.filter { it.extension.lowercase() in setOf("h", "hpp") }.map { it.name }.toSet()
        val includes = files.filter { it.extension.lowercase() in setOf("c", "cpp", "cc", "h", "hpp", "ino") && it.length() < 2_000_000 }
            .flatMap { f -> f.readLines().mapNotNull { include.find(it)?.groupValues?.get(1) } }
            .distinct().filter { it.substringAfterLast('/') !in headers }.sorted()
        val deps = files.filter { it.name == "platformio.ini" }
            .flatMap { PlatformIni.parse(it.readText()).values.mapNotNull { v -> v["lib_deps"] } }
            .flatMap { it.split('\n', ',') }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return listOf(
            "Files" to files.size.toString(),
            "Language" to languages.joinToString().ifEmpty { "Unknown" },
            "External includes" to includes.joinToString().ifEmpty { "None found" },
            "lib_deps" to deps.joinToString().ifEmpty { "None declared" }
        )
    }
}

object Format {
    /** Re-indents C-like code by brace depth. Block comments are left untouched. */
    fun indent(code: String): String {
        var depth = 0
        var comment = false
        return code.split('\n').joinToString("\n") { raw ->
            if (comment) {
                if ("*/" in raw) comment = false
                return@joinToString raw
            }
            val line = raw.trim()
            val bare = line.replace(Regex("\"(\\\\.|[^\"\\\\])*\"|'(\\\\.|[^'\\\\])*'"), "").substringBefore("//")
            if ("/*" in bare && "*/" !in bare) comment = true
            val closing = line.startsWith("}")
            val level = (depth - if (closing) 1 else 0).coerceAtLeast(0)
            depth = (depth + bare.count { it == '{' } - bare.count { it == '}' }).coerceAtLeast(0)
            if (line.isEmpty() || line.startsWith("#")) line else "    ".repeat(level) + line
        }
    }
}
