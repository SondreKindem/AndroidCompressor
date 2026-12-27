package dev.compressor.ui

import android.os.storage.StorageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.Mode
import dev.compressor.ScanOptions
import dev.compressor.ScanStore
import dev.compressor.extensionOf
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Entry(val file: File, val isDir: Boolean, val size: Long)

/** Folder browser. The system picker refuses storage roots and Download, and picks one folder at a time. */
@Composable
fun AddScreen(
    app: App, mode: Mode, extensions: List<String>, scan: ScanStore, action: String,
    onPick: (List<File>, ScanOptions) -> Unit, onClose: () -> Unit,
) {
    val volumes = remember {
        app.getSystemService(StorageManager::class.java).storageVolumes
            .mapNotNull { v -> v.directory?.let { it to v.getDescription(app) } }
    }
    val options by scan.options.collectAsStateWithLifecycle()
    var dir by remember { mutableStateOf(volumes.singleOrNull()?.first) }
    var selected by remember { mutableStateOf(emptySet<File>()) }
    var editing by remember { mutableStateOf(false) }

    fun up() {
        val current = dir
        when {
            current == null -> onClose()
            volumes.any { it.first == current } -> if (volumes.size > 1) dir = null else onClose()
            else -> dir = current.parentFile
        }
    }
    BackHandler { up() }

    val entries by produceState<List<Entry>?>(null, dir, options.hidden) {
        value = null
        value = withContext(Dispatchers.IO) {
            dir?.listFiles().orEmpty()
                .filter { options.hidden || !it.name.startsWith(".") }
                .map { val d = it.isDirectory; Entry(it, d, if (d) 0 else it.length()) }
                .filter { it.isDir || extensionOf(it.file.path) in extensions }
                .sortedWith(compareBy({ !it.isDir }, { it.file.name.lowercase() }))
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ up() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Up") }
            Text(dir?.path ?: "Storage", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.StartEllipsis)
            TextButton(onClose) { Text("Close") }
        }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(
                describe(options, extensions), Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton({ editing = true }) { Text("Conditions") }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (dir == null) items(volumes) { (root, name) ->
                Text(name, Modifier.fillMaxWidth().clickable { dir = root }.padding(16.dp))
            }
            items(entries.orEmpty(), key = { it.file.path }) { e ->
                val toggle = { selected = if (e.file in selected) selected - e.file else selected + e.file }
                Row(
                    Modifier.fillMaxWidth().clickable { if (e.isDir) dir = e.file else toggle() }.padding(vertical = 4.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
                ) {
                    Checkbox(e.file in selected, { toggle() })
                    if (!e.isDir) Thumbnail(e.file.path)
                    Text(
                        if (e.isDir) "${e.file.name}/" else e.file.name,
                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    )
                    if (!e.isDir) Text(formatSize(e.size), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val current = dir
        if (selected.isNotEmpty() || current != null) Button(
            {
                onPick(selected.toList().ifEmpty { listOf(current!!) }, options)
                onClose()
            },
            Modifier.fillMaxWidth(),
        ) { Text(if (selected.isEmpty()) "$action this whole folder" else "$action ${selected.size} selected") }
    }

    if (editing) AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("Only include files that match") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                FilterEditor(options.filter, extensions, sizeUnit(mode)) { scan.update(options.copy(filter = it)) }
                SwitchRow("Include subfolders", null, options.subfolders) { scan.update(options.copy(subfolders = it)) }
                SwitchRow("Include hidden files", null, options.hidden) { scan.update(options.copy(hidden = it)) }
                Text("Files you tick one by one are always included.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ editing = false }) { Text("Done") } },
    )
}

private fun describe(o: ScanOptions, all: List<String>) = buildList {
    val f = o.filter
    add(if (f.extensions.size == all.size) "All types" else f.extensions.sorted().joinToString().ifEmpty { "No types" })
    if (f.minBytes > 0) add("over ${formatSize(f.minBytes)}")
    if (f.maxBytes != Long.MAX_VALUE) add("under ${formatSize(f.maxBytes)}")
    if (f.pathContains.isNotBlank()) add("\"${f.pathContains.trim()}\"")
    add(if (o.subfolders) "with subfolders" else "no subfolders")
}.joinToString(", ")
