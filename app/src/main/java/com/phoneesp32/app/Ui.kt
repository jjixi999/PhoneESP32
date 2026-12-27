package com.phoneesp32.app

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val Cyan = Color(0xFF22D3EE)
val Green = Color(0xFF22C55E)
val Red = Color(0xFFF87171)
val Navy = Color(0xFF030814)
val CardBlue = Color(0xFF0B1730)
val Blue = Color(0xFF0A66E8)

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Blue, onPrimary = Color.White, secondary = Cyan, background = Navy,
        onBackground = Color.White, surface = CardBlue, onSurface = Color.White
    ),
    content = content
)

/** Local persistence. Nothing secret is stored: the app never asks for Wi-Fi passwords. */
class Store(private val context: Context) {
    private val prefs = context.getSharedPreferences("phoneesp32", Context.MODE_PRIVATE)
    var status by mutableStateOf("")
        private set
    var autosave by mutableStateOf(prefs.getBoolean("autosave", true))
        private set

    fun enableAutosave(on: Boolean) {
        autosave = on
        report(prefs.edit().putBoolean("autosave", on).commit())
    }

    fun get(key: String): Set<String> = prefs.getStringSet(key, emptySet())!!.toSet()

    fun put(key: String, values: Set<String>) {
        if (autosave) report(prefs.edit().putStringSet(key, values).commit())
    }

    fun report(ok: Boolean, error: String = "storage write failed") {
        status = if (ok) "✓ Saved" else "⚠ Save error: $error"
    }

    private fun logFile(name: String) = File(context.filesDir, "logs/$name.log")

    fun log(name: String, line: String) {
        if (!autosave) return
        runCatching {
            val file = logFile(name)
            file.parentFile?.mkdirs()
            if (file.length() > 100_000) file.writeText(file.readLines().takeLast(300).joinToString("\n", postfix = "\n"))
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("$time  $line\n")
        }.onFailure { report(false, it.message ?: "log") }.onSuccess { report(true) }
    }

    fun history(name: String): List<String> =
        runCatching { logFile(name).readLines().takeLast(30).reversed() }.getOrDefault(emptyList())

    fun clearLogs() = report(File(context.filesDir, "logs").deleteRecursively())
}

@Composable
fun Page(title: String, back: (() -> Unit)?, store: Store, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (back != null) TextButton(onClick = back) { Text("← Back", color = Cyan) }
            if (store.status.isNotEmpty()) Text(store.status, color = if (store.status.startsWith("✓")) Green else Red, fontSize = 12.sp)
        }
        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Cyan)
        content()
    }
}

@Composable
fun Panel(content: @Composable ColumnScope.() -> Unit) = Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = CardBlue),
    border = BorderStroke(1.dp, Blue.copy(alpha = 0.6f))
) {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

@Composable
fun Action(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text(label) }

@Composable
fun Note(text: String) = Text(text, color = Color(0xFF94A3B8), fontSize = 12.sp)

@Composable
fun Prompt(title: String, initial: String = "", onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value, { value = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onDismiss(); onDone(value) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun Graph(values: List<Float>) {
    Canvas(Modifier.fillMaxWidth().height(120.dp)) {
        if (values.size < 2) return@Canvas
        val min = values.minOf { it }
        val range = (values.maxOf { it } - min).coerceAtLeast(0.001f)
        fun point(i: Int) = Offset(i * size.width / 99f, size.height - (values[i] - min) / range * size.height)
        for (i in 1 until values.size) drawLine(Cyan, point(i - 1), point(i), strokeWidth = 4f)
    }
}
