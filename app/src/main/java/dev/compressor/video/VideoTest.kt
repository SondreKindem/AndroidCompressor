package dev.compressor.video

import android.graphics.Bitmap
import dev.compressor.App
import dev.compressor.PreviewPicker
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class FramePair(val before: File, val after: File)

data class VideoTestState(
    val source: File,
    val settings: VideoSettings,
    val busy: Boolean = true,
    val progress: VideoProgress? = null,
    val probes: List<String> = emptyList(),
    val outcome: String? = null,
    val percent: Double? = null,
    val frames: List<FramePair> = emptyList(),
    /** Another video was asked for, but the queue has none besides this one. */
    val noOthers: Boolean = false,
)

/** Runs the quality search on one queued video without writing a video, and keeps a few frames to compare. */
class VideoTest(private val app: App) {
    private val dir = File(app.previewRoot, "video-test")
    private val _state = MutableStateFlow<VideoTestState?>(null)
    val state = _state.asStateFlow()
    private val picker = PreviewPicker(app.videos.dao)
    private var job: Job? = null

    fun cancel() { job?.cancel() }

    fun run(reuse: Boolean) {
        val previous = job
        previous?.cancel()
        job = app.scope.launch(Dispatchers.IO) {
            previous?.join()
            app.recovery.join()
            val shown = _state.value?.source
            val source = shown?.takeIf { reuse && it.isFile } ?: picker.others(1, setOfNotNull(shown?.path)).firstOrNull()
            if (source == null) {
                _state.update { it?.copy(noOthers = true) }
                return@launch
            }
            dir.deleteRecursively()
            dir.mkdirs()
            val settings = app.videoSettings.settings.value
            _state.value = VideoTestState(source, settings)
            fun change(f: (VideoTestState) -> VideoTestState) = _state.update { it?.let(f) }
            fun checkStop() = coroutineContext.ensureActive()
            try {
                val a = app.videoCodec.analyse(
                    source, settings, ::checkStop,
                    onProgress = { p -> change { it.copy(progress = p) } },
                    onProbe = { line -> change { it.copy(probes = it.probes + line) } },
                )
                val probe = when (val r = a.result) {
                    is SearchResult.Found -> r.probe
                    is SearchResult.NotFound -> r.closest
                }
                change {
                    it.copy(
                        percent = probe.percent,
                        outcome = when (val r = a.result) {
                            is SearchResult.Found -> "Would encode at ${a.plan.describe(probe.level)}"
                            is SearchResult.NotFound -> "Would be skipped: ${r.reason}"
                        },
                        progress = VideoProgress("Saving frames to compare"),
                    )
                }
                a.let { app.videoCodec.framePairs(it, probe.level, ::checkStop) }.forEachIndexed { i, (before, after) ->
                    val pair = FramePair(save(before, "$i-before"), save(after, "$i-after"))
                    change { it.copy(frames = it.frames + pair) }
                }
            } catch (e: CancellationException) {
                change { it.copy(outcome = it.outcome ?: "Cancelled") }
            } catch (e: Throwable) { // includes OutOfMemoryError
                change { it.copy(outcome = "Would be left alone: ${e.message ?: e}") }
            } finally {
                change { it.copy(busy = false, progress = null) }
            }
        }
    }

    private fun save(b: Bitmap, name: String) = File(dir, "${System.nanoTime()}-$name.png").also { f ->
        f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }
}
