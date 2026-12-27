package dev.compressor

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.FileVisitResult.SKIP_SUBTREE
import java.nio.file.FileVisitResult.TERMINATE
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

data class ScanState(val active: Boolean, val seen: Int, val added: Int)

/** Walks folders and adds matching files to the queue in batches, so work can start before a scan ends. */
class Scanner(private val scope: CoroutineScope, private val dao: QueueDao, private val outputRoot: File) {
    private val _state = MutableStateFlow<ScanState?>(null)
    val state = _state.asStateFlow()
    private var job: Job? = null

    /** Files picked by hand are always added. The filter only applies to folder contents. */
    fun add(paths: List<File>, options: ScanOptions) {
        val previous = job
        job = scope.launch(Dispatchers.IO) {
            previous?.join()
            _state.value = ScanState(true, 0, 0)
            try {
                scan(paths, options)
            } finally {
                _state.value = _state.value?.copy(active = false)
            }
        }
    }

    fun cancel() { job?.cancel() }
    fun dismiss() { if (_state.value?.active == false) _state.value = null }

    private suspend fun CoroutineScope.scan(paths: List<File>, options: ScanOptions) {
        val ownOutputs = dao.outputs().toHashSet()
        val batch = ArrayList<Item>(BATCH)
        var seen = 0
        var added = 0

        suspend fun flush() {
            added += dao.insert(batch).count { it != -1L }
            batch.clear()
            _state.value = ScanState(true, seen, added)
        }
        suspend fun offer(path: String, size: Long) {
            if (path in ownOutputs) return
            batch += Item(path = path, ext = extensionOf(path), size = size)
            if (batch.size >= BATCH) flush()
        }

        for (root in paths) {
            if (root.isFile) { seen++; offer(root.path, root.length()); continue }
            walkFiles(root, options, { isActive }, skip = outputRoot) { path, size ->
                seen++
                if (options.filter.matches(path, size)) runBlocking { offer(path, size) }
            }
        }
        flush()
    }

    private companion object { const val BATCH = 500 }
}

/** Reports every regular file below [root] that [options] allow by folder and visibility. The filter is up to the caller. */
fun walkFiles(root: File, options: ScanOptions, isActive: () -> Boolean, skip: File? = null, visit: (path: String, size: Long) -> Unit) {
    val rootPath = root.toPath()
    Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = when {
            !isActive() -> TERMINATE
            dir == rootPath -> CONTINUE
            !options.subfolders || dir.toFile() == skip -> SKIP_SUBTREE
            !options.hidden && dir.fileName.toString().startsWith(".") -> SKIP_SUBTREE
            else -> CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (!isActive()) return TERMINATE
            val name = file.fileName.toString()
            if (attrs.isRegularFile && !name.startsWith(OutputFiles.TEMP_PREFIX) && (options.hidden || !name.startsWith("."))) {
                visit(file.toString(), attrs.size())
            }
            return CONTINUE
        }

        // Unreadable entries such as Android/data must not end the scan.
        override fun visitFileFailed(file: Path, exc: IOException) = CONTINUE
        override fun postVisitDirectory(dir: Path, exc: IOException?) = CONTINUE
    })
}
