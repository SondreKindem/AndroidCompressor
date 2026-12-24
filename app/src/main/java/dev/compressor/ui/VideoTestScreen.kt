package dev.compressor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.CompressionService
import dev.compressor.Status
import dev.compressor.video.Native
import dev.compressor.video.VideoEncoder
import dev.compressor.video.VideoSettings
import kotlin.math.roundToInt

@Composable
fun VideoTestScreen(app: App, onCompare: (Comparison) -> Unit, modifier: Modifier = Modifier) {
    val state by app.videoTest.state.collectAsStateWithLifecycle()
    val settings by app.videoSettings.settings.collectAsStateWithLifecycle()
    val run by CompressionService.state.collectAsStateWithLifecycle()
    val totals by remember { app.videos.dao.totals() }.collectAsStateWithLifecycle(emptyList())
    val hasPending = totals.any { it.status == Status.PENDING }
    val ready = !run.running && Native.available
    val t = state

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Text("Test", style = MaterialTheme.typography.headlineSmall)
        Text("Finds the best quality for one waiting video with your settings: ${describe(settings)}. Your files are not changed.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (t?.busy == true) OutlinedButton(app.videoTest::cancel) { Text("Cancel") }
            else {
                Button({ app.videoTest.run(reuse = false) }, enabled = ready && hasPending) { Text(if (t == null) "Test a video" else "Other video") }
                if (t != null) OutlinedButton({ app.videoTest.run(reuse = true) }, enabled = ready) { Text("Same video again") }
            }
        }
        when {
            !Native.available -> Text("Video compression needs a 64-bit phone.", color = MaterialTheme.colorScheme.error)
            run.running -> Text("Wait for the running job to finish.")
            t?.noOthers == true -> Text("No other videos are waiting in the queue.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            !hasPending && t == null -> Text("Add videos to the queue first.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (t != null) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                Text(t.source.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                if (t.settings != settings) Text("Used other settings: ${describe(t.settings)}.", color = MaterialTheme.colorScheme.error)
                t.probes.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                t.progress?.let {
                    Text(it.text, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                t.outcome?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                t.percent?.let {
                    val size = t.source.length()
                    Text("${formatSize(size)} to about ${formatSize((size * it / 100).toLong())} (${(100 - it).roundToInt()}% saved)")
                }
            }
        }
        if (t != null && t.frames.isNotEmpty()) {
            Text("Tap a frame to compare it with the original.")
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                t.frames.forEachIndexed { i, f ->
                    Box(Modifier.clickable(onClickLabel = "Compare frame ${i + 1}") {
                        onCompare(Comparison(t.source.name, "Frame from sample ${i + 1}. ${t.outcome.orEmpty()}", f.before, f.after))
                    }) { Thumbnail(f.after.path, 96.dp) }
                }
            }
        }
    }
}

private fun describe(s: VideoSettings) = buildList {
    add(s.encoder.label)
    if (s.encoder == VideoEncoder.AV1) add("preset ${s.preset}")
    add("VMAF ${s.targetVmaf}")
    add("at least ${s.minSavingPercent}% smaller")
}.joinToString(", ")
