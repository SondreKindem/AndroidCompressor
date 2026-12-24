package dev.compressor.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import dev.compressor.App
import dev.compressor.CompressionService
import dev.compressor.FileFilter
import dev.compressor.Item
import dev.compressor.Mode
import dev.compressor.Status
import dev.compressor.StatusTotal
import dev.compressor.Workspace
import dev.compressor.video.Native
import kotlinx.coroutines.launch

private val STATUS_NAMES = listOf("Waiting", "Working", "Done", "Skipped", "Failed")

@Composable
fun QueueScreen(app: App, space: Workspace, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val totals by remember { space.dao.totals() }.collectAsStateWithLifecycle(emptyList())
    val run by CompressionService.state.collectAsStateWithLifecycle()
    val scan by space.scanner.state.collectAsStateWithLifecycle()
    val imageSettings by app.settings.settings.collectAsStateWithLifecycle()
    val videoSettings by app.videoSettings.settings.collectAsStateWithLifecycle()
    val video by app.videoProcessor.progress.collectAsStateWithLifecycle()
    val test by app.videoTest.state.collectAsStateWithLifecycle()
    val isVideo = space.mode == Mode.VIDEOS
    val replace = if (isVideo) videoSettings.replaceOriginal else imageSettings.replaceOriginal
    val minSaving = if (isVideo) videoSettings.minSavingPercent else imageSettings.minSavingPercent
    val runningHere = run.running && run.mode == space.mode
    var filter by rememberSaveable { mutableStateOf<Int?>(null) }
    var menu by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }

    fun count(status: Int) = totals.find { it.status == status }?.count ?: 0
    val total = totals.sumOf { it.count }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (isVideo) "Videos" else "Images", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            FilledTonalButton(onAdd) { Icon(Icons.Default.Add, null); Text("Add") }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    fun action(block: suspend () -> Unit): () -> Unit = { menu = false; scope.launch { block() } }
                    DropdownMenuItem({ Text("Remove matching…") }, { menu = false; removing = true })
                    DropdownMenuItem({ Text("Retry failed") }, action { space.dao.requeue(Status.FAILED) })
                    DropdownMenuItem({ Text("Retry skipped") }, action { space.dao.requeue(Status.SKIPPED) })
                    DropdownMenuItem({ Text("Clear finished") }, action {
                        space.dao.removeByStatus(listOf(Status.DONE, Status.SKIPPED, Status.FAILED))
                    })
                    DropdownMenuItem({ Text("Clear list") }, action {
                        space.dao.removeByStatus(listOf(Status.PENDING, Status.DONE, Status.SKIPPED, Status.FAILED))
                    })
                }
            }
        }

        scan?.let { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (s.active) "Scanning: ${s.added} added, ${s.seen} files seen" else "Added ${s.added} of ${s.seen} files",
                    Modifier.weight(1f),
                )
                TextButton({ if (s.active) space.scanner.cancel() else space.scanner.dismiss() }) { Text(if (s.active) "Cancel" else "OK") }
            }
        }
        run.message?.takeIf { run.mode == space.mode }?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(CompressionService::dismissMessage) { Text("OK") }
            }
        }

        if (total > 0) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                val finished = total - count(Status.PENDING) - count(Status.RUNNING)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("$finished of $total finished", style = MaterialTheme.typography.titleMedium)
                        Text(savedText(totals), style = MaterialTheme.typography.bodyMedium)
                    }
                    when {
                        runningHere && run.stopping -> Button({}, enabled = false) { Text("Stopping…") }
                        runningHere -> Button({ CompressionService.stop(context) }) { Text("Stop") }
                        else -> Button(
                            { if (replace) confirming = true else CompressionService.start(context, space.mode) },
                            enabled = count(Status.PENDING) > 0 && !run.running && !(isVideo && (test?.busy == true || !Native.available)),
                        ) { Text("Start") }
                    }
                }
                LinearProgressIndicator({ finished.toFloat() / total }, Modifier.fillMaxWidth())
                if (run.running && !runningHere) {
                    Text("Wait for the ${if (isVideo) "image" else "video"} job to finish.", style = MaterialTheme.typography.bodySmall)
                }
                if (isVideo && !Native.available) Text("Video compression needs a 64-bit phone.", color = MaterialTheme.colorScheme.error)
                video?.takeIf { runningHere }?.let { v ->
                    Text(v.fraction?.let { "${v.text}, ${(it * 100).toInt()}%" } ?: v.text, style = MaterialTheme.typography.bodySmall)
                    v.fraction?.let { f -> LinearProgressIndicator({ f }, Modifier.fillMaxWidth()) }
                }
            }
        }

        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            FilterChip(filter == null, { filter = null }, { Text("All $total") })
            STATUS_NAMES.forEachIndexed { status, name ->
                FilterChip(filter == status, { filter = status }, { Text("$name ${count(status)}") })
            }
        }

        val items = remember(filter) {
            Pager(PagingConfig(pageSize = 60, maxSize = 600)) { space.dao.page(filter) }.flow
        }.collectAsLazyPagingItems()
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items.itemCount, key = items.itemKey { it.id }) { i ->
                val item = items[i]
                if (item == null) Spacer(Modifier.height(56.dp))
                else ItemRow(item) { scope.launch { space.dao.remove(item.id) } }
            }
        }
        if (total == 0) Text(
            "Tap Add to pick folders or files.",
            Modifier.weight(1f).align(Alignment.CenterHorizontally),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (removing) RemoveDialog(space, filter) { removing = false }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Replace originals?") },
        text = {
            Text(
                "Each original is permanently deleted once its compressed version is checked and at least " +
                    "$minSaving% smaller. This cannot be undone. " +
                    "Use the ${if (isVideo) "Test" else "Samples"} tab first to judge the quality."
            )
        },
        confirmButton = { TextButton({ confirming = false; CompressionService.start(context, space.mode) }) { Text("Replace originals") } },
        dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } },
    )
}

private fun savedText(totals: List<StatusTotal>): String {
    val done = totals.find { it.status == Status.DONE } ?: return "${formatSize(totals.sumOf { it.size })} in total"
    return "Saved ${formatSize(done.size - done.outSize)} (${percentSaved(done.size, done.outSize)}%) on ${done.count} files"
}

@Composable
private fun ItemRow(item: Item, onRemove: () -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Thumbnail(if (item.status == Status.DONE) item.outPath ?: item.path else item.path)
        Column(Modifier.weight(1f)) {
            Text(item.path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                when (item.status) {
                    Status.DONE -> "${formatSize(item.size)} to ${formatSize(item.outSize)}, saved ${percentSaved(item.size, item.outSize)}%${item.message?.let { ". $it" } ?: ""}"
                    Status.PENDING -> formatSize(item.size)
                    else -> "${STATUS_NAMES[item.status]}${item.message?.let { ": $it" } ?: ""}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == Status.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
        if (item.status != Status.RUNNING) IconButton(onRemove) { Icon(Icons.Default.Close, "Remove from list") }
    }
}

@Composable
private fun RemoveDialog(space: Workspace, status: Int?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var f by remember { mutableStateOf(FileFilter(space.extensions.toSet())) }
    val text = f.pathContains.trim()
    val count by remember(f) { space.dao.countMatching(status, f.extensions, f.minBytes, f.maxBytes, text) }
        .collectAsStateWithLifecycle(0)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (status == null) "Remove from list" else "Remove from ${STATUS_NAMES[status]}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Removes entries that match every condition. Files stay on the device.")
                FilterEditor(f, space.extensions, sizeUnit(space.mode)) { f = it }
            }
        },
        confirmButton = {
            TextButton(
                { scope.launch { space.dao.removeMatching(status, f.extensions, f.minBytes, f.maxBytes, text); onClose() } },
                enabled = count > 0,
            ) { Text("Remove $count") }
        },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
