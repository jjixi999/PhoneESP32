package com.phoneesp32.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class Doc(val file: File, text: String) {
    var value by mutableStateOf(TextFieldValue(text))
    private var saved = text

    fun save(store: Store) {
        val now = value.text
        if (now == saved || !file.exists()) return
        runCatching { file.writeText(now) }
            .onSuccess { saved = now; store.report(true) }
            .onFailure { store.report(false, it.message ?: file.name) }
    }
}

class Workspace(context: Context, private val store: Store) {
    val home = File(context.filesDir, "projects").apply { mkdirs() }
    var project by mutableStateOf<File?>(null)
    var revision by mutableIntStateOf(0)
    val tabs = mutableStateListOf<Doc>()
    var current by mutableStateOf<Doc?>(null)

    fun open(file: File): Boolean {
        val doc = tabs.firstOrNull { it.file == file } ?: run {
            if (file.length() > 200_000) return false
            val text = runCatching { file.readText() }.getOrNull() ?: return false
            if ('\u0000' in text || '\uFFFD' in text) return false
            Doc(file, text).also { tabs.add(it) }
        }
        current = doc
        return true
    }

    fun close(doc: Doc) {
        if (store.autosave) doc.save(store)
        tabs.remove(doc)
        if (current == doc) current = tabs.lastOrNull()
    }

    /** Closes tabs at or below a path before it is renamed or deleted. */
    fun closeUnder(file: File) =
        tabs.filter { it.file == file || it.file.path.startsWith(file.path + File.separator) }.forEach { close(it) }

    fun saveAll() = tabs.forEach { it.save(store) }

    fun fresh(name: String): File {
        val base = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim('.', ' ').ifEmpty { "project" }
        var dir = File(home, base)
        var i = 2
        while (dir.exists()) dir = File(home, "$base-${i++}")
        return dir
    }
}

private fun displayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) return it.getString(0)
    }
    return "import"
}

private fun importFile(context: Context, ws: Workspace, uri: Uri): File {
    val name = displayName(context, uri)
    val zip = name.endsWith(".zip", true)
    val dest = ws.fresh(if (zip) name.dropLast(4) else name.substringBeforeLast('.'))
    try {
        context.contentResolver.openInputStream(uri)!!.use { input ->
            if (zip) Zips.extract(input, dest)
            else {
                dest.mkdirs()
                Projects.child(dest, name).outputStream().use { input.copyTo(it) }
            }
        }
    } catch (e: Exception) {
        dest.deleteRecursively()
        throw e
    }
    // A ZIP holding a single top folder becomes that folder, so paths are not doubled.
    val only = dest.listFiles()?.singleOrNull()?.takeIf { zip && it.isDirectory } ?: return dest
    val flat = ws.fresh(only.name)
    return if (only.renameTo(flat)) flat.also { dest.delete() } else dest
}

private fun importFolder(context: Context, ws: Workspace, tree: Uri): File {
    val resolver = context.contentResolver
    val rootId = DocumentsContract.getTreeDocumentId(tree)
    val rootName = displayName(context, DocumentsContract.buildDocumentUriUsingTree(tree, rootId))
    val dest = ws.fresh(rootName)
    var total = 0L
    var count = 0
    fun walk(id: String, into: File) {
        into.mkdirs()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        resolver.query(children, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                require(++count <= 3000) { "Folder has too many files" }
                val target = Projects.child(into, c.getString(1))
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) walk(c.getString(0), target)
                else resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)))!!.use { input ->
                    target.outputStream().use { total += input.copyTo(it) }
                    require(total <= 100L * 1024 * 1024) { "Folder exceeds 100 MB" }
                }
            }
        }
    }
    try {
        walk(rootId, dest)
    } catch (e: Exception) {
        dest.deleteRecursively()
        throw e
    }
    return dest
}

@Composable
fun ProjectsScreen(ws: Workspace, store: Store, back: () -> Unit, edit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    var selected by remember { mutableStateOf<File?>(null) }
    var query by remember { mutableStateOf("") }

    fun run(action: () -> Unit) {
        runCatching(action).onFailure { message = it.message ?: "Operation failed" }
        ws.revision++
    }

    fun import(block: () -> File) {
        message = "Importing…"
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }
                .onSuccess { ws.project = it; message = "Imported ${it.name}"; store.report(true) }
                .onFailure { message = "Import failed: ${it.message}" }
            ws.revision++
        }
    }

    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) import { importFile(context, ws, uri) }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) import { importFolder(context, ws, uri) }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val root = ws.project
        if (uri != null && root != null) scope.launch {
            message = runCatching {
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)!!.use { Zips.create(root, it) } }
                "Exported ${root.name}.zip"
            }.getOrElse { "Export failed: ${it.message}" }
        }
    }

    val root = ws.project?.takeIf { it.exists() }
    Page(root?.name ?: "Projects", if (root == null) back else ({ ws.project = null; selected = null }), store) {
        if (message.isNotEmpty()) Text(message, color = Cyan)
        val revision = ws.revision
        if (root == null) {
            Action("Import ZIP or file") { pickFile.launch(arrayOf("*/*")) }
            Action("Import folder") { pickFolder.launch(null) }
            Action("New project") {
                prompt = "Project name" to { name -> run { require(name.isNotBlank()) { "Name required" }; ws.project = ws.fresh(name).apply { mkdirs() } } }
            }
            remember(revision) { ws.home.listFiles().orEmpty().filter { it.isDirectory }.sorted() }.forEach { dir ->
                Action("📁 ${dir.name}") { ws.project = dir; message = "" }
            }
        } else {
            val files = remember(root, revision) { Projects.tree(root) }
            Panel {
                val info = remember(root, revision) { runCatching { Analyze.summary(root) }.getOrDefault(emptyList()) }
                info.forEach { (k, v) -> Text("$k: $v", fontSize = 13.sp) }
                remember(root, revision) {
                    runCatching {
                        files.filter { it.name == "platformio.ini" }.flatMap { PlatformIni.parse(it.readText()).entries }
                    }.getOrDefault(emptyList())
                }.forEach { (section, values) ->
                    Text("[$section]", color = Green)
                    values.forEach { (k, v) -> Text("$k = $v", fontSize = 12.sp) }
                }
            }
            Panel {
                Text("RF safety check", color = Cyan)
                val found = remember(root, revision) { runCatching { RfScan.scan(root) }.getOrDefault(emptyList()) }
                if (found.isEmpty()) Note("No known transmit-abuse keywords. This does not prove the code is safe.")
                found.forEach { Text("⚠ ${it.file}:${it.line} ${it.reason}", color = Red, fontSize = 12.sp) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ prompt = "File path, e.g. src/main.cpp" to { p -> run { val f = Projects.child(root, p); f.parentFile?.mkdirs(); require(f.createNewFile()) { "Already exists" } } } }) { Text("+ File") }
                TextButton({ prompt = "Folder path" to { p -> run { require(Projects.child(root, p).mkdirs()) { "Already exists" } } } }) { Text("+ Folder") }
                TextButton({ ws.saveAll(); export.launch("${root.name}.zip") }) { Text("Export ZIP") }
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("Search names and contents") }, singleLine = true)
            val shown = remember(files, query) {
                if (query.isBlank()) files else files.filter { f ->
                    f.relativeTo(root).path.contains(query, true) ||
                        (f.isFile && f.length() < 200_000 && runCatching { f.readText().contains(query, true) }.getOrDefault(false))
                }
            }
            shown.take(400).forEach { file ->
                val depth = file.relativeTo(root).invariantSeparatorsPath.count { it == '/' }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(
                        onClick = {
                            if (file.isFile) {
                                if (ws.open(file)) edit() else message = "Not an editable text file (or over 200 KB)"
                            }
                        },
                        modifier = Modifier.weight(1f).padding(start = (depth * 16).dp)
                    ) { Text((if (file.isDirectory) "📁 " else "📄 ") + file.name, Modifier.fillMaxWidth(), color = Color.White) }
                    TextButton({ selected = if (selected == file) null else file }) { Text("⋮") }
                }
                if (selected == file) Row {
                    TextButton({
                        prompt = "New name" to { n -> run {
                            require('/' !in n) { "Name cannot contain /" }
                            val target = Projects.child(file.parentFile!!, n)
                            require(!target.exists()) { "Already exists" }
                            ws.closeUnder(file)
                            require(file.renameTo(target)) { "Rename failed" }
                            selected = null
                        } }
                    }) { Text("Rename") }
                    TextButton({ run { ws.closeUnder(file); require(file.deleteRecursively()) { "Delete failed" }; selected = null } }) { Text("Confirm delete", color = Red) }
                }
            }
            if (shown.size > 400) Note("Showing the first 400 entries. Use search to narrow.")
            TextButton({
                prompt = "Type DELETE to remove this project" to { t ->
                    if (t == "DELETE") run { ws.closeUnder(root); root.deleteRecursively(); ws.project = null }
                }
            }) { Text("Delete project", color = Red) }
        }
    }
    prompt?.let { (title, done) -> Prompt(title, onDismiss = { prompt = null }, onDone = done) }
}

private val syntax = listOf(
    Regex("\\b(void|int|char|float|double|bool|long|const|static|if|else|for|while|return|class|struct|uint8_t|uint32_t)\\b") to Color(0xFF22D3EE),
    Regex("\\b\\d+\\b") to Color(0xFFFBBF24),
    Regex("\"[^\"\\n]*\"") to Color(0xFFF9A8D4),
    Regex("(?m)^\\s*#\\w+") to Color(0xFFC084FC),
    Regex("//[^\\n]*") to Color(0xFF64748B)
)

private val highlighter = VisualTransformation { source ->
    val builder = AnnotatedString.Builder(source.text)
    if (source.length < 30_000) syntax.forEach { (regex, color) ->
        regex.findAll(source.text).forEach { builder.addStyle(SpanStyle(color = color), it.range.first, it.range.last + 1) }
    }
    TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
}

@Composable
fun EditorScreen(ws: Workspace, store: Store, back: () -> Unit) {
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val doc = ws.current

    if (doc != null) LaunchedEffect(doc, doc.value.text) {
        delay(700)
        if (store.autosave) doc.save(store)
    }

    Page("Code Editor", back, store) {
        if (doc == null) {
            Note("Open a file from Projects to start editing.")
            return@Page
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ws.tabs.forEach { tab -> FilterChip(tab == doc, { ws.current = tab }, { Text(tab.file.name) }) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({ doc.save(store) }) { Text("Save") }
            TextButton({ doc.value = TextFieldValue(Format.indent(doc.value.text)) }) { Text("Format") }
            TextButton({ ws.close(doc) }) { Text("Close tab") }
        }
        OutlinedTextField(find, { find = it }, Modifier.fillMaxWidth(), label = { Text("Find") }, singleLine = true)
        OutlinedTextField(replace, { replace = it }, Modifier.fillMaxWidth(), label = { Text("Replace with") }, singleLine = true)
        Row {
            TextButton({
                val text = doc.value.text
                var at = if (find.isEmpty()) -1 else text.indexOf(find, doc.value.selection.max)
                if (at < 0 && find.isNotEmpty()) at = text.indexOf(find)
                if (at < 0) message = "Not found"
                else {
                    doc.value = doc.value.copy(selection = TextRange(at, at + find.length))
                    message = "Found on line ${text.take(at).count { it == '\n' } + 1}"
                }
            }) { Text("Find next") }
            TextButton({ if (find.isNotEmpty()) doc.value = TextFieldValue(doc.value.text.replace(find, replace)) }) { Text("Replace all") }
        }
        if (message.isNotEmpty()) Note(message)
        val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White)
        val lines = doc.value.text.count { it == '\n' } + 1
        Panel {
            Row {
                Text((1..lines).joinToString("\n"), style = style.copy(color = Color(0xFF64748B)), modifier = Modifier.padding(end = 8.dp))
                Column(Modifier.horizontalScroll(rememberScrollState())) {
                    BasicTextField(
                        value = doc.value,
                        onValueChange = { doc.value = it },
                        textStyle = style,
                        cursorBrush = SolidColor(Cyan),
                        keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Ascii),
                        visualTransformation = highlighter
                    )
                }
            }
        }
        Note("To build and install, export the project ZIP, then import it under USB OTG, Wi-Fi or Bluetooth.")
    }
}
