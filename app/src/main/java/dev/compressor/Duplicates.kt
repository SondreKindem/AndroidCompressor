package dev.compressor

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The app writes JPEG XL files, so its own compressed copies have to be found too. */
val DUPLICATE_IMAGE_EXTENSIONS = INPUT_EXTENSIONS + "jxl"

/**
 * [width] and [height] are 0 when unknown. Files of a group with different [version]s look alike but differ in details,
 * so they do not count as copies of each other.
 */
data class DuplicateFile(
    val path: String, val size: Long, val modified: Long, val width: Int = 0, val height: Int = 0, val version: Int = 0,
) {
    fun isUnchanged() = File(path).let { it.isFile && it.length() == size && it.lastModified() == modified }
}

data class DuplicateGroup(val id: Int, val files: List<DuplicateFile>) {
    /** Sets of real copies. More than one means that the group needs a look before deleting. */
    val versions: List<List<DuplicateFile>> = files.groupBy { it.version }.values.toList()
}

enum class VideoMatch { CONTENT, NAME }

enum class Pick {
    LARGEST, OLDEST, NEWEST;

    /** Compressed copies keep the original's date. On equal dates the smallest file is picked, so the best copy stays. */
    fun from(files: List<DuplicateFile>): DuplicateFile = when (this) {
        LARGEST -> files.maxWith(compareBy({ it.size }, { it.modified }))
        OLDEST -> files.minWith(compareBy({ it.modified }, { it.size }))
        NEWEST -> files.minWith(compareBy({ -it.modified }, { it.size }))
    }
}

data class DuplicateProgress(val label: String, val done: Int = 0, val total: Int = 0, val canStop: Boolean = true)

data class DuplicateState(
    /** Null while idle. */
    val progress: DuplicateProgress? = null,
    /** Null until a search has finished. */
    val groups: List<DuplicateGroup>? = null,
    /** Paths to delete. */
    val selected: Set<String> = emptySet(),
    /** Set when the groups only share a file name. */
    val byName: Boolean = false,
    val message: String? = null,
)

/** Searches folders for duplicates and deletes the ones picked. Lives as long as the app, so leaving the screen is fine. */
class DuplicateFinder(
    private val scope: CoroutineScope,
    private val mode: Mode,
    private val signatures: SignatureDao,
    private val onFilesDeleted: (List<String>) -> Unit,
) {
    private val _state = MutableStateFlow(DuplicateState())
    val state = _state.asStateFlow()
    private var job: Job? = null

    /** Half the cores, so the device stays responsive. */
    private val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    private val io = Dispatchers.IO.limitedParallelism(workers)

    fun start(roots: List<File>, options: ScanOptions, match: VideoMatch) {
        val previous = job
        if (_state.value.progress?.canStop == false) return
        val byName = mode == Mode.VIDEOS && match == VideoMatch.NAME
        job = scope.launch(Dispatchers.IO) {
            previous?.cancelAndJoin()
            _state.value = DuplicateState(DuplicateProgress("Listing files"))
            try {
                val files = list(roots, options)
                val unreadable = AtomicInteger()
                val found = when {
                    mode == Mode.IMAGES -> similarImages(files, unreadable)
                    byName -> files.groupBy { File(it.path).nameWithoutExtension.lowercase() }.values.filter { it.size > 1 }
                    else -> sameContent(files, unreadable)
                }
                ensureActive()
                val groups = found.map { g -> g.sortedWith(compareBy<DuplicateFile> { it.version }.thenByDescending { it.size }) }
                    .sortedByDescending { g -> g.sumOf { it.size } - g.maxOf { it.size } }
                    .mapIndexed(::DuplicateGroup)
                val skipped = unreadable.get()
                _state.value = DuplicateState(
                    groups = groups,
                    byName = byName,
                    message = "Checked ${files.size} files" + if (skipped > 0) ", $skipped could not be read" else "",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = DuplicateState(message = "Search failed: ${e.message ?: e}")
            } finally {
                // Only a stopped search still shows progress here.
                _state.update { if (it.progress != null) DuplicateState(message = "Search stopped") else it }
            }
        }
    }

    fun stop() { if (_state.value.progress?.canStop == true) job?.cancel() }

    fun clear() { _state.update { if (it.progress == null) DuplicateState() else it } }

    fun toggle(path: String) = _state.update { it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path) }

    fun selectNone() = _state.update { it.copy(selected = emptySet()) }

    /** Replaces the selection with one file from every set of copies. A version that exists only once is never picked. */
    fun select(pick: Pick) = _state.update { s ->
        s.copy(selected = s.groups.orEmpty().flatMap { it.versions }.filter { it.size > 1 }.mapTo(HashSet()) { pick.from(it).path })
    }

    fun deleteSelected() {
        val before = _state.value
        val groups = before.groups ?: return
        if (before.progress != null || before.selected.isEmpty()) return
        _state.value = before.copy(progress = DuplicateProgress("Deleting", total = before.selected.size, canStop = false), message = null)
        job = scope.launch(Dispatchers.IO) {
            val gone = HashSet<String>()
            var freed = 0L
            var kept = 0
            for (copies in groups.flatMap { it.versions }) {
                val (doomed, rest) = copies.partition { it.path in before.selected }
                if (doomed.isEmpty()) continue
                // The list may be old. Never delete the last copy because the one meant to stay has since disappeared.
                if (rest.isNotEmpty() && rest.none { it.isUnchanged() }) { kept += doomed.size; continue }
                for (f in doomed) {
                    if (f.isUnchanged() && File(f.path).delete()) { gone += f.path; freed += f.size } else kept++
                }
                _state.update { it.copy(progress = it.progress?.copy(done = gone.size + kept)) }
            }
            if (gone.isNotEmpty()) onFilesDeleted(gone.toList())
            _state.value = before.copy(
                groups = groups.map { g -> g.copy(files = g.files.filter { it.path !in gone }) }.filter { it.files.size > 1 },
                selected = emptySet(),
                message = "Deleted ${gone.size} files, ${freed / 1_000_000} MB freed" +
                    if (kept > 0) ". $kept kept because they or their remaining copy changed, or could not be deleted" else "",
            )
        }
    }

    private fun CoroutineScope.list(roots: List<File>, options: ScanOptions): List<DuplicateFile> {
        // Overlapping picks must not make a file its own duplicate.
        val paths = LinkedHashSet<String>()
        for (root in roots) {
            if (root.isFile) paths += root.path
            else walkFiles(root, options, { isActive }) { path, size -> if (options.filter.matches(path, size)) paths += path }
        }
        ensureActive()
        return paths.map { File(it) }.map { DuplicateFile(it.path, it.length(), it.lastModified()) }.filter { it.size > 0 }
    }

    /** Runs [work] on every item with progress. A null result counts as [unreadable]. */
    private suspend fun <T, R : Any> process(
        label: String, items: List<T>, unreadable: AtomicInteger, onChunk: suspend (List<R>) -> Unit = {}, work: (T) -> R?,
    ): List<R> {
        val done = AtomicInteger()
        _state.update { it.copy(progress = DuplicateProgress(label, 0, items.size)) }
        return items.chunked(CHUNK).flatMap { chunk ->
            val next = AtomicInteger()
            val results = coroutineScope {
                List(workers) {
                    async(io) {
                        val mine = ArrayList<R>()
                        while (true) {
                            ensureActive()
                            val item = chunk.getOrNull(next.getAndIncrement()) ?: break
                            val result = work(item)
                            if (result != null) mine += result else unreadable.incrementAndGet()
                            val n = done.incrementAndGet()
                            _state.update { s -> s.copy(progress = s.progress?.let { it.copy(done = maxOf(it.done, n)) }) }
                        }
                        mine
                    }
                }.awaitAll().flatten()
            }
            onChunk(results)
            results
        }
    }

    private suspend fun similarImages(files: List<DuplicateFile>, unreadable: AtomicInteger): List<List<DuplicateFile>> {
        val known = files.chunked(CHUNK).flatMap { signatures.get(it.map(DuplicateFile::path)) }.associateBy { it.path }
        val (cached, new) = files.partition { f -> known[f.path].let { it != null && it.size == f.size && it.modified == f.modified } }
        val read = process(if (cached.isEmpty()) "Reading images" else "Reading new images", new, unreadable, signatures::put) { f ->
            // OutOfMemoryError included: one image must not end the search.
            try { SignatureReader.read(File(f.path)) } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
        }
        _state.update { it.copy(progress = DuplicateProgress("Comparing")) }
        val stale = signatures.paths().filter { !File(it).exists() }
        stale.chunked(CHUNK).forEach { signatures.remove(it) }
        val groups = ImageMatcher.group(cached.map { known.getValue(it.path) } + read)
            .map { g -> g.map { DuplicateFile(it.path, it.size, it.modified, it.width, it.height) } }
        return process("Checking details of groups", groups, unreadable) { splitVersions(it) }
    }

    /** Marks files that differ in details as separate versions. The first file of a group has the highest resolution. */
    private fun splitVersions(files: List<DuplicateFile>): List<DuplicateFile> {
        val seen = ArrayList<Planes>()
        var next = MAX_VERSIONS
        return files.map { f ->
            if (job?.isActive == false) return files
            val detail = try { SignatureReader.readDetail(File(f.path)) } catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
            val match = if (detail == null) -1 else seen.indexOfFirst { ImageDetail.sameDetails(it, detail) }
            f.copy(version = when {
                match >= 0 -> match
                detail != null && seen.size < MAX_VERSIONS -> { seen += detail; seen.lastIndex }
                // Nothing to compare with later, so it stays on its own. That is the safe side.
                else -> next++
            })
        }
    }

    /** Only files of equal size are opened, and only those with equal samples are read in full. */
    private suspend fun sameContent(files: List<DuplicateFile>, unreadable: AtomicInteger): List<List<DuplicateFile>> {
        var groups = files.groupBy { it.size }.values.filter { it.size > 1 }
        for ((label, hash) in listOf("Comparing samples" to ::sampleHash, "Confirming matches" to ::fullHash)) {
            groups = process(label, groups.flatten(), unreadable) { f ->
                runCatching { Triple(f.size, hash(File(f.path)), f) }.getOrNull()
            }.groupBy({ it.first to it.second }, { it.third }).values.filter { it.size > 1 }
        }
        return groups
    }

    private fun sampleHash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 shl 10)
        val last = (file.length() - buffer.size).coerceAtLeast(0)
        for (at in listOf(0, last / 2, last)) {
            input.channel.position(at)
            val n = input.read(buffer)
            if (n > 0) digest.update(buffer, 0, n)
        }
        hex(digest)
    }

    private fun fullHash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1 shl 20)
        while (true) {
            if (job?.isActive == false) throw IOException("Stopped")
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        hex(digest)
    }

    private fun hex(d: MessageDigest) = d.digest().joinToString("") { "%02x".format(it) }

    /** Also the size of database batches, which SQLite limits to 999 arguments. */
    private companion object {
        const val CHUNK = 500
        /** Versions kept in memory per group, at 0.8 MB each. */
        const val MAX_VERSIONS = 12
    }
}
