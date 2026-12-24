package dev.compressor.video

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VideoEncoder(val label: String, val mime: String) {
    HEVC("HEVC", "video/hevc"),
    AV1("AV1", "video/av01"),
    AV1_HARDWARE("AV1 (chip)", "video/av01"),
}

data class VideoSettings(
    val encoder: VideoEncoder = VideoEncoder.HEVC,
    val targetVmaf: Int = 95,
    val minSavingPercent: Int = 20,
    /** SVT-AV1 only: 4 (slow, small) to 13 (fast). */
    val preset: Int = 10,
    val sampleCount: Int = 3,
    val sampleSeconds: Int = 4,
    val skipSameCodec: Boolean = true,
    val replaceOriginal: Boolean = false,
)

val VIDEO_EXTENSIONS = listOf("mp4", "m4v", "mov", "mkv", "webm", "3gp", "ts", "mts", "avi", "mpg")

class VideoSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("video", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings = _settings.asStateFlow()

    private fun load(): VideoSettings {
        val d = VideoSettings()
        return VideoSettings(
            encoder = VideoEncoder.entries.find { it.name == prefs.getString("encoder", null) } ?: d.encoder,
            targetVmaf = prefs.getInt("vmaf", d.targetVmaf),
            minSavingPercent = prefs.getInt("minSaving", d.minSavingPercent),
            preset = prefs.getInt("preset", d.preset),
            sampleCount = prefs.getInt("samples", d.sampleCount),
            sampleSeconds = prefs.getInt("sampleSeconds", d.sampleSeconds),
            skipSameCodec = prefs.getBoolean("skipSame", d.skipSameCodec),
            replaceOriginal = prefs.getBoolean("replace", d.replaceOriginal),
        )
    }

    fun update(s: VideoSettings) {
        _settings.value = s
        prefs.edit {
            putString("encoder", s.encoder.name)
            putInt("vmaf", s.targetVmaf)
            putInt("minSaving", s.minSavingPercent)
            putInt("preset", s.preset)
            putInt("samples", s.sampleCount)
            putInt("sampleSeconds", s.sampleSeconds)
            putBoolean("skipSame", s.skipSameCodec)
            putBoolean("replace", s.replaceOriginal)
        }
    }
}
