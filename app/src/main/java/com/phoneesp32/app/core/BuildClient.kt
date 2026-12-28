package com.phoneesp32.app.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Client for tools/pe32c_build_server.py, which compiles source projects on a computer. */
class BuildClient(
    private val base: String, private val key: String,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) }
) {
    @Volatile var cancelled = false

    private fun connection(path: String): HttpURLConnection {
        if (base.isBlank()) fail("No build server set. Add one in Settings, or import a ZIP that already contains binaries.")
        return open(URL(base.trimEnd('/') + path)).apply {
            connectTimeout = 5000
            readTimeout = 60_000
            setRequestProperty("X-PE32C-Key", key)
        }
    }

    private fun HttpURLConnection.body(): ByteArray {
        val code = responseCode
        if (code == 401) fail("The build server rejected the key")
        if (code != 200) fail("Build server error $code: " + errorStream?.bufferedReader()?.readText().orEmpty().take(300))
        return inputStream.use { it.readBytes() }
    }

    private fun <T> network(block: () -> T): T = try {
        block()
    } catch (e: java.io.IOException) {
        fail("Cannot reach the build server at $base: ${e.message}")
    }

    fun environment(): String = network {
        val j = Json.obj(String(connection("/env").body()))
        "PlatformIO: ${j["platformio"]}\narduino-cli: ${j["arduino_cli"]}\nESP-IDF: ${j["idf"]}"
    }

    /** Uploads the unchanged project ZIP, streams the log, and writes the result ZIP to [out]. */
    fun build(zip: File, chip: Chip, environment: String?, out: File, log: (String) -> Unit) = network {
        val start = connection("/build")
        start.requestMethod = "POST"
        start.doOutput = true
        start.setRequestProperty("Content-Type", "application/zip")
        start.setRequestProperty("X-PE32C-Chip", chip.id)
        if (environment != null) start.setRequestProperty("X-PE32C-Env", environment)
        start.setFixedLengthStreamingMode(zip.length())
        start.outputStream.use { o -> zip.inputStream().use { it.copyTo(o) } }
        val id = Json.obj(String(start.body()))["id"] as? String ?: fail("Build server gave no job id")
        var shown = 0L
        while (true) {
            if (cancelled) fail("Stopped waiting for the build")
            val j = Json.obj(String(connection("/jobs/$id?from=$shown").body()))
            (j["log"] as? String)?.takeIf { it.isNotEmpty() }?.let(log)
            shown = j["next"] as? Long ?: shown
            when (j["state"]) {
                "done" -> break
                "failed" -> fail("Build failed: ${j["error"]}")
            }
            sleep(1000)
        }
        out.writeBytes(connection("/jobs/$id/artifact").body())
    }
}
