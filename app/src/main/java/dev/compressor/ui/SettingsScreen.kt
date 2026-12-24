package dev.compressor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.CompressionService
import dev.compressor.Format
import dev.compressor.Mode
import dev.compressor.Settings
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(app: App, modifier: Modifier = Modifier) {
    val s by app.settings.settings.collectAsStateWithLifecycle()
    val run by CompressionService.state.collectAsStateWithLifecycle()
    val set: (Settings) -> Unit = app.settings::update

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        Text("Image settings", style = MaterialTheme.typography.headlineSmall)
        if (run.running && run.mode == Mode.IMAGES) Text("Changes apply from the next start.", color = MaterialTheme.colorScheme.primary)

        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Format.entries.forEachIndexed { i, f ->
                SegmentedButton(s.format == f, { set(s.copy(format = f)) }, SegmentedButtonDefaults.itemShape(i, Format.entries.size)) {
                    Text(f.label)
                }
            }
        }
        Text(
            if (s.format == Format.WEBP) "Opens in practically every app and browser. Fast."
            else "Smallest files at the same quality. Slower, and many Android galleries cannot show it yet.",
            style = MaterialTheme.typography.bodySmall,
        )

        IntSlider("Quality", s.quality, 1..100, enabled = !s.lossless) { set(s.copy(quality = it)) }
        SwitchRow("Lossless", "Exact pixels. Suits screenshots, but photos often grow and get skipped.", s.lossless) {
            set(s.copy(lossless = it))
        }
        if (s.format == Format.JXL) {
            IntSlider("Effort (higher is smaller but slower)", s.effort, 1..9) { set(s.copy(effort = it)) }
            SwitchRow(
                "Repack JPEGs losslessly",
                if (s.keepMetadata) "Saves about 20%, and the exact original JPEG can be restored. Quality is ignored for JPEGs."
                else "Needs \"Keep metadata\".",
                s.jpegLossless, enabled = s.keepMetadata,
            ) { set(s.copy(jpegLossless = it)) }
        }

        HorizontalDivider()
        IntSlider("Skip unless smaller by (%)", s.minSavingPercent, 0..90) { set(s.copy(minSavingPercent = it)) }
        SwitchRow(
            "Replace originals",
            if (s.replaceOriginal) "Originals are deleted once the smaller file is verified, even if the extension changes."
            else "Compressed copies go to Pictures/Compressed. Originals stay.",
            s.replaceOriginal,
        ) { set(s.copy(replaceOriginal = it)) }

        HorizontalDivider()
        SwitchRow("Keep metadata", "Date taken, location and camera details.", s.keepMetadata) { set(s.copy(keepMetadata = it)) }
        SwitchRow(
            "Protect HDR and motion photos", "Skips them, because converting drops the HDR layer or the video.", s.protectSpecial,
        ) { set(s.copy(protectSpecial = it)) }
    }
}

@Composable
fun IntSlider(label: String, value: Int, range: IntRange, enabled: Boolean = true, onChange: (Int) -> Unit) {
    Column {
        Text("$label: $value", color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline)
        Slider(
            value.toFloat(), { onChange(it.roundToInt()) }, Modifier.semantics { contentDescription = label },
            enabled = enabled, valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}
