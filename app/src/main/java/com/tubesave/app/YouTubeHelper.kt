package com.tubesave.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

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
    private val mutex = Mutex()

    @Volatile
    private var initialized = false

    suspend fun ensureInit(context: Context) {
        if (initialized) return
        mutex.withLock {
            if (initialized) return
            val appCtx = context.applicationContext
            YoutubeDL.getInstance().init(appCtx)
            FFmpeg.getInstance().init(appCtx)
            initialized = true
        }
    }
}

object MediaStoreSaver {
    fun save(
        context: Context,
        sourceFile: File,
        displayTitle: String,
        mediaType: MediaType
    ): Uri {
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
        val fileName = "${YouTubeUrlParser.sanitizeFileName(displayTitle)}.$ext"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = if (mediaType == MediaType.VIDEO) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relPath = if (mediaType == MediaType.VIDEO) {
                "${Environment.DIRECTORY_MOVIES}/TubeSave"
            } else {
                "${Environment.DIRECTORY_MUSIC}/TubeSave"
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
                uri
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
            val targetDir = File(baseDir, "TubeSave").apply { mkdirs() }
            var targetFile = File(targetDir, fileName)
            if (targetFile.exists()) {
                val baseName = YouTubeUrlParser.sanitizeFileName(displayTitle)
                targetFile = File(targetDir, "${baseName}_${System.currentTimeMillis()}.$ext")
            }
            sourceFile.copyTo(targetFile, overwrite = false)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            Uri.fromFile(targetFile)
        }
    }
}
