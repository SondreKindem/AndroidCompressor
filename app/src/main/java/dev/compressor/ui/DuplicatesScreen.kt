package dev.compressor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.DuplicateFile
import dev.compressor.Mode
import dev.compressor.Pick
import dev.compressor.VideoMatch
import dev.compressor.Workspace
import java.io.File
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DuplicatesScreen(
    app: App, space: Workspace, match: VideoMatch, onMatch: (VideoMatch) -> Unit, onChoose: () -> Unit, modifier: Modifier = Modifier,
) {
    val finder = space.duplicates
    val state by finder.state.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    /** Path of the image to compare with the rest of its group. */
    var comparing by rememberSaveable { mutableStateOf<String?>(null) }
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val progress = state.progress
    val groups = state.groups.orEmpty()

    // Android may freeze the app in the background, which would pause a long search.
    val view = LocalView.current
    val working = progress != null
    DisposableEffect(working) {
        view.keepScreenOn = working
        onDispose { view.keepScreenOn = false }
    }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        if (progress != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    progress.label + if (progress.total > 0) " ${progress.done} / ${progress.total}" else "",
                    Modifier.weight(1f),
                )
                if (progress.canStop) TextButton(finder::stop) { Text("Stop") }
            }
            if (progress.total > 0) LinearProgressIndicator({ progress.done.toFloat() / progress.total }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            if (space.mode == Mode.VIDEOS) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(match == VideoMatch.CONTENT, { onMatch(VideoMatch.CONTENT) }, { Text("Same content") })
                FilterChip(match == VideoMatch.NAME, { onMatch(VideoMatch.NAME) }, { Text("Same name") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onChoose, Modifier.weight(1f)) { Text("Choose folders") }
                if (state.groups != null) OutlinedButton(finder::clear) { Text("Clear list") }
            }
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        when {
            groups.isNotEmpty() -> {
                Text("${groups.size} groups. Ticked files get deleted. Tick one per set of copies:")
                val unsure = remember(groups) { groups.count { it.versions.size > 1 } }
                if (unsure > 0) Text(
                    "$unsure groups contain images that differ in small details. The buttons skip images without a true copy.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
            state.groups != null -> Text("No duplicates found.")
            progress == null -> Text(
                if (space.mode == Mode.IMAGES) "Finds images that look the same, even after compression, resizing or renaming."
                else "Finds identical videos, or videos with the same file name.",
            )
        }
        if (groups.isNotEmpty()) {
            val idle = progress == null
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ finder.select(Pick.LARGEST) }, enabled = idle) { Text("Largest") }
                OutlinedButton({ finder.select(Pick.OLDEST) }, enabled = idle) { Text("Oldest") }
                OutlinedButton({ finder.select(Pick.NEWEST) }, enabled = idle) { Text("Newest") }
                TextButton(finder::selectNone, enabled = idle && state.selected.isNotEmpty()) { Text("None") }
            }
            LazyColumn(Modifier.weight(1f)) {
                groups.forEachIndexed { i, group ->
                    item(key = group.id, contentType = "group") {
                        Column(Modifier.padding(top = 8.dp)) {
                            HorizontalDivider()
                            val all = group.versions.any { v -> v.all { it.path in state.selected } }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Group ${i + 1}: ${group.files.size} files" + if (all) ", every copy of an image ticked" else "",
                                    Modifier.weight(1f).padding(vertical = 8.dp),
                                    color = if (all) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                // Starts with two versions when there are any, because those need the look.
                                if (space.mode == Mode.IMAGES) TextButton(
                                    { comparing = (group.versions.getOrNull(1)?.get(0) ?: group.files[1]).path }, enabled = idle,
                                ) { Text("Compare") }
                            }
                            if (group.versions.size > 1) Text(
                                "Details differ: ${group.versions.size} versions. Check before deleting.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    items(group.files.size, key = { group.files[it].path }, contentType = { "file" }) {
                        val f = group.files[it]
                        val version = if (group.versions.size > 1) group.versions.indexOfFirst { v -> v[0].version == f.version } + 1 else null
                        FileRow(f, version, dates.format(Date(f.modified)), f.path in state.selected, idle,
                            onCompare = if (space.mode == Mode.IMAGES) ({ comparing = f.path }) else null) { finder.toggle(f.path) }
                    }
                }
            }
            val size = remember(groups, state.selected) {
                groups.sumOf { g -> g.files.sumOf { if (it.path in state.selected) it.size else 0L } }
            }
            Button(
                { confirming = true }, Modifier.fillMaxWidth(), enabled = idle && state.selected.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError),
            ) { Text("Delete ${state.selected.size} selected (${formatSize(size)})") }
        }
    }

    val group = comparing?.let { path -> groups.find { g -> g.files.any { it.path == path } } }
    if (group != null) CompareGroupDialog(
        app, "Group ${groups.indexOf(group) + 1}", group, comparing!!, state.selected, finder::toggle, onClose = { comparing = null },
    )

    if (confirming) {
        val lost = groups.sumOf { g -> g.versions.count { v -> v.all { it.path in state.selected } } }
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Delete ${state.selected.size} files?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("They are deleted permanently, not moved to the trash.")
                    if (state.byName) Text("These videos were matched by name only. Their content may differ.")
                    if (lost > 0) Text("For $lost images every copy is ticked, so nothing of them will be left. Images that differ in details count separately.", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton({ confirming = false; finder.deleteSelected() }) { Text("Delete") } },
            dismissButton = { TextButton({ confirming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun FileRow(
    f: DuplicateFile, version: Int?, date: String, selected: Boolean, enabled: Boolean, onCompare: (() -> Unit)?, onToggle: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(selected, enabled = enabled, role = Role.Checkbox) { onToggle() }.padding(vertical = 4.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
    ) {
        Box(if (onCompare == null) Modifier else Modifier.clickable(enabled, "Compare", Role.Button, onClick = onCompare)) {
            Thumbnail(f.path, 80.dp)
        }
        Column(Modifier.weight(1f)) {
            val file = File(f.path)
            val small = MaterialTheme.typography.bodySmall
            val faint = MaterialTheme.colorScheme.onSurfaceVariant
            Text(file.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(formatSize(f.size) + if (f.width > 0) ", ${f.width} x ${f.height}" else "", style = small)
            if (version != null) Text("Version $version", style = small, color = MaterialTheme.colorScheme.error)
            Text(date, style = small, color = faint)
            Text(file.parent.orEmpty(), maxLines = 1, overflow = TextOverflow.StartEllipsis, style = small, color = faint)
        }
        Checkbox(selected, null, enabled = enabled)
    }
}
