package dev.compressor

import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The file is fine, but converting it would lose something or is not worth it. */
class SkipException(message: String) : Exception(message)

/** Every further file would fail too, so the run stops instead of burning through the queue. */
class StorageFullException : IOException("Storage is full")

/** The user pressed Stop. The item goes back to the queue. */
class StoppedException : Exception()

/**
 * Puts finished files in place for one queue, images or videos. An original is only removed after its replacement is
 * complete, flushed to disk and moved into place.
 */
class OutputFiles(
    private val dao: QueueDao,
    private val storageRoot: File,
    private val outputRoot: File,
    private val onFilesChanged: (List<String>) -> Unit,
) {
    /** Picking a free output name and taking it must not interleave between workers. */
    private val commitLock = Mutex()

    /** Runs [work] for an item and records how it ended. [work] returns a note for the finished item. */
    suspend fun process(item: Item, work: suspend (File) -> String?) {
        try {
            val source = File(item.path)
            if (!source.isFile) throw IOException("File no longer exists")
            dao.finish(item.id, Status.DONE, work(source))
        } catch (e: CancellationException) {
            throw e
        } catch (e: StoppedException) {
            dao.release(item.id)
        } catch (e: SkipException) {
            dao.finish(item.id, Status.SKIPPED, e.message)
        } catch (e: Throwable) { // includes OutOfMemoryError from one huge file
            if (e is StorageFullException || e.isNoSpace()) {
                dao.release(item.id)
                throw StorageFullException()
            }
            dao.finish(item.id, Status.FAILED, if (e is OutOfMemoryError) "Not enough memory" else e.message ?: e.toString())
        }
    }

    /**
     * [write] fills a temporary file next to the final location and flushes it. The file is then moved into place, and
     * with [replace] the original is removed.
     */
    suspend fun publish(item: Item, source: File, ext: String, replace: Boolean, expectedBytes: Long, write: suspend (File) -> Unit) {
        val length = source.length()
        val modified = source.lastModified()
        val dir = if (replace) source.parentFile!! else outputDirFor(source)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create $dir")
        if (dir.usableSpace < expectedBytes + SPACE_MARGIN) throw StorageFullException()
        val temp = tempFile(dir, item.id)
        try {
            write(temp)
            temp.setLastModified(modified)
            if (source.length() != length || source.lastModified() != modified) {
                throw IOException("File changed while it was being compressed")
            }
            commitLock.withLock { commit(item, source, temp, dir, ext, replace) }
        } finally {
            temp.delete()
        }
    }

    private suspend fun commit(item: Item, source: File, temp: File, dir: File, ext: String, replace: Boolean) {
        val inPlace = replace && source.extension.equals(ext, ignoreCase = true)
        val target = if (inPlace) source else freeName(File(dir, "${source.nameWithoutExtension}.$ext"))
        dao.recordOutput(item.id, target.path, temp.length())
        if (inPlace) {
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } else {
            Files.move(temp.toPath(), target.toPath())
            if (replace) {
                try {
                    Files.delete(source.toPath())
                } catch (e: IOException) {
                    target.delete()
                    throw IOException("Original could not be deleted, kept it", e)
                }
            }
        }
        onFilesChanged(if (replace && !inPlace) listOf(target.path, source.path) else listOf(target.path))
    }

    private fun freeName(wanted: File): File {
        var f = wanted
        var n = 1
        while (f.exists()) f = File(wanted.parentFile, "${wanted.nameWithoutExtension} (${n++}).${wanted.extension}")
        return f
    }

    /** Mirrors the source folder structure below the output folder. */
    private fun outputDirFor(source: File): File {
        val parent = source.parentFile!!
        val relative = if (parent.startsWith(storageRoot)) parent.relativeTo(storageRoot).path
        else parent.path.removePrefix("/storage/")
        return File(outputRoot, relative)
    }

    /** Sorts out items that were in flight when the app was killed. Run once per process, before any work. */
    suspend fun recover() {
        for (item in dao.running()) {
            val source = File(item.path)
            tempFile(source.parentFile!!, item.id).delete()
            tempFile(outputDirFor(source), item.id).delete()
            val output = item.outPath?.let(::File)?.takeIf { it.length() == item.outSize && item.outSize > 0 }
            when {
                output != null && (output == source || !source.exists()) -> dao.finish(item.id, Status.DONE, null)
                item.attempts >= MAX_ATTEMPTS -> {
                    output?.delete()
                    dao.finish(item.id, Status.FAILED, "The app was killed $MAX_ATTEMPTS times during this file")
                }
                else -> {
                    // Our output landed but the original is still here. Drop the output and redo the file.
                    output?.delete()
                    dao.retryAfterCrash(item.id)
                }
            }
        }
    }

    private fun tempFile(dir: File, id: Long) = File(dir, "$TEMP_PREFIX$id.tmp")

    private fun Throwable.isNoSpace() =
        generateSequence(this) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC || it.message?.contains("ENOSPC") == true }

    companion object {
        const val TEMP_PREFIX = ".compressor-"
        private const val MAX_ATTEMPTS = 3
        private const val SPACE_MARGIN = 16L shl 20
    }
}
