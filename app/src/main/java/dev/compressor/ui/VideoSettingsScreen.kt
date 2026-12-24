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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.compressor.App
import dev.compressor.CompressionService
import dev.compressor.Mode
import dev.compressor.video.Encoders
import dev.compressor.video.VideoEncoder
import dev.compressor.video.VideoSettings

@Composable
fun VideoSettingsScreen(app: App, modifier: Modifier = Modifier) {
    val s by app.videoSettings.settings.collectAsStateWithLifecycle()
    val run by CompressionService.state.collectAsStateWithLifecycle()
    val set: (VideoSettings) -> Unit = app.videoSettings::update

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        Text("Video settings", style = MaterialTheme.typography.headlineSmall)
        if (run.running && run.mode == Mode.VIDEOS) Text("Changes apply from the next start.", color = MaterialTheme.colorScheme.primary)

        val choices = VideoEncoder.entries.filter { it != VideoEncoder.AV1_HARDWARE || Encoders.hasAv1Hardware || s.encoder == it }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            choices.forEachIndexed { i, e ->
                SegmentedButton(s.encoder == e, { set(s.copy(encoder = e)) }, SegmentedButtonDefaults.itemShape(i, choices.size)) { Text(e.label) }
            }
        }
        Text(
            when (s.encoder) {
                VideoEncoder.HEVC ->
                    if (Encoders.hasHevcHardware) "Fast, uses this phone's encoder chip. Plays on almost every device."
                    else "This phone has no HEVC encoder chip, so this runs slowly in software."
                VideoEncoder.AV1 -> "Smallest files, encoded in software (SVT-AV1). Slow and warm: best left charging overnight."
                VideoEncoder.AV1_HARDWARE -> "Fast, uses this phone's AV1 encoder chip. Files are larger than with software AV1."
            },
            style = MaterialTheme.typography.bodySmall,
        )

        IntSlider("Lowest acceptable quality (VMAF)", s.targetVmaf, 70..99) { set(s.copy(targetVmaf = it)) }
        Text(
            "95 is hard to tell from the original, 90 is good, 80 is visibly softer. Each video gets the smallest encode that " +
                "still reaches this score, or is skipped.",
            style = MaterialTheme.typography.bodySmall,
        )
        IntSlider("Skip unless smaller by (%)", s.minSavingPercent, 5..90) { set(s.copy(minSavingPercent = it)) }
        if (s.encoder == VideoEncoder.AV1) IntSlider("Speed preset (higher is faster but bigger)", s.preset, 4..13) { set(s.copy(preset = it)) }

        HorizontalDivider()
        IntSlider("Samples per video", s.sampleCount, 1..8) { set(s.copy(sampleCount = it)) }
        IntSlider("Seconds per sample", s.sampleSeconds, 1..10) { set(s.copy(sampleSeconds = it)) }
        Text(
            "More and longer samples find the right quality more reliably but take longer. They are never written to storage.",
            style = MaterialTheme.typography.bodySmall,
        )

        HorizontalDivider()
        SwitchRow(
            "Skip videos already in ${if (s.encoder == VideoEncoder.HEVC) "HEVC" else "AV1"}",
            "Compressing twice costs quality. Turn off to shrink large phone recordings.", s.skipSameCodec,
        ) { set(s.copy(skipSameCodec = it)) }
        SwitchRow(
            "Replace originals",
            if (s.replaceOriginal) "Originals are deleted once the smaller file is verified, even if the extension changes to .mp4."
            else "Compressed copies go to Movies/Compressed. Originals stay.",
            s.replaceOriginal,
        ) { set(s.copy(replaceOriginal = it)) }
    }
}
