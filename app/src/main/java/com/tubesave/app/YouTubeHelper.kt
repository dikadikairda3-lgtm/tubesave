package com.tubesave.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.appcompat.app.AppCompatDelegate
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class MediaType {
    VIDEO,
    AUDIO
}

data class VideoMeta(
    val url: String,
    val title: String,
    val channel: String,
    val durationSec: Long,
    val thumbnailUrl: String?
)

data class DownloadOption(
    val label: String,
    val mediaType: MediaType,
    val formatArgs: List<String>
)

data class SavedMedia(
    val uri: Uri,
    val mimeType: String,
    val folderLabel: String
)

data class UpdateResult(
    val statusName: String,
    val version: String,
    val channelName: String,
    val didUpdate: Boolean
)

data class HistoryItem(
    val id: String,
    val title: String,
    val channel: String,
    val qualityLabel: String,
    val folderLabel: String,
    val uriString: String,
    val mimeType: String,
    val thumbnailUrl: String?,
    val mediaType: String,
    val timestamp: Long
)

object YouTubeUrlParser {
    private val urlRegex = Regex(
        """https?://(?:www\.|m\.)?(?:youtube\.com|youtu\.be|music\.youtube\.com)/[^\s"'<>]+""",
        RegexOption.IGNORE_CASE
    )

    private val allowedHosts = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "youtu.be",
        "music.youtube.com"
    )

    fun extract(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = urlRegex.find(raw)?.value ?: return null
        return match.trimEnd('.', ',', ')', ';', ']')
    }

    fun isValidYouTubeUrl(url: String): Boolean {
        return try {
            val host = Uri.parse(url).host?.lowercase() ?: return false
            host in allowedHosts
        } catch (_: Exception) {
            false
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return "Live"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) {
            String.format("%d:%02d:%02d", h, m, s)
        } else {
            String.format("%02d:%02d", m, s)
        }
    }

    fun sanitizeFileName(name: String): String {
        val cleaned = name
            .replace(Regex("""[\\/:*?"<>|]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(100)
        return cleaned.ifBlank { "TubeSave_Media" }
    }
}

object EngineManager {
    private const val PREF_NAME = "tubesave_settings"
    private const val KEY_LAST_UPDATE_MS = "ytdlp_last_update_ms"
    private const val KEY_LAST_APP_VERSION = "ytdlp_last_app_version"
    private const val KEY_LAST_FAIL_RETRY_MS = "ytdlp_last_fail_retry_ms"

    private const val AUTO_UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val FAIL_UPDATE_COOLDOWN_MS = 10L * 60L * 1000L

    private val initMutex = Mutex()
    private val updateMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    var isUpdating: Boolean = false
        private set

    suspend fun ensureInit(context: Context) {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            val appCtx = context.applicationContext
            YoutubeDL.getInstance().init(appCtx)
            FFmpeg.getInstance().init(appCtx)
            initialized = true
        }
    }

    suspend fun awaitUpdateIfRunning() {
        if (!updateMutex.isLocked) return
        updateMutex.withLock {
            // Tunggu sampai proses update selesai
        }
    }

    fun needsAutoUpdate(context: Context): Boolean {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val lastMs = prefs.getLong(KEY_LAST_UPDATE_MS, 0L)
        val lastAppVer = prefs.getLong(KEY_LAST_APP_VERSION, -1L)
        val currentAppVer = getAppVersionCode(appCtx)
        val currentYtVer = runCatching { YoutubeDL.getInstance().version(appCtx) }.getOrNull()

        return currentYtVer.isNullOrBlank() ||
            lastMs <= 0L ||
            lastAppVer != currentAppVer ||
            (System.currentTimeMillis() - lastMs) >= AUTO_UPDATE_INTERVAL_MS
    }

    fun canRetryUpdateOnError(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val lastRetry = prefs.getLong(KEY_LAST_FAIL_RETRY_MS, 0L)
        return (System.currentTimeMillis() - lastRetry) >= FAIL_UPDATE_COOLDOWN_MS
    }

    suspend fun autoUpdateIfNeeded(
        context: Context,
        ignoreSchedule: Boolean = false
    ): UpdateResult? {
        val appCtx = context.applicationContext
        ensureInit(appCtx)

        if (!ignoreSchedule && !needsAutoUpdate(appCtx)) {
            return null
        }
        if (ignoreSchedule && !canRetryUpdateOnError(appCtx)) {
            return null
        }

        return updateMutex.withLock {
            if (!ignoreSchedule && !needsAutoUpdate(appCtx)) {
                return@withLock null
            }
            if (ignoreSchedule) {
                if (!canRetryUpdateOnError(appCtx)) {
                    return@withLock null
                }
                appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_FAIL_RETRY_MS, System.currentTimeMillis())
                    .apply()
            }
            runUpdateUnlocked(appCtx)
        }
    }

    suspend fun forceUpdate(context: Context): UpdateResult {
        val appCtx = context.applicationContext
        ensureInit(appCtx)
        return updateMutex.withLock {
            runUpdateUnlocked(appCtx)
        }
    }

    private fun runUpdateUnlocked(appCtx: Context): UpdateResult {
        isUpdating = true
        return try {
            val (status, usedChannel) = try {
                YoutubeDL.getInstance().updateYoutubeDL(
                    appCtx,
                    YoutubeDL.UpdateChannel.NIGHTLY
                ) to "nightly"
            } catch (_: Exception) {
                YoutubeDL.getInstance().updateYoutubeDL(
                    appCtx,
                    YoutubeDL.UpdateChannel.STABLE
                ) to "stable"
            }
            val ver = YoutubeDL.getInstance().version(appCtx) ?: "-"
            val statusName = status?.name ?: "OK"
            appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis())
                .putLong(KEY_LAST_APP_VERSION, getAppVersionCode(appCtx))
                .apply()
            UpdateResult(
                statusName = statusName,
                version = ver,
                channelName = usedChannel,
                didUpdate = statusName == "DONE"
            )
        } finally {
            isUpdating = false
        }
    }

    private fun getAppVersionCode(context: Context): Long {
        return try {
            val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
        } catch (_: Exception) {
            0L
        }
    }
}

object MediaStoreSaver {
    fun save(
        context: Context,
        sourceFile: File,
        displayTitle: String,
        mediaType: MediaType
    ): SavedMedia {
        val ext = sourceFile.extension.lowercase().ifBlank {
            if (mediaType == MediaType.VIDEO) "mp4" else "m4a"
        }
        val mimeType = when (ext) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> if (mediaType == MediaType.VIDEO) "video/webm" else "audio/webm"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus", "ogg" -> "audio/ogg"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: if (mediaType == MediaType.VIDEO) "video/mp4" else "audio/mpeg"
        }
        val folderLabel = if (mediaType == MediaType.VIDEO) {
            "Movies/TubeSave/Video"
        } else {
            "Music/TubeSave/MP3"
        }
        val fileName = "${YouTubeUrlParser.sanitizeFileName(displayTitle)}.$ext"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = if (mediaType == MediaType.VIDEO) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relPath = if (mediaType == MediaType.VIDEO) {
                "${Environment.DIRECTORY_MOVIES}/TubeSave/Video"
            } else {
                "${Environment.DIRECTORY_MUSIC}/TubeSave/MP3"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Gagal membuat file di MediaStore")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { inp ->
                        inp.copyTo(out)
                    }
                } ?: throw IllegalStateException("Gagal membuka stream tujuan")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                SavedMedia(uri, mimeType, folderLabel)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            val baseDir = Environment.getExternalStoragePublicDirectory(
                if (mediaType == MediaType.VIDEO) {
                    Environment.DIRECTORY_MOVIES
                } else {
                    Environment.DIRECTORY_MUSIC
                }
            )
            val subFolder = if (mediaType == MediaType.VIDEO) "TubeSave/Video" else "TubeSave/MP3"
            val targetDir = File(baseDir, subFolder).apply { mkdirs() }
            var targetFile = File(targetDir, fileName)
            if (targetFile.exists()) {
                val baseName = YouTubeUrlParser.sanitizeFileName(displayTitle)
                targetFile = File(targetDir, "${baseName}_${System.currentTimeMillis()}.$ext")
            }
            sourceFile.copyTo(targetFile, overwrite = false)

            var scannedUri: Uri? = null
            val latch = CountDownLatch(1)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType)
            ) { _, uri ->
                scannedUri = uri
                latch.countDown()
            }
            latch.await(5, TimeUnit.SECONDS)
            SavedMedia(scannedUri ?: Uri.fromFile(targetFile), mimeType, folderLabel)
        }
    }
}

object HistoryStore {
    private const val PREF_NAME = "tubesave_history"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 200
    private val lock = Any()

    fun load(context: Context): List<HistoryItem> = synchronized(lock) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        HistoryItem(
                            id = obj.optString("id"),
                            title = obj.optString("title"),
                            channel = obj.optString("channel"),
                            qualityLabel = obj.optString("qualityLabel"),
                            folderLabel = obj.optString("folderLabel"),
                            uriString = obj.optString("uriString"),
                            mimeType = obj.optString("mimeType"),
                            thumbnailUrl = obj.optString("thumbnailUrl", "").takeIf { it.isNotBlank() },
                            mediaType = obj.optString("mediaType"),
                            timestamp = obj.optLong("timestamp")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, item: HistoryItem) = synchronized(lock) {
        val updated = (listOf(item) + load(context)).take(MAX_ITEMS)
        saveInternal(context, updated)
    }

    fun delete(context: Context, id: String) = synchronized(lock) {
        val updated = load(context).filterNot { it.id == id }
        saveInternal(context, updated)
    }

    fun clear(context: Context) = synchronized(lock) {
        saveInternal(context, emptyList())
    }

    private fun saveInternal(context: Context, items: List<HistoryItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("channel", item.channel)
                    put("qualityLabel", item.qualityLabel)
                    put("folderLabel", item.folderLabel)
                    put("uriString", item.uriString)
                    put("mimeType", item.mimeType)
                    put("thumbnailUrl", item.thumbnailUrl ?: "")
                    put("mediaType", item.mediaType)
                    put("timestamp", item.timestamp)
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .apply()
    }
}

object ThemeStore {
    private const val PREF_NAME = "tubesave_settings"
    private const val KEY_THEME = "theme_mode"

    const val MODE_SYSTEM = 0
    const val MODE_LIGHT = 1
    const val MODE_DARK = 2

    fun getMode(context: Context): Int {
        return context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_THEME, MODE_SYSTEM)
    }

    fun setMode(context: Context, mode: Int) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_THEME, mode)
            .apply()
        applyMode(mode)
    }

    fun apply(context: Context) {
        applyMode(getMode(context))
    }

    private fun applyMode(mode: Int) {
        val nightMode = when (mode) {
            MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }
}
