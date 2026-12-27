package dev.compressor

import android.app.Application
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import androidx.room.Room
import dev.compressor.video.VIDEO_EXTENSIONS
import dev.compressor.video.VideoCodec
import dev.compressor.video.VideoProcessor
import dev.compressor.video.VideoSettingsStore
import dev.compressor.video.VideoTest
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class Mode { IMAGES, VIDEOS }

/** Everything one mode owns: its queue, file types, add conditions and output folder. Modes share no state. */
class Workspace(app: App, val mode: Mode, val extensions: List<String>, dbName: String, prefsName: String, outputPath: String) {
    val outputRoot = File(app.storageRoot, outputPath)
    val dao = Room.databaseBuilder(app, QueueDb::class.java, dbName).build().queue()
    val scan = ScanStore(app.getSharedPreferences(prefsName, Context.MODE_PRIVATE), extensions)
    val scanner = Scanner(app.scope, dao, outputRoot)
    val files = OutputFiles(dao, app.storageRoot, outputRoot) { paths ->
        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null, null)
    }

    val duplicateExtensions = if (mode == Mode.IMAGES) DUPLICATE_IMAGE_EXTENSIONS else extensions
    /** Separate from [scan]: conditions for compressing, such as a minimum size, would hide the smaller copies. */
    val duplicateScan = ScanStore(app.getSharedPreferences("$prefsName-duplicates", Context.MODE_PRIVATE), duplicateExtensions)
    val duplicates = DuplicateFinder(app.scope, mode, app.signatures) { paths ->
        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null, null)
    }
}

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Sample files for the comparison view. Not in the cache folder, which Android empties at any time when storage is low. */
    val previewRoot by lazy { File(noBackupFilesDir, "previews") }
    val storageRoot: File by lazy { Environment.getExternalStorageDirectory() }

    val signatures by lazy { Room.databaseBuilder(this, SignatureDb::class.java, "signatures.db").build().signatures() }

    val images by lazy { Workspace(this, Mode.IMAGES, INPUT_EXTENSIONS, "queue.db", "settings", "Pictures/Compressed") }
    val settings by lazy { SettingsStore(this) }
    val codec by lazy { ImageCodec(this) }
    val samples by lazy { Samples(this) }
    val processor by lazy { Processor(images.files, codec) }

    val videos by lazy { Workspace(this, Mode.VIDEOS, VIDEO_EXTENSIONS, "video.db", "video", "Movies/Compressed") }
    val videoSettings by lazy { VideoSettingsStore(this) }
    val videoCodec by lazy { VideoCodec(this) }
    val videoProcessor by lazy { VideoProcessor(videos.files, videoCodec) }
    val videoTest by lazy { VideoTest(this) }

    fun workspace(mode: Mode) = if (mode == Mode.IMAGES) images else videos

    /** Finishes once leftovers from a killed run are cleaned up. */
    lateinit var recovery: Job
        private set

    override fun onCreate() {
        super.onCreate()
        recovery = scope.launch(Dispatchers.IO) {
            images.files.recover()
            videos.files.recover()
            previewRoot.deleteRecursively()
            // Earlier versions kept previews in the cache.
            File(cacheDir, "samples").deleteRecursively()
            File(cacheDir, "video-test").deleteRecursively()
        }
    }
}
