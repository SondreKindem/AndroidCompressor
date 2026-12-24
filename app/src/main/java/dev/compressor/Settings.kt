package dev.compressor

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Format(val ext: String, val label: String) {
    WEBP("webp", "WebP"),
    JXL("jxl", "JPEG XL"),
}

data class Settings(
    val format: Format = Format.WEBP,
    val quality: Int = 80,
    val lossless: Boolean = false,
    /** JPEG XL only: 1 (fast) to 9 (small). */
    val effort: Int = 5,
    /** JPEG XL only: repack JPEGs so the original file can be restored bit for bit. */
    val jpegLossless: Boolean = false,
    val minSavingPercent: Int = 10,
    val replaceOriginal: Boolean = false,
    val keepMetadata: Boolean = true,
    /** Skip HDR gain-map and motion photos, whose extra data a re-encode would drop. */
    val protectSpecial: Boolean = true,
) {
    /** JPEG repacking carries metadata along, so it is off when metadata must be stripped. */
    val repackJpeg get() = format == Format.JXL && jpegLossless && keepMetadata

    fun isSmallEnough(original: Long, compressed: Long) =
        compressed < original && compressed * 100 <= original * (100 - minSavingPercent)
}

val INPUT_EXTENSIONS = listOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif", "bmp")

/** Conditions for picking files while scanning, and for removing queued ones. */
data class FileFilter(
    val extensions: Set<String>,
    val minBytes: Long = 0,
    val maxBytes: Long = Long.MAX_VALUE,
    val pathContains: String = "",
) {
    fun matches(path: String, size: Long) =
        extensionOf(path) in extensions && size in minBytes..maxBytes &&
            (pathContains.isBlank() || path.contains(pathContains.trim(), ignoreCase = true))
}

data class ScanOptions(
    val filter: FileFilter,
    val subfolders: Boolean = true,
    val hidden: Boolean = false,
)

fun extensionOf(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private fun load(): Settings {
        val d = Settings()
        return Settings(
            format = Format.entries.find { it.name == prefs.getString("format", null) } ?: d.format,
            quality = prefs.getInt("quality", d.quality),
            lossless = prefs.getBoolean("lossless", d.lossless),
            effort = prefs.getInt("effort", d.effort),
            jpegLossless = prefs.getBoolean("jpegLossless", d.jpegLossless),
            minSavingPercent = prefs.getInt("minSaving", d.minSavingPercent),
            replaceOriginal = prefs.getBoolean("replace", d.replaceOriginal),
            keepMetadata = prefs.getBoolean("metadata", d.keepMetadata),
            protectSpecial = prefs.getBoolean("protect", d.protectSpecial),
        )
    }

    fun update(s: Settings) {
        _settings.value = s
        prefs.edit {
            putString("format", s.format.name)
            putInt("quality", s.quality)
            putBoolean("lossless", s.lossless)
            putInt("effort", s.effort)
            putBoolean("jpegLossless", s.jpegLossless)
            putInt("minSaving", s.minSavingPercent)
            putBoolean("replace", s.replaceOriginal)
            putBoolean("metadata", s.keepMetadata)
            putBoolean("protect", s.protectSpecial)
        }
    }
}

/** Remembers the conditions for adding folders, separately for each mode. */
class ScanStore(private val prefs: SharedPreferences, extensions: List<String>) {
    private val _scan = MutableStateFlow(
        ScanOptions(
            filter = FileFilter(
                extensions = prefs.getStringSet("scanExt", null)?.toSet() ?: extensions.toSet(),
                minBytes = prefs.getLong("scanMin", 0),
                maxBytes = prefs.getLong("scanMax", Long.MAX_VALUE),
                pathContains = prefs.getString("scanText", "")!!,
            ),
            subfolders = prefs.getBoolean("scanSub", true),
            hidden = prefs.getBoolean("scanHidden", false),
        )
    )
    val options: StateFlow<ScanOptions> = _scan.asStateFlow()

    fun update(o: ScanOptions) {
        _scan.value = o
        prefs.edit {
            putStringSet("scanExt", o.filter.extensions)
            putLong("scanMin", o.filter.minBytes)
            putLong("scanMax", o.filter.maxBytes)
            putString("scanText", o.filter.pathContains)
            putBoolean("scanSub", o.subfolders)
            putBoolean("scanHidden", o.hidden)
        }
    }
}
