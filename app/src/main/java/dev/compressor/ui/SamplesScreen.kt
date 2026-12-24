package dev.compressor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.Format
import dev.compressor.Settings
import dev.compressor.Status
import dev.compressor.savingText

@Composable
fun SamplesScreen(app: App, onCompare: (Comparison) -> Unit, modifier: Modifier = Modifier) {
    val set by app.samples.state.collectAsStateWithLifecycle()
    val settings by app.settings.settings.collectAsStateWithLifecycle()
    val totals by remember { app.images.dao.totals() }.collectAsStateWithLifecycle(emptyList())
    val hasPending = totals.any { it.status == Status.PENDING }
    val samples = set?.samples.orEmpty()

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Text("Samples", style = MaterialTheme.typography.headlineSmall)
        Text("Runs a few waiting images through your current settings: ${describe(settings)}. Your files are not changed.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ app.samples.generate(reuse = false) }, enabled = hasPending && set?.busy != true) {
                Text(if (samples.isEmpty()) "Create samples" else "Other images")
            }
            if (samples.isNotEmpty()) OutlinedButton({ app.samples.generate(reuse = true) }) { Text("Same images again") }
        }
        if (set?.noOthers == true) Text("No other images are waiting in the queue.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!hasPending && samples.isEmpty()) Text("Add images to the queue first.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        set?.takeIf { it.settings != settings && samples.isNotEmpty() }?.let {
            Text("These used other settings: ${describe(it.settings)}.", color = MaterialTheme.colorScheme.error)
        }

        samples.forEach { sample ->
            Card({
                sample.output?.let { out ->
                    onCompare(
                        Comparison(
                            sample.source.name,
                            "${formatSize(sample.sourceSize)} to ${formatSize(sample.outputSize)} (${percentSaved(sample.sourceSize, sample.outputSize)}% saved)",
                            sample.source, out,
                        )
                    )
                }
            }, Modifier.fillMaxWidth(), enabled = sample.output != null) {
                Row(Modifier.padding(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Thumbnail(sample.source.path, 72.dp)
                    Column(Modifier.weight(1f)) {
                        Text(sample.source.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        when {
                            sample.output != null -> {
                                Text("${formatSize(sample.sourceSize)} to ${formatSize(sample.outputSize)}")
                                val ok = set!!.settings.isSmallEnough(sample.sourceSize, sample.outputSize)
                                Text(
                                    if (ok) "Saves ${percentSaved(sample.sourceSize, sample.outputSize)}%. Tap to compare."
                                    else "${savingText(sample.sourceSize, sample.outputSize)}, so it would be skipped. Tap to compare.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            sample.problem != null -> Text("Would be left alone: ${sample.problem}", style = MaterialTheme.typography.bodySmall)
                            else -> Text("Compressing…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (sample.output == null && sample.problem == null && set?.busy == true) CircularProgressIndicator()
                }
            }
        }
    }
}

fun describe(s: Settings) = buildList {
    add(s.format.label)
    add(if (s.lossless) "lossless" else "quality ${s.quality}")
    if (s.format == Format.JXL) add("effort ${s.effort}")
    if (s.repackJpeg) add("JPEGs repacked")
}.joinToString(", ")
