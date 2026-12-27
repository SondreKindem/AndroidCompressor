package dev.compressor.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import dev.compressor.App
import dev.compressor.DetailArea
import dev.compressor.DuplicateFile
import dev.compressor.DuplicateGroup
import dev.compressor.ImageDetail
import dev.compressor.SignatureReader
import dev.compressor.extensionOf
import java.io.File
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The result of some work on [key]. Work on a new key takes a while, during which the old result is still around. */
private class Loaded<K, T>(val key: K, val result: Result<T>)

@Composable
private fun <K, T> load(key: K, work: (K) -> T): Result<T>? {
    val loaded by produceState<Loaded<K, T>?>(null, key) {
        value = withContext(Dispatchers.IO) {
            // Throwable includes OutOfMemoryError.
            Loaded(key, try { Result.success(work(key)) } catch (e: Throwable) { Result.failure(e) })
        }
    }
    return loaded?.takeIf { it.key == key }?.result
}

/**
 * Compares any two images of a group, starting with [start] on the right. A dialog, so that the list underneath keeps
 * its position.
 */
@Composable
fun CompareGroupDialog(
    app: App, title: String, group: DuplicateGroup, start: String, selected: Set<String>, onToggle: (String) -> Unit, onClose: () -> Unit,
) = Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val files = group.files
    var right by rememberSaveable(start) { mutableStateOf(start) }
    var left by rememberSaveable(start) { mutableStateOf(files.first { it.path != start }.path) }
    var changingRight by rememberSaveable { mutableStateOf(true) }
    var marking by rememberSaveable { mutableStateOf(true) }
    var mode by rememberSaveable { mutableStateOf(CompareMode.SLIDER) }
    val view = remember { ViewState() }

    fun name(path: String): String {
        val i = files.indexOfFirst { it.path == path }
        val version = group.versions.indexOfFirst { v -> v[0].version == files[i].version } + 1
        return "Image ${i + 1}" + if (group.versions.size > 1) ", version $version" else ""
    }
    fun show(path: String) {
        // Choosing the image of the other side swaps the two.
        if (changingRight) { if (path == left) left = right; right = path }
        else { if (path == right) right = left; left = path }
    }

    val before = load(left) { decodeWhole(app, File(it)) }
    val after = load(right) { decodeWhole(app, File(it)) }
    val areas = load(left to right) { (a, b) ->
        ImageDetail.differences(SignatureReader.readDetail(File(a)), SignatureReader.readDetail(File(b)))
    }

    @Composable
    fun Picture(modifier: Modifier) = Box(modifier.background(Color.Black), Alignment.Center) {
        val a = before?.getOrNull()
        val b = after?.getOrNull()
        val failed = before?.exceptionOrNull() ?: after?.exceptionOrNull()
        when {
            a != null && b != null -> {
                val marks = if (marking) areas?.getOrNull().orEmpty() else emptyList()
                CompareView(remember(a, b, marks) { Pair(a, b, false, name(left), name(right), marks) }, mode, view)
            }
            failed != null -> Text("Could not open: ${failed.message}", color = Color.White)
            else -> CircularProgressIndicator()
        }
    }

    @Composable
    fun Controls(modifier: Modifier) = Column(modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
        CompareModeRow(mode, { mode = it })
        DifferenceRow(areas, marking) { marking = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (isRight in listOf(false, true)) {
                val f = files.first { it.path == if (isRight) right else left }
                SideCard(
                    f, name(f.path), active = files.size > 2 && changingRight == isRight, onActivate = { changingRight = isRight },
                    f.path in selected, { onToggle(f.path) }, Modifier.weight(1f),
                )
            }
        }
        if (files.size > 2) {
            Text("Tap a side above, then the image to show there.", style = MaterialTheme.typography.bodySmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(files.size, key = { files[it].path }) {
                    val path = files[it].path
                    val shown = path == left || path == right
                    Column(
                        Modifier.selectable(shown, role = Role.Button) { show(path) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val edge = if (shown) MaterialTheme.colorScheme.primary else Color.Transparent
                        Box(Modifier.border(3.dp, edge, RoundedCornerShape(8.dp))) { Thumbnail(path, 56.dp) }
                        Text("${it + 1}", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }

    // A dialog has a window of its own, which does not take over the bar icon colours of the activity.
    val content = LocalView.current
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    SideEffect {
        val window = (content.parent as DialogWindowProvider).window
        WindowCompat.getInsetsController(window, content).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.safeDrawingPadding()) {
            val wide = maxWidth > maxHeight
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Column {
                        Text(title)
                        Text("Pinch to zoom. Double tap for actual pixels.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (wide) Row {
                    Picture(Modifier.weight(1f).fillMaxHeight())
                    Controls(Modifier.width(360.dp).verticalScroll(rememberScrollState()))
                } else {
                    Picture(Modifier.weight(1f).fillMaxWidth())
                    Controls(Modifier.padding(vertical = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun DifferenceRow(areas: Result<List<DetailArea>>?, marking: Boolean, onMarking: (Boolean) -> Unit) {
    val found = areas?.getOrNull()
    when {
        areas == null -> Text("Looking for differences")
        found == null -> Text("Could not look for differences")
        found.isEmpty() -> Text("No details differ between these two.")
        else -> SwitchRow(if (found.size == 1) "Mark the area that differs" else "Mark the ${found.size} areas that differ", null, marking, onChange = onMarking)
    }
}

@Composable
private fun SideCard(
    f: DuplicateFile, name: String, active: Boolean, onActivate: () -> Unit, ticked: Boolean, onTick: () -> Unit, modifier: Modifier,
) {
    val edge = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier.border(if (active) 2.dp else 1.dp, edge, RoundedCornerShape(8.dp))
            .selectable(active, role = Role.RadioButton, onClick = onActivate).padding(8.dp),
    ) {
        val small = MaterialTheme.typography.bodySmall
        Text(name, style = MaterialTheme.typography.titleSmall)
        Text(File(f.path).name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = small)
        Text("${formatSize(f.size)}, ${f.width} x ${f.height}", maxLines = 1, style = small)
        Row(
            Modifier.fillMaxWidth().toggleable(ticked, role = Role.Checkbox) { onTick() }.padding(vertical = 8.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            Checkbox(ticked, null)
            Text("Delete")
        }
    }
}

/** Shrinks images that are too large to draw. Cropping them could hide the very detail that differs. */
private fun decodeWhole(app: App, file: File): ImageBitmap {
    fun shrink(width: Int, height: Int) = sqrt(MAX_PIXELS.toDouble() / (width.toLong() * height)).coerceAtMost(1.0)
    val bitmap = if (extensionOf(file.path) == "jxl") {
        val full = app.codec.decodeFile(file)
        val f = shrink(full.width, full.height)
        if (f == 1.0) full
        else Bitmap.createScaledBitmap(full, (full.width * f).toInt(), (full.height * f).toInt(), true).also { full.recycle() }
    } else ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val f = shrink(info.size.width, info.size.height)
        if (f < 1.0) d.setTargetSize((info.size.width * f).toInt(), (info.size.height * f).toInt())
    }
    return bitmap.asImageBitmap()
}
