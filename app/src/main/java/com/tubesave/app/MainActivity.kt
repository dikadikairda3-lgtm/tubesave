package com.tubesave.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.color.MaterialColors
import com.tubesave.app.databinding.ActivityMainBinding
import com.tubesave.app.databinding.BottomSheetQualityBinding
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentMeta: VideoMeta? = null
    private var activeExtractorArgs: String? = null
    private var activeClientLabel: String = "default"
    private var ytDlpVersion: String = "-"
    private var isDownloading = false
    private var activeTaskId: String? = null
    @Volatile
    private var cancelRequested = false
    private var pendingDownload: Pair<VideoMeta, DownloadOption>? = null
    private var lastMessageText: String = ""

    private val speedRegex = Regex("""at\s+([^\s]+/s)""")
    private val cookiesFile: File by lazy { File(filesDir, "cookies.txt") }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingDownload
        pendingDownload = null
        if (granted && pending != null) {
            startDownload(pending.first, pending.second)
        } else if (!granted) {
            showError("Izin penyimpanan diperlukan di Android 9 ke bawah")
        }
    }

    private val cookiesPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importCookies(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        updateCookiesUi()
        initEngine()
        setupListeners()
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun hasCookies(): Boolean = cookiesFile.exists() && cookiesFile.length() > 0L

    private fun initEngine() {
        lifecycleScope.launch {
            try {
                val ver = withContext(Dispatchers.IO) {
                    EngineManager.ensureInit(applicationContext)
                    YoutubeDL.getInstance().version(applicationContext)
                }
                ytDlpVersion = ver ?: "-"
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
            } catch (e: Exception) {
                showError("Gagal menyiapkan engine:\n${e.message}")
                binding.tvEngineStatus.text = "Gagal menyiapkan engine"
            }
        }
    }

    private fun updateYoutubeDl() {
        if (isDownloading) {
            showError("Tunggu unduhan aktif selesai dulu")
            return
        }
        hideError()
        binding.progressFetch.visibility = View.VISIBLE
        binding.btnUpdateYtdlp.isEnabled = false
        binding.tvEngineStatus.text = "Mengupdate yt-dlp (nightly)..."

        lifecycleScope.launch {
            try {
                val (statusName, ver, channelName) = withContext(Dispatchers.IO) {
                    EngineManager.ensureInit(applicationContext)
                    val (status, usedChannel) = try {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            applicationContext,
                            YoutubeDL.UpdateChannel.NIGHTLY
                        ) to "nightly"
                    } catch (_: Exception) {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            applicationContext,
                            YoutubeDL.UpdateChannel.STABLE
                        ) to "stable"
                    }
                    val v = YoutubeDL.getInstance().version(applicationContext)
                    Triple(status?.name, v, usedChannel)
                }
                ytDlpVersion = ver ?: "-"
                val label = when (statusName) {
                    "DONE" -> "yt-dlp berhasil diupdate ($channelName)"
                    "ALREADY_UP_TO_DATE" -> "yt-dlp sudah terbaru ($channelName)"
                    else -> "Status update ($channelName): ${statusName ?: "OK"}"
                }
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                showInfo("$label\nVersi aktif: $ytDlpVersion")
            } catch (e: Exception) {
                binding.tvEngineStatus.text = "Update gagal • yt-dlp $ytDlpVersion"
                showError("Update yt-dlp gagal (versi saat ini: $ytDlpVersion):\n${e.message}")
            } finally {
                binding.progressFetch.visibility = View.GONE
                binding.btnUpdateYtdlp.isEnabled = true
            }
        }
    }

    private fun importCookies(uri: Uri) {
        lifecycleScope.launch {
            try {
                val size = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        cookiesFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    } ?: throw IllegalStateException("File tidak bisa dibaca")
                    cookiesFile.length()
                }
                if (size <= 0L) {
                    cookiesFile.delete()
                    showError("File cookies kosong")
                } else {
                    showInfo("Cookies berhasil diimpor ($size byte)")
                }
                updateCookiesUi()
            } catch (e: Exception) {
                showError("Gagal impor cookies:\n${e.message}")
            }
        }
    }

    private fun updateCookiesUi() {
        if (hasCookies()) {
            binding.tvCookiesStatus.text = "Cookies: aktif (${cookiesFile.length()} byte)"
            binding.btnClearCookies.visibility = View.VISIBLE
        } else {
            binding.tvCookiesStatus.text = "Cookies: belum dipasang (opsional)"
            binding.btnClearCookies.visibility = View.GONE
        }
    }

    private fun setupListeners() {
        binding.btnUpdateYtdlp.setOnClickListener {
            updateYoutubeDl()
        }

        binding.btnImportCookies.setOnClickListener {
            cookiesPickerLauncher.launch(arrayOf("*/*"))
        }

        binding.btnClearCookies.setOnClickListener {
            cookiesFile.delete()
            updateCookiesUi()
            showInfo("Cookies dihapus")
        }

        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (clipText.isNullOrBlank()) {
                showError("Clipboard kosong")
                return@setOnClickListener
            }
            val extracted = YouTubeUrlParser.extract(clipText)
            if (extracted != null && YouTubeUrlParser.isValidYouTubeUrl(extracted)) {
                binding.etUrl.setText(extracted)
                fetchMetadata(extracted)
            } else {
                binding.etUrl.setText(clipText.trim())
                showError("Tautan bukan dari YouTube")
            }
        }

        binding.btnFetch.setOnClickListener {
            val raw = binding.etUrl.text?.toString().orEmpty()
            val extracted = YouTubeUrlParser.extract(raw)
            if (extracted == null || !YouTubeUrlParser.isValidYouTubeUrl(extracted)) {
                showError("Masukkan tautan YouTube / Shorts / Music yang valid")
                return@setOnClickListener
            }
            binding.etUrl.setText(extracted)
            fetchMetadata(extracted)
        }

        binding.btnChooseQuality.setOnClickListener {
            if (isDownloading) {
                showError("Tunggu unduhan aktif selesai atau batalkan dulu")
                return@setOnClickListener
            }
            val meta = currentMeta ?: return@setOnClickListener
            showQualitySheet(meta)
        }

        binding.btnCancelDownload.setOnClickListener {
            cancelDownload()
        }

        binding.btnCopyError.setOnClickListener {
            if (lastMessageText.isNotBlank()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("TubeSave", lastMessageText))
                binding.btnCopyError.text = "Disalin"
            }
        }

        binding.btnCloseError.setOnClickListener {
            hideError()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val extracted = YouTubeUrlParser.extract(sharedText)
        if (extracted != null && YouTubeUrlParser.isValidYouTubeUrl(extracted)) {
            binding.etUrl.setText(extracted)
            fetchMetadata(extracted)
        } else if (!sharedText.isNullOrBlank()) {
            showError("TubeSave hanya mendukung tautan YouTube")
        }
    }

    private fun YoutubeDLRequest.applyCommonOptions(extractorArgs: String? = null) {
        addOption("--no-playlist")
        if (hasCookies()) {
            addOption("--cookies", cookiesFile.absolutePath)
        }
        if (!extractorArgs.isNullOrBlank()) {
            addOption("--extractor-args", extractorArgs)
        }
    }

    private fun buildClientProfiles(cookiesActive: Boolean): List<Pair<String, String?>> {
        return if (cookiesActive) {
            listOf(
                "default" to null,
                "tv_embedded" to "youtube:player_client=tv_embedded,tv",
                "tv" to "youtube:player_client=tv",
                "mweb" to "youtube:player_client=mweb",
                "web" to "youtube:player_client=web"
            )
        } else {
            listOf(
                "default" to null,
                "android_vr" to "youtube:player_client=android_vr",
                "android" to "youtube:player_client=android",
                "ios" to "youtube:player_client=ios",
                "tv" to "youtube:player_client=tv"
            )
        }
    }

    private fun shouldStopFallback(message: String): Boolean {
        return message.contains("Video unavailable", ignoreCase = true) ||
            message.contains("This video is private", ignoreCase = true) ||
            message.contains("Unable to resolve host", ignoreCase = true) ||
            message.contains("Name or service not known", ignoreCase = true)
    }

    private fun fetchMetadata(url: String) {
        hideError()
        activeExtractorArgs = null
        activeClientLabel = "default"
        binding.progressFetch.visibility = View.VISIBLE
        binding.cardPreview.visibility = View.GONE
        binding.btnFetch.isEnabled = false

        lifecycleScope.launch {
            try {
                val (meta, usedArgs, usedLabel) = withContext(Dispatchers.IO) {
                    EngineManager.ensureInit(applicationContext)
                    val ver = YoutubeDL.getInstance().version(applicationContext)
                    if (!ver.isNullOrBlank()) ytDlpVersion = ver

                    val cookiesActive = hasCookies()
                    val profiles = buildClientProfiles(cookiesActive)
                    val errors = mutableListOf<String>()

                    for ((label, args) in profiles) {
                        try {
                            val req = YoutubeDLRequest(url).apply {
                                applyCommonOptions(args)
                            }
                            val info = YoutubeDL.getInstance().getInfo(req)
                            val videoMeta = VideoMeta(
                                url = url,
                                title = info.title.orEmpty().ifBlank { "Tanpa Judul" },
                                channel = info.uploader.orEmpty().ifBlank { "Channel tidak diketahui" },
                                durationSec = info.duration.toLong(),
                                thumbnailUrl = info.thumbnail
                            )
                            return@withContext Triple(videoMeta, args, label)
                        } catch (e: Exception) {
                            val msg = e.message.orEmpty().trim()
                            val shortLine = msg.lineSequence()
                                .lastOrNull { it.isNotBlank() }
                                ?.take(180)
                                ?: e.javaClass.simpleName
                            errors.add("[$label] $shortLine")
                            if (shouldStopFallback(msg)) {
                                break
                            }
                        }
                    }

                    val header = "yt-dlp: $ytDlpVersion | cookies: ${if (cookiesActive) "aktif" else "tidak"}"
                    throw IllegalStateException("$header\n${errors.joinToString("\n")}")
                }

                currentMeta = meta
                activeExtractorArgs = usedArgs
                activeClientLabel = usedLabel
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion • $activeClientLabel"
                binding.tvVideoTitle.text = meta.title
                binding.tvChannel.text = meta.channel
                binding.tvDuration.text = YouTubeUrlParser.formatDuration(meta.durationSec)
                binding.ivThumbnail.load(meta.thumbnailUrl) {
                    crossfade(true)
                }
                binding.cardPreview.visibility = View.VISIBLE
            } catch (e: Exception) {
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                showError("Gagal membaca metadata:\n${e.message}")
            } finally {
                binding.progressFetch.visibility = View.GONE
                binding.btnFetch.isEnabled = true
            }
        }
    }

    private fun showQualitySheet(meta: VideoMeta) {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = BottomSheetQualityBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        fun pick(option: DownloadOption) {
            dialog.dismiss()
            checkPermissionAndStart(meta, option)
        }

        fun videoOpt(height: Int) = DownloadOption(
            label = "${height}p MP4",
            mediaType = MediaType.VIDEO,
            formatArgs = listOf(
                "-f", "bv*+ba/b",
                "-S", "res:$height,ext:mp4:m4a",
                "--merge-output-format", "mp4"
            )
        )

        fun mp3Opt(kbps: Int) = DownloadOption(
            label = "MP3 $kbps kbps",
            mediaType = MediaType.AUDIO,
            formatArgs = listOf(
                "-f", "ba/b",
                "-x",
                "--audio-format", "mp3",
                "--audio-quality", "${kbps}K"
            )
        )

        sheetBinding.btnVideo360.setOnClickListener { pick(videoOpt(360)) }
        sheetBinding.btnVideo480.setOnClickListener { pick(videoOpt(480)) }
        sheetBinding.btnVideo720.setOnClickListener { pick(videoOpt(720)) }
        sheetBinding.btnVideo1080.setOnClickListener { pick(videoOpt(1080)) }

        sheetBinding.btnMp364.setOnClickListener { pick(mp3Opt(64)) }
        sheetBinding.btnMp3128.setOnClickListener { pick(mp3Opt(128)) }
        sheetBinding.btnMp3192.setOnClickListener { pick(mp3Opt(192)) }
        sheetBinding.btnMp3320.setOnClickListener { pick(mp3Opt(320)) }

        sheetBinding.btnRawM4a.setOnClickListener {
            pick(
                DownloadOption(
                    label = "Audio Asli M4A",
                    mediaType = MediaType.AUDIO,
                    formatArgs = listOf("-f", "ba[ext=m4a]/ba/b")
                )
            )
        }
        sheetBinding.btnRawOpus.setOnClickListener {
            pick(
                DownloadOption(
                    label = "Audio Asli Opus",
                    mediaType = MediaType.AUDIO,
                    formatArgs = listOf("-f", "ba[acodec^=opus]/ba/b", "-x")
                )
            )
        }

        dialog.show()
    }

    private fun checkPermissionAndStart(meta: VideoMeta, option: DownloadOption) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingDownload = meta to option
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        startDownload(meta, option)
    }

    private fun startDownload(meta: VideoMeta, option: DownloadOption) {
        val taskId = UUID.randomUUID().toString()
        val tempDir = File(cacheDir, "ts_dl/$taskId").apply { mkdirs() }
        val extractorArgs = activeExtractorArgs

        hideError()
        isDownloading = true
        cancelRequested = false
        activeTaskId = taskId

        binding.cardDownload.visibility = View.VISIBLE
        binding.btnCancelDownload.isEnabled = true
        binding.tvDownloadTitle.text = "${option.label} • ${meta.title}"
        binding.progressDownload.isIndeterminate = false
        binding.progressDownload.progress = 0
        binding.tvDownloadStatus.text = "Memulai unduhan..."

        lifecycleScope.launch {
            try {
                val savedFolder = withContext(Dispatchers.IO) {
                    EngineManager.ensureInit(applicationContext)

                    val request = YoutubeDLRequest(meta.url).apply {
                        applyCommonOptions(extractorArgs)
                        addOption("--no-mtime")
                        addOption("--newline")
                        addOption("-o", "${tempDir.absolutePath}/output.%(ext)s")
                        option.formatArgs.forEach { addOption(it) }
                    }

                    YoutubeDL.getInstance().execute(
                        request = request,
                        processId = taskId,
                        callback = { progress, _, line ->
                            runOnUiThread {
                                if (cancelRequested) return@runOnUiThread
                                when {
                                    line.contains("[ExtractAudio]") ||
                                        line.contains("[Merger]") ||
                                        line.contains("[Fixup") -> {
                                        binding.progressDownload.isIndeterminate = true
                                        binding.tvDownloadStatus.text = "Memproses file dengan ffmpeg..."
                                    }
                                    progress >= 0f -> {
                                        binding.progressDownload.isIndeterminate = false
                                        val pct = progress.toInt().coerceIn(0, 100)
                                        binding.progressDownload.progress = pct
                                        val speed = speedRegex.find(line)?.groupValues?.get(1)
                                        binding.tvDownloadStatus.text = if (speed != null) {
                                            "$pct% • $speed"
                                        } else {
                                            "$pct%"
                                        }
                                    }
                                }
                            }
                        }
                    )

                    val outputFile = tempDir.listFiles()
                        ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                        ?.maxByOrNull { it.length() }
                        ?: throw IllegalStateException("File hasil unduhan tidak ditemukan")

                    MediaStoreSaver.save(
                        context = applicationContext,
                        sourceFile = outputFile,
                        displayTitle = meta.title,
                        mediaType = option.mediaType
                    )

                    if (option.mediaType == MediaType.VIDEO) "Movies/TubeSave" else "Music/TubeSave"
                }

                binding.progressDownload.isIndeterminate = false
                binding.progressDownload.progress = 100
                binding.tvDownloadStatus.text = "Selesai • Tersimpan di $savedFolder"
                binding.btnCancelDownload.isEnabled = false
                showInfo("Tersimpan di $savedFolder")
            } catch (e: Exception) {
                binding.progressDownload.isIndeterminate = false
                if (cancelRequested || e.javaClass.simpleName.contains("Canceled", ignoreCase = true)) {
                    binding.tvDownloadStatus.text = "Unduhan dibatalkan"
                    showInfo("Unduhan dibatalkan")
                } else {
                    binding.tvDownloadStatus.text = "Unduhan gagal"
                    showError("Unduhan gagal (yt-dlp: $ytDlpVersion | client: $activeClientLabel):\n${e.message}")
                }
                binding.btnCancelDownload.isEnabled = false
            } finally {
                tempDir.deleteRecursively()
                isDownloading = false
                activeTaskId = null
            }
        }
    }

    private fun cancelDownload() {
        val id = activeTaskId ?: return
        cancelRequested = true
        binding.btnCancelDownload.isEnabled = false
        binding.tvDownloadStatus.text = "Membatalkan..."
        Thread {
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun showError(text: String) {
        showBottomMessage(label = "Error", text = text, isError = true)
    }

    private fun showInfo(text: String) {
        showBottomMessage(label = "Info", text = text, isError = false)
    }

    private fun showBottomMessage(label: String, text: String, isError: Boolean) {
        lastMessageText = text
        val bgAttr = if (isError) {
            com.google.android.material.R.attr.colorErrorContainer
        } else {
            com.google.android.material.R.attr.colorSecondaryContainer
        }
        val fgAttr = if (isError) {
            com.google.android.material.R.attr.colorOnErrorContainer
        } else {
            com.google.android.material.R.attr.colorOnSecondaryContainer
        }
        val bgColor = MaterialColors.getColor(binding.cardBottomError, bgAttr)
        val fgColor = MaterialColors.getColor(binding.cardBottomError, fgAttr)

        binding.cardBottomError.setCardBackgroundColor(bgColor)
        binding.tvErrorLabel.text = label
        binding.tvErrorLabel.setTextColor(fgColor)
        binding.tvError.text = text
        binding.tvError.setTextColor(fgColor)
        binding.btnCopyError.text = "Salin"
        binding.btnCopyError.setTextColor(fgColor)
        binding.btnCopyError.visibility = if (isError) View.VISIBLE else View.GONE
        binding.btnCloseError.setTextColor(fgColor)
        binding.cardBottomError.visibility = View.VISIBLE
    }

    private fun hideError() {
        binding.cardBottomError.visibility = View.GONE
    }
}
