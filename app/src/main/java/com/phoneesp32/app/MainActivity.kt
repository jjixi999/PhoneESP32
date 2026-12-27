package com.phoneesp32.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File
import kotlin.concurrent.thread

private const val CYAN = 0xFF22D3EE.toInt()
private const val GREEN = 0xFF22C55E.toInt()

class MainActivity : AppCompatActivity() {
    private val pins = List(40) { Pin(it) }
    private val projects by lazy { File(filesDir, "projects").apply { mkdirs() } }
    private var back: (() -> Unit)? = null
    private var listener: SensorEventListener? = null
    private var sensorRestart: (() -> Unit)? = null
    private var editor: EditText? = null
    private var editing: File? = null
    private var saved = ""

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                back?.invoke() ?: finish()
            }
        })
        home()
    }

    override fun onPause() {
        super.onPause()
        unregisterSensor()
        // Keep edits if Android reclaims the app in the background.
        save()
    }

    override fun onResume() {
        super.onResume()
        sensorRestart?.invoke()
    }

    // ---------- UI helpers ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun screen(title: String, parent: (() -> Unit)?, build: LinearLayout.() -> Unit) {
        save()
        unregisterSensor()
        sensorRestart = null
        editor = null
        editing = null
        back = parent
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
        }
        body.text(title, 24f, CYAN)
        if (parent != null) body.button("← Back") { parent() }
        body.build()
        val scroll = ScrollView(this).apply {
            fitsSystemWindows = true
            addView(body)
        }
        setContentView(scroll)
    }

    private fun LinearLayout.text(value: String, size: Float = 15f, color: Int = Color.WHITE) =
        TextView(context).also {
            it.text = value
            it.textSize = size
            it.setTextColor(color)
            it.setPadding(0, dp(6), 0, dp(6))
            addView(it)
        }

    private fun LinearLayout.button(label: String, action: () -> Unit) =
        MaterialButton(context).also {
            it.text = label
            it.isAllCaps = false
            it.setOnClickListener { action() }
            addView(it, LinearLayout.LayoutParams(-1, -2))
        }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun ask(title: String, initial: String = "", done: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial) }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> done(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun confirm(title: String, done: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title)
            .setPositiveButton("Delete") { _, _ -> done() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun attempt(action: () -> Unit) {
        runCatching(action).onFailure { toast(it.message ?: "Operation failed") }
    }

    // ---------- Home ----------

    private fun home(): Unit = screen("PhoneESP32", null) {
        text("Virtual GPIO is simulated. Your phone has no ESP32 pins.", color = GREEN)
        button("Projects") { projectList() }
        button("GPIO simulator") { gpio() }
        button("Sensors") { sensors() }
    }

    // ---------- GPIO ----------

    private fun gpio(): Unit = screen("GPIO simulator", ::home) {
        text("SIMULATION ONLY: no real voltage is produced.", color = GREEN)
        pins.forEach { pin ->
            val status = text("")
            val mode = MaterialSwitch(context).apply { text = "OUTPUT" }
            val level = MaterialSwitch(context).apply { text = "HIGH" }
            val bar = SeekBar(context).apply { max = 255 }
            var syncing = false
            fun refresh() {
                syncing = true
                mode.isChecked = pin.output
                mode.isEnabled = !pin.inputOnly
                level.isChecked = pin.high
                bar.progress = pin.duty
                bar.isEnabled = pin.output
                status.text = "GPIO ${pin.number}  ${if (pin.high) "●" else "○"}  " +
                    (if (pin.output) "OUTPUT, PWM ${pin.duty}/255" else "INPUT (HIGH switch simulates a signal)")
                status.setTextColor(if (pin.high) GREEN else Color.LTGRAY)
                syncing = false
            }
            mode.setOnCheckedChangeListener { _, on -> if (!syncing) { pin.setOutput(on); refresh() } }
            level.setOnCheckedChangeListener { _, on ->
                if (!syncing) { if (pin.output) pin.write(on) else pin.drive(on); refresh() }
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, value: Int, user: Boolean) {
                    if (user) { pin.pwm(value); refresh() }
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
            addView(mode)
            addView(level)
            addView(bar)
            refresh()
        }
    }

    // ---------- Sensors ----------

    private fun unregisterSensor() {
        listener?.let { (getSystemService(Context.SENSOR_SERVICE) as SensorManager).unregisterListener(it) }
        listener = null
    }

    private fun sensors(): Unit = screen("Sensors", ::home) {
        val manager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val wanted = listOf(
            "Accelerometer (m/s²)" to Sensor.TYPE_ACCELEROMETER,
            "Gyroscope (rad/s)" to Sensor.TYPE_GYROSCOPE,
            "Magnetometer (µT)" to Sensor.TYPE_MAGNETIC_FIELD,
            "Proximity (cm)" to Sensor.TYPE_PROXIMITY,
            "Light (lux)" to Sensor.TYPE_LIGHT,
            "Pressure (hPa)" to Sensor.TYPE_PRESSURE,
            "Ambient temperature (°C)" to Sensor.TYPE_AMBIENT_TEMPERATURE,
            "Humidity (%)" to Sensor.TYPE_RELATIVE_HUMIDITY
        )
        val reading = text("Choose a sensor")
        val graph = Graph(context)
        addView(graph, LinearLayout.LayoutParams(-1, dp(160)))
        wanted.forEach { (name, type) ->
            val sensor = manager.getDefaultSensor(type)
            if (sensor == null) {
                text("$name: not on this phone", color = Color.GRAY)
            } else button(name) {
                unregisterSensor()
                graph.clear()
                val start = {
                    unregisterSensor()
                    val l = object : SensorEventListener {
                        override fun onSensorChanged(e: SensorEvent) {
                            val n = if (e.values.size >= 3 && type != Sensor.TYPE_PRESSURE) 3 else 1
                            reading.text = "$name\n" + e.values.take(n).joinToString("   ") { "%.2f".format(it) }
                            graph.add(e.values[0])
                        }
                        override fun onAccuracyChanged(s: Sensor, a: Int) {}
                    }
                    listener = l
                    manager.registerListener(l, sensor, SensorManager.SENSOR_DELAY_UI)
                    Unit
                }
                sensorRestart = start
                start()
            }
        }
        text("The graph shows the first value (X axis for motion sensors).", 12f, Color.GRAY)
    }

    // ---------- Projects ----------

    private fun importUri(uri: Uri) {
        var name = "import"
        contentResolver.query(uri, null, null, null, null)?.use {
            val column = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (it.moveToFirst() && column >= 0) name = it.getString(column)
        }
        val isZip = name.endsWith(".zip", true)
        var dest = File(projects, File(name).nameWithoutExtension.ifBlank { "project" })
        var i = 2
        val base = dest.name
        while (dest.exists()) dest = File(projects, "$base-${i++}")
        toast("Importing…")
        thread {
            val result = runCatching {
                contentResolver.openInputStream(uri)!!.use { input ->
                    if (isZip) Zips.extract(input, dest)
                    else {
                        dest.mkdirs()
                        Projects.child(dest, name).outputStream().use { input.copyTo(it) }
                        1
                    }
                }
            }
            runOnUiThread {
                result.onSuccess { toast("Imported $it file(s)"); projectList() }
                    .onFailure { dest.deleteRecursively(); toast("Import failed: ${it.message}") }
            }
        }
    }

    private fun projectList() {
        screen("Projects", ::home) {
            button("Import ZIP or file") { picker.launch(arrayOf("*/*")) }
            button("New project") {
                ask("Project name") { name ->
                    attempt {
                        val dir = Projects.child(projects, name)
                        require(dir.mkdirs()) { "Already exists" }
                        projectList()
                    }
                }
            }
            projects.listFiles().orEmpty().filter { it.isDirectory }.sorted().forEach { dir ->
                button("📁 ${dir.name}") { explorer(dir) }
            }
        }
    }

    private fun explorer(root: File) {
        screen(root.name, ::projectList) {
            button("Inspect configuration and RF safety") { inspect(root) }
            button("New file") {
                ask("File path, e.g. src/main.cpp") { path ->
                    attempt {
                        val file = Projects.child(root, path)
                        file.parentFile?.mkdirs()
                        require(file.createNewFile()) { "Already exists" }
                        explorer(root)
                    }
                }
            }
            button("Delete project") {
                confirm("Delete ${root.name}?") { root.deleteRecursively(); projectList() }
            }
            text("Tap to open. Long-press to rename or delete.", 12f, Color.GRAY)
            val files = Projects.tree(root)
            files.take(500).forEach { file ->
                val path = file.relativeTo(root).path
                val item = button((if (file.isDirectory) "📁 " else "📄 ") + path) {
                    if (file.isFile) open(root, file)
                }
                item.setOnLongClickListener { manage(root, file); true }
            }
            if (files.size > 500) text("Only the first 500 entries are shown.")
        }
    }

    private fun manage(root: File, file: File) {
        MaterialAlertDialogBuilder(this).setTitle(file.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) ask("New name", file.name) { name ->
                    attempt {
                        require('/' !in name) { "Name cannot contain /" }
                        val target = Projects.child(file.parentFile!!, name)
                        require(!target.exists() && file.renameTo(target)) { "Rename failed" }
                        explorer(root)
                    }
                } else confirm("Delete ${file.name}?") { file.deleteRecursively(); explorer(root) }
            }.show()
    }

    private fun inspect(root: File): Unit = screen("Inspector", { explorer(root) }) {
        val inis = Projects.tree(root).filter { it.name == "platformio.ini" }
        if (inis.isEmpty()) text("No platformio.ini found.")
        inis.forEach { file ->
            text(file.relativeTo(root).path, 18f, CYAN)
            attempt {
                PlatformIni.parse(file.readText()).forEach { (section, values) ->
                    text("[$section]", color = GREEN)
                    values.forEach { (k, v) -> text("$k = $v", 13f) }
                }
            }
        }
        text("RF safety check", 18f, CYAN)
        attempt {
            val found = RfScan.scan(root)
            if (found.isEmpty()) text("No known transmit-abuse keywords. This is not proof the code is safe.")
            found.forEach { text("⚠ ${it.file}:${it.line} ${it.reason}", color = 0xFFF87171.toInt()) }
        }
    }

    // ---------- Editor ----------

    private fun save() {
        val view = editor ?: return
        val file = editing ?: return
        val now = view.text.toString()
        if (now != saved && file.exists()) attempt { file.writeText(now); saved = now }
    }

    private fun open(root: File, file: File) {
        if (file.length() > 200_000) return toast("File is too large to edit (200 KB limit)")
        val content = runCatching { file.readText() }.getOrNull()
        if (content == null || '\u0000' in content || '\uFFFD' in content) return toast("Not a UTF-8 text file")
        screen(file.name, { explorer(root) }) {
            val input = EditText(context).apply {
                setText(content)
                typeface = Typeface.MONOSPACE
                textSize = 13f
                gravity = Gravity.TOP
                setHorizontallyScrolling(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            button("Save") { save(); toast("Saved") }
            button("Find next") {
                ask("Find") { query ->
                    val all = input.text.toString()
                    var at = all.indexOf(query, input.selectionEnd)
                    if (at < 0) at = all.indexOf(query)
                    if (at < 0 || query.isEmpty()) toast("Not found")
                    else { input.requestFocus(); input.setSelection(at, at + query.length) }
                }
            }
            button("Replace all") {
                ask("Find") { query ->
                    if (query.isNotEmpty()) ask("Replace with") { new ->
                        input.setText(input.text.toString().replace(query, new))
                    }
                }
            }
            addView(input, LinearLayout.LayoutParams(-1, -2))
            editor = input
            editing = file
            saved = content
            if (file.extension.lowercase() in listOf("c", "cpp", "h", "hpp", "ino")) {
                highlight(input.text)
                input.addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable) = highlight(s)
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            }
        }
    }

    private val syntax = listOf(
        Regex("\\b(void|int|char|float|double|bool|long|const|static|if|else|for|while|return|class|struct)\\b") to CYAN,
        Regex("\\b\\d+\\b") to 0xFFFBBF24.toInt(),
        Regex("\"[^\"\\n]*\"") to 0xFFF9A8D4.toInt(),
        Regex("(?m)^\\s*#\\w+") to 0xFFC084FC.toInt(),
        Regex("//[^\\n]*") to 0xFF64748B.toInt()
    )

    private fun highlight(s: Editable) {
        s.getSpans(0, s.length, ForegroundColorSpan::class.java).forEach { s.removeSpan(it) }
        if (s.length > 30_000) return // avoid lag on large files
        syntax.forEach { (regex, color) ->
            regex.findAll(s).forEach {
                s.setSpan(ForegroundColorSpan(color), it.range.first, it.range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }
}

class Graph(context: Context) : View(context) {
    private val values = ArrayDeque<Float>()
    private val paint = Paint().apply { color = CYAN; strokeWidth = 4f; isAntiAlias = true }

    fun add(v: Float) {
        values.addLast(v)
        if (values.size > 100) values.removeFirst()
        invalidate()
    }

    fun clear() {
        values.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.size < 2) return
        val min = values.minOf { it }
        val range = (values.maxOf { it } - min).coerceAtLeast(0.001f)
        fun y(v: Float) = height - 4 - (v - min) / range * (height - 8)
        for (i in 1 until values.size) {
            canvas.drawLine((i - 1) * width / 99f, y(values[i - 1]), i * width / 99f, y(values[i]), paint)
        }
    }
}
