package com.phoneesp32.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.phoneesp32.app.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Status(val label: String) {
    Disconnected("Disconnected"), Searching("Searching"), Connecting("Connecting"), Connected("Connected"),
    Imported("ZIP Imported"), Validating("Validating"), Building("Building"), Flashing("Flashing"),
    Verifying("Verifying"), Completed("Completed"), Unconfirmed("Sent, not confirmed"), Failed("Failed")
}

class Settings(context: Context) {
    private val p = context.getSharedPreferences("pe32c", Context.MODE_PRIVATE)
    private fun edit(block: android.content.SharedPreferences.Editor.() -> Unit) = p.edit().apply(block).apply()

    private var accentState by mutableStateOf(p.getInt("accent", 0))
    var accentIndex: Int
        get() = accentState
        set(v) { accentState = v; edit { putInt("accent", v) }; applyTheme() }
    private var stripesState by mutableStateOf(p.getBoolean("stripes", true))
    var stripes: Boolean
        get() = stripesState
        set(v) { stripesState = v; edit { putBoolean("stripes", v) } }
    private var chipState by mutableStateOf(Chip.fromId(p.getString("chip", "esp32")))
    var defaultChip: Chip?
        get() = chipState
        set(v) { chipState = v; edit { putString("chip", v?.id ?: "none") } }
    private var keepState by mutableStateOf(p.getBoolean("keepZip", true))
    var keepWorkspace: Boolean
        get() = keepState
        set(v) { keepState = v; edit { putBoolean("keepZip", v) } }
    private var urlState by mutableStateOf(p.getString("buildUrl", "")!!)
    var buildUrl: String
        get() = urlState
        set(v) { urlState = v; edit { putString("buildUrl", v.trim()) } }
    private var buildKeyState by mutableStateOf(p.getString("buildKey", "")!!)
    var buildKey: String
        get() = buildKeyState
        set(v) { buildKeyState = v; edit { putString("buildKey", v) } }
    private var deviceKeyState by mutableStateOf(p.getString("deviceKey", "")!!)
    var deviceKey: String
        get() = deviceKeyState
        set(v) { deviceKeyState = v; edit { putString("deviceKey", v) } }
    private var baudState by mutableStateOf(p.getInt("baud", 115200))
    var baud: Int
        get() = baudState
        set(v) { baudState = v; edit { putInt("baud", v) } }
    private var resetState by mutableStateOf(p.getBoolean("autoReset", true))
    var autoReset: Boolean
        get() = resetState
        set(v) { resetState = v; edit { putBoolean("autoReset", v) } }

    val accents = listOf("Electric blue" to 0xFF19C3FF, "Neon azure" to 0xFF3D8BFF, "Ice" to 0xFF7DE3FF)
    fun applyTheme() { accent = androidx.compose.ui.graphics.Color(accents[accentIndex.coerceIn(0, accents.lastIndex)].second) }
}

class History(context: Context) {
    private val file = File(context.filesDir, "install-history.log")
    fun add(line: String) {
        runCatching {
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            file.appendText("$time  $line\n")
            if (file.length() > 100_000) file.writeText(file.readLines().takeLast(300).joinToString("\n", postfix = "\n"))
        }
    }
    fun list(): List<String> = runCatching { file.readLines().reversed() }.getOrDefault(emptyList())
    fun clear() { file.delete() }
}

/** One import pipeline. Each workflow has its own instance and its own workspace folder. */
class FirmwareSession(
    private val context: Context, val workflow: Workflow,
    private val settings: Settings, private val history: History
) {
    private val dir = File(context.filesDir, "workspaces/${workflow.id}")
    private val original get() = File(dir, "original.zip")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var status by mutableStateOf(Status.Disconnected)
    var progress by mutableFloatStateOf(-1f)
    var message by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var fileName by mutableStateOf<String?>(null)
        private set
    var analysis by mutableStateOf<Analysis?>(null)
        private set
    var plan by mutableStateOf<FlashPlan?>(null)
        private set
    val log = mutableStateListOf<String>()
    var cancel: () -> Unit = {}

    fun line(text: String) {
        text.lines().filter { it.isNotBlank() }.forEach { log.add(it) }
        while (log.size > 300) log.removeAt(0)
    }

    /** Runs one operation at a time, turning any failure into a readable message. */
    fun run(state: Status, block: FirmwareSession.() -> Unit) {
        if (busy) return
        busy = true
        status = state
        progress = -1f
        message = ""
        cancel = {}
        scope.launch {
            try {
                block()
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                status = Status.Failed
                message = when (e) {
                    is FirmwareException, is IllegalArgumentException -> e.message ?: "Failed"
                    is SecurityException -> "Android denied permission: ${e.message}"
                    is java.io.IOException -> "Connection or storage error: ${e.message}"
                    is OutOfMemoryError -> "The firmware is too large for this phone's memory"
                    else -> "${e.javaClass.simpleName}: ${e.message}"
                }
                line("ERROR: $message")
                if (state == Status.Flashing || state == Status.Verifying)
                    history.add("${workflow.title}: ${fileName ?: "?"} → Failed. $message")
            } finally {
                progress = -1f
                busy = false
            }
        }
    }

    fun import(uri: Uri) = run(Status.Validating) {
        analysis = null
        plan = null
        fileName = null
        log.clear()
        dir.deleteRecursively()
        dir.mkdirs()
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "firmware.zip"
        if (!name.endsWith(".zip", true)) fail("Choose a .zip file. '$name' is not one.")
        var total = 0L
        (context.contentResolver.openInputStream(uri) ?: fail("Could not open the file")).use { input ->
            original.outputStream().use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > ZipGuard.MAX_BYTES) fail("The ZIP is larger than 100 MB")
                    out.write(buffer, 0, n)
                }
            }
        }
        fileName = name
        status = Status.Imported
        line("Imported $name (${total / 1024} KB)")
        inspect(null)
    }

    fun selectEnvironment(env: String) = run(Status.Validating) { inspect(env) }

    private fun inspect(env: String?) {
        status = Status.Validating
        plan = null
        val src = File(dir, "src")
        line("Checking and extracting…")
        ZipGuard.extract(original, src)
        val result = Analyzer.analyze(src, workflow, settings.defaultChip, env)
        analysis = result
        result.warnings.forEach { line("Warning: $it") }
        if (!result.ok) fail(result.errors.joinToString("\n"))
        plan = result.plan
        status = Status.Imported
        message = if (result.needsBuild) "Project accepted. Build it next." else "Compiled firmware accepted."
        line(message)
    }

    fun build() = run(Status.Building) {
        val a = analysis?.takeIf { it.ok } ?: fail("Import a valid project first")
        val chip = a.chip ?: fail("No target board identified")
        val client = BuildClient(settings.buildUrl, settings.buildKey, { openLocal(context, it) })
        cancel = { client.cancelled = true }
        val out = File(dir, "build.zip")
        client.build(original, chip, a.environment, out) { line(it) }
        val unpacked = File(dir, "build")
        ZipGuard.extract(out, unpacked)
        val built = FlashPlans.find(unpacked) ?: fail("The build produced no flashable firmware")
        if (built.chip != chip) fail("The build produced ${built.chip.label} firmware for a ${chip.label} project")
        plan = built
        status = Status.Imported
        message = "Build finished: ${built.app.data.size / 1024} KB application"
        line(message)
    }

    /** True when the new image keeps the wireless update service this workflow needs. */
    fun keepsUpdater(): Boolean {
        val app = plan?.app?.data ?: return true
        return when (workflow) {
            Workflow.USB -> true
            Workflow.WIFI -> Analyzer.contains(app, MARKER_WIFI)
            Workflow.BLUETOOTH -> Analyzer.contains(app, MARKER_BLE)
        }
    }

    fun finished(result: Status, detail: String) {
        status = result
        message = detail
        line(detail)
        history.add("${workflow.title}: ${fileName ?: "?"} → ${result.label}. $detail")
        if (result == Status.Completed && !settings.keepWorkspace) { dir.deleteRecursively(); fileName = null; analysis = null; plan = null }
    }

    /** Deletes this workflow's temporary files. */
    fun clear() {
        if (busy) return
        dir.deleteRecursively()
        fileName = null
        analysis = null
        plan = null
        log.clear()
        message = ""
        status = Status.Disconnected
    }
}
