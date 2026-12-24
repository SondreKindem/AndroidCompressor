package dev.compressor.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.compressor.App
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class Mode(val label: String) { SLIDER("Slider"), TOGGLE("Toggle"), SIDE("Side by side") }

/** Canvas refuses bitmaps over 100 MB. Bigger photos are cropped, not scaled, so artifacts stay visible. */
private const val MAX_PIXELS = 24_000_000L

private class Pair(val before: ImageBitmap, val after: ImageBitmap, val cropped: Boolean)

/** One view position shared by both images, so they always show the same spot. */
private class ViewState {
    /** 1 fits the image to the viewport. */
    var zoom by mutableFloatStateOf(1f)
    /** Image point at the viewport centre, in image pixels. Unspecified means the middle. */
    var center by mutableStateOf(Offset.Unspecified)

    fun fitScale(view: Size, image: ImageBitmap) = minOf(view.width / image.width, view.height / image.height)

    fun transform(view: Size, image: ImageBitmap, centroid: Offset, pan: Offset, factor: Float) {
        val fit = fitScale(view, image)
        val old = fit * zoom
        zoom = (zoom * factor).coerceIn(1f, maxOf(1f, 8f / fit))
        val new = fit * zoom
        val from = centerOf(image)
        // The gesture reports where the fingers were before this pan step.
        val fingers = centroid - Offset(view.width / 2, view.height / 2)
        center = clamp(from + fingers / old - (fingers + pan) / new, view, image, new)
    }

    fun centerOf(image: ImageBitmap) =
        if (center == Offset.Unspecified) Offset(image.width / 2f, image.height / 2f) else center

    private fun clamp(c: Offset, view: Size, image: ImageBitmap, scale: Float): Offset {
        fun axis(v: Float, viewLen: Float, len: Int): Float {
            val half = viewLen / 2 / scale
            return if (half * 2 >= len) len / 2f else v.coerceIn(half, len - half)
        }
        return Offset(axis(c.x, view.width, image.width), axis(c.y, view.height, image.height))
    }
}

class Comparison(val title: String, val detail: String, val before: File, val after: File)

@Composable
fun CompareScreen(app: App, c: Comparison, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val loaded by produceState<Result<Pair>?>(null, c) {
        value = withContext(Dispatchers.IO) {
            try {
                Result.success(load(app, c))
            } catch (e: Throwable) { // includes OutOfMemoryError
                Result.failure(e)
            }
        }
    }
    var mode by rememberSaveable { mutableStateOf(Mode.SLIDER) }
    val view = remember(c) { ViewState() }

    Column(Modifier.fillMaxSize().safeDrawingPadding(), Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(c.title, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                Text(c.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Mode.entries.forEachIndexed { i, m ->
                SegmentedButton(mode == m, { mode = m }, SegmentedButtonDefaults.itemShape(i, Mode.entries.size)) { Text(m.label) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), Alignment.Center) {
            val pair = loaded?.getOrNull()
            when {
                pair != null -> when (mode) {
                    Mode.SLIDER -> SliderView(pair, view)
                    Mode.TOGGLE -> ToggleView(pair, view)
                    Mode.SIDE -> SideView(pair, view)
                }
                loaded != null -> Text("Could not open: ${loaded?.exceptionOrNull()?.message}", color = Color.White)
                else -> CircularProgressIndicator()
            }
        }
        Text(
            (if (loaded?.getOrNull()?.cropped == true) "Large image: showing the centre at full resolution. " else "") +
                "Pinch to zoom. Double tap for actual pixels.",
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun load(app: App, c: Comparison): Pair {
    fun crop(b: Bitmap): Bitmap {
        val pixels = b.width.toLong() * b.height
        if (pixels <= MAX_PIXELS) return b
        val f = sqrt(MAX_PIXELS.toDouble() / pixels)
        val w = (b.width * f).toInt()
        val h = (b.height * f).toInt()
        return Bitmap.createBitmap(b, (b.width - w) / 2, (b.height - h) / 2, w, h).also { b.recycle() }
    }
    val before = app.codec.decodeFile(c.before)
    val cropped = before.width.toLong() * before.height > MAX_PIXELS
    val first = crop(before).asImageBitmap()
    return Pair(first, crop(app.codec.decodeFile(c.after)).asImageBitmap(), cropped)
}

private fun DrawScope.drawAt(image: ImageBitmap, view: ViewState) {
    val scale = view.fitScale(size, image) * view.zoom
    val c = view.centerOf(image)
    withTransform({
        translate(size.width / 2 - c.x * scale, size.height / 2 - c.y * scale)
        scale(scale, scale, Offset.Zero)
    }) {
        // Above 2x show real pixels instead of smoothing the artifacts away.
        drawImage(image, filterQuality = if (scale > 2f) FilterQuality.None else FilterQuality.Medium)
    }
}

private fun Modifier.zoomable(image: ImageBitmap, view: ViewState) = this
    .clipToBounds()
    .pointerInput(image) {
        detectTransformGestures { centroid, pan, zoom, _ ->
            view.transform(Size(size.width.toFloat(), size.height.toFloat()), image, centroid, pan, zoom)
        }
    }
    .pointerInput(image) {
        detectTapGestures(onDoubleTap = { at ->
            val s = Size(size.width.toFloat(), size.height.toFloat())
            val actual = 1f / view.fitScale(s, image)
            val target = if (view.zoom > 1.01f) 1f else maxOf(actual, 2f)
            view.transform(s, image, at, Offset.Zero, target / view.zoom)
        })
    }

@Composable
private fun SliderView(pair: Pair, view: ViewState) {
    var split by rememberSaveable { mutableFloatStateOf(0.5f) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat()
        Canvas(Modifier.fillMaxSize().zoomable(pair.before, view).semantics { contentDescription = "Original left, compressed right" }) {
            val x = size.width * split
            clipRect(right = x) { drawAt(pair.before, view) }
            clipRect(left = x) { drawAt(pair.after, view) }
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
        }
        val handle = 48.dp
        val half = with(LocalDensity.current) { handle.toPx() / 2 }
        Box(
            Modifier
                .offset { IntOffset((width * split - half).roundToInt(), 0) }
                .width(handle).fillMaxHeight()
                .pointerInput(width) {
                    detectHorizontalDragGestures { change, drag ->
                        change.consume()
                        split = (split + drag / width).coerceIn(0f, 1f)
                    }
                },
            Alignment.Center,
        ) {
            Box(Modifier.size(36.dp).background(Color.White, CircleShape), Alignment.Center) { Text("⇔", color = Color.Black) }
        }
        Tag("Original", Modifier.align(Alignment.TopStart))
        Tag("Compressed", Modifier.align(Alignment.TopEnd))
    }
}

@Composable
private fun ToggleView(pair: Pair, view: ViewState) {
    var after by rememberSaveable { mutableStateOf(true) }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().zoomable(pair.before, view)) { drawAt(if (after) pair.after else pair.before, view) }
        Tag(if (after) "Compressed" else "Original", Modifier.align(Alignment.TopStart))
        TextButton(
            { after = !after },
            Modifier.align(Alignment.BottomCenter).padding(16.dp).background(MaterialTheme.colorScheme.surface, CircleShape),
        ) { Text(if (after) "Show original" else "Show compressed") }
    }
}

@Composable
private fun SideView(pair: Pair, view: ViewState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val panes = listOf(pair.before to "Original", pair.after to "Compressed")
        val gap = Arrangement.spacedBy(2.dp)
        @Composable
        fun Pane(image: ImageBitmap, label: String, modifier: Modifier) = Box(modifier) {
            Canvas(Modifier.fillMaxSize().zoomable(pair.before, view)) { drawAt(image, view) }
            Tag(label, Modifier.align(Alignment.TopStart))
        }
        // Split along the longer edge so both panes stay usable.
        if (maxWidth > maxHeight) Row(Modifier.fillMaxSize(), gap) {
            panes.forEach { (image, label) -> Pane(image, label, Modifier.weight(1f).fillMaxHeight()) }
        } else Column(Modifier.fillMaxSize(), gap) {
            panes.forEach { (image, label) -> Pane(image, label, Modifier.weight(1f).fillMaxWidth()) }
        }
    }
}

@Composable
private fun Tag(text: String, modifier: Modifier) = Text(
    text,
    modifier.padding(8.dp).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
    color = Color.White, style = MaterialTheme.typography.labelMedium,
)
