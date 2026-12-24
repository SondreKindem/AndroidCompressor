package dev.compressor.video

import dev.compressor.Item
import dev.compressor.OutputFiles
import dev.compressor.SkipException
import dev.compressor.savingText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Handles one queued video from start to finish: search, encode, check, put in place. */
class VideoProcessor(private val files: OutputFiles, private val codec: VideoCodec) {
    private val _progress = MutableStateFlow<VideoProgress?>(null)
    val progress = _progress.asStateFlow()

    suspend fun process(item: Item, s: VideoSettings, checkStop: () -> Unit) {
        try {
            files.process(item) { source ->
                val length = source.length()
                val modified = source.lastModified()
                val analysis = codec.analyse(source, s, checkStop, { _progress.value = it })
                val probe = when (val r = analysis.result) {
                    is SearchResult.Found -> r.probe
                    is SearchResult.NotFound -> throw SkipException(r.reason)
                }
                var vmaf = 0.0
                files.publish(item, source, "mp4", s.replaceOriginal, (length * probe.percent / 100).toLong()) { temp ->
                    codec.encode(analysis, probe.level, temp, checkStop) { _progress.value = it }
                    // The search predicts from samples. The real file has to live up to it.
                    if (temp.length() * 100 > length * (100 - s.minSavingPercent)) throw SkipException(savingText(length, temp.length()))
                    vmaf = codec.check(analysis, temp, checkStop) { _progress.value = it }
                    if (vmaf < s.targetVmaf - CHECK_MARGIN) throw SkipException("Full encode only reached VMAF ${vmaf.text()}")
                    if (source.length() != length || source.lastModified() != modified) {
                        throw java.io.IOException("File changed while it was being compressed")
                    }
                }
                "${analysis.plan.describe(probe.level)}, VMAF ${vmaf.text()}"
            }
        } finally {
            _progress.value = null
        }
    }

    private companion object { const val CHECK_MARGIN = 1.0 }
}
