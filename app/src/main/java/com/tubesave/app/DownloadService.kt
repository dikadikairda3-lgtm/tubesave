package com.tubesave.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

sealed class DownloadState {
    object Idle : DownloadState()

    data class Running(
        val title: String,
        val label: String,
        val progress: Int,
        val indeterminate: Boolean,
        val statusText: String
    ) : DownloadState()

    data class Completed(
        val eventId: Long,
        val title: String,
        val label: String,
        val folderLabel: String
    ) : DownloadState()

    data class Cancelled(
        val eventId: Long,
        val title: String,
        val label: String
    ) : DownloadState()

    data class Failed(
        val eventId: Long,
        val title: String,
        val label: String,
        val errorText: String
    ) : DownloadState()
}

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val speedRegex = Regex("""at\s+([^\s]+/s)""")

    @Volatile
    private var isDownloading = false

    @Volatile
    private var activeTaskId: String? = null

    @Volatile
    private var cancelRequested = false

    @Volatile
    private var lastNotifUpdateMs = 0L

    private var wakeLock: PowerManager.WakeLock? = null

    private val notificationManager: NotificationManager by lazy {
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_CANCEL -> {
                cancelActiveDownload()
            }
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_URL)
                if (url.isNullOrBlank()) {
                    if (!isDownloading) stopSelf()
                    return START_NOT_STICKY
                }
                if (isDownloading) {
                    return START_NOT_STICKY
                }

                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Tanpa Judul" }
                val channel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
                val thumbnailUrl = intent.getStringExtra(EXTRA_THUMBNAIL)
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
                val mediaTypeName = intent.getStringExtra(EXTRA_MEDIA_TYPE) ?: MediaType.VIDEO.name
                val mediaType = runCatching { MediaType.valueOf(mediaTypeName) }.getOrDefault(MediaType.VIDEO)
                val formatArgs = intent.getStringArrayListExtra(EXTRA_FORMAT_ARGS) ?: arrayListOf()
                val extractorArgs = intent.getStringExtra(EXTRA_EXTRACTOR_ARGS)

                startForegroundSafely(
                    buildProgressNotification(
                        title = "$label • $title",
                        text = "Memulai unduhan...",
                        progress = 0,
                        indeterminate = true
                    )
                )

                runDownload(
                    url = url,
                    title = title,
                    channel = channel,
                    thumbnailUrl = thumbnailUrl,
                    label = label,
                    mediaType = mediaType,
                    formatArgs = formatArgs,
                    extractorArgs = extractorArgs
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun runDownload(
        url: String,
        title: String,
        channel: String,
        thumbnailUrl: String?,
        label: String,
        mediaType: MediaType,
        formatArgs: List<String>,
        extractorArgs: String?
    ) {
        val taskId = UUID.randomUUID().toString()
        val tempDir = File(cacheDir, "ts_dl/$taskId").apply { mkdirs() }
        val cookiesFile = File(filesDir, "cookies.txt")
        val notifTitle = "$label • $title"

        isDownloading = true
        cancelRequested = false
        activeTaskId = taskId
        lastNotifUpdateMs = 0L

        _state.value = DownloadState.Running(
            title = title,
            label = label,
            progress = 0,
            indeterminate = true,
            statusText = "Memulai unduhan..."
        )

        acquireWakeLock()

        serviceScope.launch {
            var usedVersion = "-"
            try {
                EngineManager.ensureInit(applicationContext)
                usedVersion = YoutubeDL.getInstance().version(applicationContext) ?: "-"

                if (cancelRequested) {
                    throw InterruptedException("Canceled")
                }

                val request = YoutubeDLRequest(url).apply {
                    addOption("--no-playlist")
                    if (cookiesFile.exists() && cookiesFile.length() > 0L) {
                        addOption("--cookies", cookiesFile.absolutePath)
                    }
                    if (!extractorArgs.isNullOrBlank()) {
                        addOption("--extractor-args", extractorArgs)
                    }
                    addOption("--no-mtime")
                    addOption("--newline")
                    addOption("-o", "${tempDir.absolutePath}/output.%(ext)s")
                    formatArgs.forEach { addOption(it) }
                }

                YoutubeDL.getInstance().execute(
                    request = request,
                    processId = taskId,
                    callback = { progress, _, line ->
                        if (cancelRequested) return@execute
                        val now = System.currentTimeMillis()
                        val isProcessing = line.contains("[ExtractAudio]") ||
                            line.contains("[Merger]") ||
                            line.contains("[Fixup")

                        if (isProcessing) {
                            val statusText = "Memproses file dengan ffmpeg..."
                            _state.value = DownloadState.Running(
                                title = title,
                                label = label,
                                progress = 100,
                                indeterminate = true,
                                statusText = statusText
                            )
                            if (now - lastNotifUpdateMs >= 500L) {
                                lastNotifUpdateMs = now
                                notificationManager.notify(
                                    NOTIF_PROGRESS_ID,
                                    buildProgressNotification(notifTitle, statusText, 100, true)
                                )
                            }
                        } else if (progress >= 0f) {
                            val pct = progress.toInt().coerceIn(0, 100)
                            val speed = speedRegex.find(line)?.groupValues?.get(1)
                            val statusText = if (speed != null) "$pct% • $speed" else "$pct%"
                            _state.value = DownloadState.Running(
                                title = title,
                                label = label,
                                progress = pct,
                                indeterminate = false,
                                statusText = statusText
                            )
                            if (now - lastNotifUpdateMs >= 400L || pct == 100) {
                                lastNotifUpdateMs = now
                                notificationManager.notify(
                                    NOTIF_PROGRESS_ID,
                                    buildProgressNotification(notifTitle, statusText, pct, false)
                                )
                            }
                        }
                    }
                )

                if (cancelRequested) {
                    throw InterruptedException("Canceled")
                }

                val outputFile = tempDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("File hasil unduhan tidak ditemukan")

                val saved = MediaStoreSaver.save(
                    context = applicationContext,
                    sourceFile = outputFile,
                    displayTitle = title,
                    mediaType = mediaType
                )

                HistoryStore.add(
                    applicationContext,
                    HistoryItem(
                        id = taskId,
                        title = title,
                        channel = channel,
                        qualityLabel = label,
                        folderLabel = saved.folderLabel,
                        uriString = saved.uri.toString(),
                        mimeType = saved.mimeType,
                        thumbnailUrl = thumbnailUrl,
                        mediaType = mediaType.name,
                        timestamp = System.currentTimeMillis()
                    )
                )

                _state.value = DownloadState.Completed(
                    eventId = System.currentTimeMillis(),
                    title = title,
                    label = label,
                    folderLabel = saved.folderLabel
                )
                postDoneNotification(
                    title = "Selesai • $label",
                    text = "$title → ${saved.folderLabel}",
                    saved = saved
                )
            } catch (e: Exception) {
                val isCancelled = cancelRequested ||
                    e is InterruptedException ||
                    e.javaClass.simpleName.contains("Canceled", ignoreCase = true)

                if (isCancelled) {
                    _state.value = DownloadState.Cancelled(
                        eventId = System.currentTimeMillis(),
                        title = title,
                        label = label
                    )
                } else {
                    val err = "Unduhan gagal (yt-dlp: $usedVersion):\n${e.message}"
                    _state.value = DownloadState.Failed(
                        eventId = System.currentTimeMillis(),
                        title = title,
                        label = label,
                        errorText = err
                    )
                    postDoneNotification(
                        title = "Unduhan gagal",
                        text = title,
                        saved = null
                    )
                }
            } finally {
                tempDir.deleteRecursively()
                releaseWakeLock()
                isDownloading = false
                activeTaskId = null
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun cancelActiveDownload() {
        val id = activeTaskId ?: return
        cancelRequested = true
        Thread {
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_PROGRESS_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            101,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(R.drawable.ic_launcher_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, progress, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "Batal", cancelPending)
            .build()
    }

    private fun postDoneNotification(title: String, text: String, saved: SavedMedia?) {
        val contentIntent = if (saved != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(saved.uri, saved.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val pending = PendingIntent.getActivity(
            this,
            102,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_DONE_ID)
            .setSmallIcon(R.drawable.ic_launcher_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        notificationManager.notify(NOTIF_DONE_ID, notification)
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "Progres Unduhan",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan progres unduhan aktif"
            }
            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                "Status Unduhan",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifikasi saat unduhan selesai atau gagal"
            }
            notificationManager.createNotificationChannel(progressChannel)
            notificationManager.createNotificationChannel(doneChannel)
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TubeSave:DownloadLock")
            wakeLock?.acquire(2 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        cancelActiveDownload()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_PROGRESS_ID = "tubesave_download_progress"
        private const val CHANNEL_DONE_ID = "tubesave_download_done"
        private const val NOTIF_PROGRESS_ID = 1001
        private const val NOTIF_DONE_ID = 1002

        private const val ACTION_START = "com.tubesave.app.action.START_DOWNLOAD"
        private const val ACTION_CANCEL = "com.tubesave.app.action.CANCEL_DOWNLOAD"

        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_CHANNEL = "extra_channel"
        private const val EXTRA_THUMBNAIL = "extra_thumbnail"
        private const val EXTRA_LABEL = "extra_label"
        private const val EXTRA_MEDIA_TYPE = "extra_media_type"
        private const val EXTRA_FORMAT_ARGS = "extra_format_args"
        private const val EXTRA_EXTRACTOR_ARGS = "extra_extractor_args"

        private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
        val state: StateFlow<DownloadState> = _state.asStateFlow()

        fun start(
            context: Context,
            meta: VideoMeta,
            option: DownloadOption,
            extractorArgs: String?
        ) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, meta.url)
                putExtra(EXTRA_TITLE, meta.title)
                putExtra(EXTRA_CHANNEL, meta.channel)
                putExtra(EXTRA_THUMBNAIL, meta.thumbnailUrl)
                putExtra(EXTRA_LABEL, option.label)
                putExtra(EXTRA_MEDIA_TYPE, option.mediaType.name)
                putStringArrayListExtra(EXTRA_FORMAT_ARGS, ArrayList(option.formatArgs))
                putExtra(EXTRA_EXTRACTOR_ARGS, extractorArgs)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }
}
