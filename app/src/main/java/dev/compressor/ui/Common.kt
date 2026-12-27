package dev.compressor.ui

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.compressor.FileFilter
import dev.compressor.Mode
import dev.compressor.SignatureReader
import dev.compressor.extensionOf
import dev.compressor.video.VIDEO_EXTENSIONS
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

fun formatSize(bytes: Long): String {
    val b = bytes.toDouble()
    return when {
        bytes < 1 shl 10 -> "$bytes B"
        bytes < 1 shl 20 -> "%.0f KB".format(Locale.US, b / (1 shl 10))
        bytes < 1 shl 30 -> "%.1f MB".format(Locale.US, b / (1 shl 20))
        else -> "%.2f GB".format(Locale.US, b / (1 shl 30))
    }
}

fun percentSaved(before: Long, after: Long) = if (before <= 0) 0 else ((before - after) * 100 / before).toInt()

private val thumbnails = object : LruCache<String, Bitmap>(24 shl 20) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}
private val thumbnailSlots = Semaphore(3)
/** The platform cannot read JPEG XL, and the library decodes at full size. */
private val jxlThumbnails = Mutex()

@Composable
fun Thumbnail(path: String, size: Dp = 48.dp) {
    val bitmap by produceState(thumbnails.get(path), path) {
        // The state outlives a change of path, so the previous file's picture has to be replaced explicitly.
        value = thumbnails.get(path) ?: withContext(Dispatchers.IO) {
            thumbnailSlots.withPermit {
                // The placeholder stays for missing and unreadable files.
                runCatching {
                    val file = File(path)
                    when (extensionOf(path)) {
                        in VIDEO_EXTENSIONS -> ThumbnailUtils.createVideoThumbnail(file, Size(160, 160), null)
                        "jxl" -> jxlThumbnails.withLock { SignatureReader.decodeJxl(file, 160) }
                        else -> ThumbnailUtils.createImageThumbnail(file, Size(160, 160), null)
                    }
                }.getOrNull()
            }
        }?.also { thumbnails.put(path, it) }
    }
    Box(Modifier.size(size).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun SwitchRow(title: String, detail: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

enum class SizeUnit(val bytes: Long) { KB(1L shl 10), MB(1L shl 20) }

fun sizeUnit(mode: Mode) = if (mode == Mode.IMAGES) SizeUnit.KB else SizeUnit.MB

/** Editor for the conditions shared by "add folder" and "remove matching". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FilterEditor(filter: FileFilter, extensions: List<String>, unit: SizeUnit, onChange: (FileFilter) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            extensions.forEach { ext ->
                val on = ext in filter.extensions
                FilterChip(on, { onChange(filter.copy(extensions = if (on) filter.extensions - ext else filter.extensions + ext)) }, { Text(ext) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SizeField("Min", unit, filter.minBytes.takeIf { it > 0 }, Modifier.weight(1f)) { onChange(filter.copy(minBytes = it ?: 0)) }
            SizeField("Max", unit, filter.maxBytes.takeIf { it != Long.MAX_VALUE }, Modifier.weight(1f)) {
                onChange(filter.copy(maxBytes = it ?: Long.MAX_VALUE))
            }
        }
        OutlinedTextField(
            filter.pathContains, { onChange(filter.copy(pathContains = it)) },
            Modifier.fillMaxWidth(), label = { Text("Path or name contains") }, singleLine = true,
        )
    }
}

@Composable
private fun SizeField(label: String, unit: SizeUnit, bytes: Long?, modifier: Modifier, onChange: (Long?) -> Unit) {
    var text by remember { mutableStateOf(bytes?.let { (it / unit.bytes).toString() } ?: "") }
    OutlinedTextField(
        text,
        { new -> text = new.filter(Char::isDigit).take(9); onChange(text.toLongOrNull()?.times(unit.bytes)) },
        modifier, label = { Text("$label ${unit.name}") }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
