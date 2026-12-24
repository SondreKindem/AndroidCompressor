package dev.compressor

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class Sample(
    val source: File,
    val sourceSize: Long,
    val output: File? = null,
    val outputSize: Long = 0,
    /** Why no output exists. */
    val problem: String? = null,
)

data class SampleSet(
    val settings: Settings,
    val samples: List<Sample>,
    val busy: Boolean,
    /** Other images were asked for, but the queue has none besides these. */
    val noOthers: Boolean = false,
)

/** Picks random waiting files for previews, going through the whole queue before any file comes back. */
class PreviewPicker(private val dao: QueueDao) {
    private val seen = HashSet<String>()

    /** Never returns a file from [shown]. Empty when nothing else is waiting. */
    suspend fun others(count: Int, shown: Set<String>): List<File> {
        var picked = pick(count, seen + shown)
        if (picked.isEmpty()) {
            seen.clear()
            picked = pick(count, shown)
        }
        seen += picked
        return picked.map(::File)
    }

    private suspend fun pick(count: Int, exclude: Set<String>) =
        dao.randomPending(count + exclude.size).map { it.path }.filter { it !in exclude }.take(count)
}

/** Runs a few queued images through the real encoder into private storage. Never touches the originals. */
class Samples(private val app: App) {
    private val dir = File(app.previewRoot, "samples")
    private val _state = MutableStateFlow<SampleSet?>(null)
    val state = _state.asStateFlow()
    private val picker = PreviewPicker(app.images.dao)
    private var job: Job? = null

    /** Keeps the current images when [reuse] is set, to compare settings on the same photos. */
    fun generate(reuse: Boolean) {
        val previous = job
        previous?.cancel()
        job = app.scope.launch(Dispatchers.IO) {
            previous?.join()
            app.recovery.join()
            val settings = app.settings.settings.value
            val shown = _state.value?.samples.orEmpty().map { it.source }
            val files = shown.filter { reuse && it.isFile }.ifEmpty { picker.others(COUNT, shown.mapTo(HashSet()) { it.path }) }
            if (files.isEmpty()) {
                _state.update { it?.copy(busy = false, noOthers = true) }
                return@launch
            }
            dir.deleteRecursively()
            dir.mkdirs()
            _state.value = SampleSet(settings, files.map { Sample(it, it.length()) }, busy = true)
            files.forEachIndexed { i, file ->
                if (!isActive) return@launch
                val result = run(file, File(dir, "${System.nanoTime()}.${settings.format.ext}"), settings)
                _state.update { s -> s?.copy(samples = s.samples.mapIndexed { j, old -> if (j == i) result else old }) }
            }
            _state.update { it?.copy(busy = false) }
        }
    }

    private fun run(source: File, output: File, settings: Settings): Sample {
        val sample = Sample(source, source.length())
        return try {
            val encoded = app.codec.encode(source, settings)
            output.writeBytes(encoded.bytes)
            sample.copy(output = output, outputSize = encoded.bytes.size.toLong())
        } catch (e: Throwable) { // OutOfMemoryError included: one image must not take the app down
            sample.copy(problem = if (e is OutOfMemoryError) "Not enough memory" else e.message ?: e.toString())
        }
    }

    private companion object { const val COUNT = 4 }
}
