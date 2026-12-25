package com.tubesave.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var historyAdapter: HistoryAdapter

    private var currentMeta: VideoMeta? = null
    private var activeExtractorArgs: String? = null
    private var activeClientLabel: String = "default"
    private var ytDlpVersion: String = "-"
    private var pendingDownload: Pair<VideoMeta, DownloadOption>? = null
    private var lastMessageText: String = ""
    private var lastHandledEventId: Long = 0L
    private var askedNotifPermission = false
    private var selectedTabId: Int = R.id.nav_download
    private var historyFilterType: MediaType = MediaType.VIDEO

    private val cookiesFile: File by lazy { File(filesDir, "cookies.txt") }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingDownload
        pendingDownload = null
        if (granted && pending != null) {
            dispatchDownload(pending.first, pending.second)
        } else if (!granted) {
            showError("Izin penyimpanan diperlukan di Android 9 ke bawah")
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val pending = pendingDownload
        pendingDownload = null
        if (pending != null) {
            dispatchDownload(pending.first, pending.second)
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
        ThemeStore.apply(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()

        if (savedInstanceState != null) {
            lastHandledEventId = savedInstanceState.getLong(KEY_LAST_EVENT, 0L)
            selectedTabId = savedInstanceState.getInt(KEY_SELECTED_TAB, R.id.nav_download)
            askedNotifPermission = savedInstanceState.getBoolean(KEY_ASKED_NOTIF, false)
        }

        binding.tvError.movementMethod = ScrollingMovementMethod()

        setupHistory()
        setupBottomNav()
        setupThemeToggle()
        updateCookiesUi()
        initEngine()
        setupListeners()
        observeDownloadState()

        if (savedInstanceState == null) {
            handleShareIntent(intent)
        }
    }

    private fun applySystemBarInsets() {
        val rootView = binding.root
        val initialLeft = rootView.paddingLeft
        val initialTop = rootView.paddingTop
        val initialRight = rootView.paddingRight
        val initialBottom = rootView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(rootView)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_LAST_EVENT, lastHandledEventId)
        outState.putInt(KEY_SELECTED_TAB, selectedTabId)
        outState.putBoolean(KEY_ASKED_NOTIF, askedNotifPermission)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun hasCookies(): Boolean = cookiesFile.exists() && cookiesFile.length() > 0L

    private fun setupHistory() {
        historyAdapter = HistoryAdapter(
            onItemClick = { item -> playHistoryItem(item) },
            onDeleteClick = { item ->
                HistoryStore.delete(this, item.id)
                refreshHistory()
                showInfo("Item dihapus dari riwayat")
            }
        )
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = historyAdapter

        binding.toggleHistoryFilter.check(R.id.btnFilterVideo)
        binding.toggleHistoryFilter.addOnButtonCheckedListener { _, buttonId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            historyFilterType = if (buttonId == R.id.btnFilterAudio) {
                MediaType.AUDIO
            } else {
                MediaType.VIDEO
            }
            refreshHistory()
        }

        refreshHistory()
    }

    private fun refreshHistory() {
        val allItems = HistoryStore.load(this)
        val filtered = allItems.filter { it.mediaType == historyFilterType.name }
        historyAdapter.submitList(filtered)
        binding.tvHistoryEmpty.text = if (historyFilterType == MediaType.VIDEO) {
            "Belum ada riwayat Video"
        } else {
            "Belum ada riwayat MP3 / Audio"
        }
        binding.tvHistoryEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.btnClearHistory.visibility = if (allItems.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun playHistoryItem(item: HistoryItem) {
        val uri = Uri.parse(item.uriString)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(viewIntent)
        } catch (_: ActivityNotFoundException) {
            showError("Tidak ada aplikasi pemutar untuk membuka file ini")
        } catch (e: Exception) {
            showError("File mungkin sudah dipindah atau dihapus:\n${e.message}")
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.selectedItemId = selectedTabId
        showTab(selectedTabId)
        binding.bottomNav.setOnItemSelectedListener { item ->
            selectedTabId = item.itemId
            showTab(item.itemId)
            if (item.itemId == R.id.nav_history) {
                refreshHistory()
            }
            true
        }
    }

    private fun showTab(tabId: Int) {
        binding.scrollDownload.visibility = if (tabId == R.id.nav_download) View.VISIBLE else View.GONE
        binding.layoutHistory.visibility = if (tabId == R.id.nav_history) View.VISIBLE else View.GONE
        binding.scrollSettings.visibility = if (tabId == R.id.nav_settings) View.VISIBLE else View.GONE
    }

    private fun setupThemeToggle() {
        val currentMode = ThemeStore.getMode(this)
        val checkedId = when (currentMode) {
            ThemeStore.MODE_LIGHT -> R.id.btnThemeLight
            ThemeStore.MODE_DARK -> R.id.btnThemeDark
            else -> R.id.btnThemeSystem
        }
        binding.toggleTheme.check(checkedId)

        binding.toggleTheme.addOnButtonCheckedListener { _, buttonId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetMode = when (buttonId) {
                R.id.btnThemeLight -> ThemeStore.MODE_LIGHT
                R.id.btnThemeDark -> ThemeStore.MODE_DARK
                else -> ThemeStore.MODE_SYSTEM
            }
            if (targetMode != ThemeStore.getMode(this)) {
                ThemeStore.setMode(this, targetMode)
            }
        }
    }

    private fun initEngine() {
        lifecycleScope.launch {
            try {
                val ver = withContext(Dispatchers.IO) {
                    EngineManager.ensureInit(applicationContext)
                    YoutubeDL.getInstance().version(applicationContext)
                }
                ytDlpVersion = ver ?: "-"
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"

                if (DownloadService.state.value !is DownloadState.Running) {
                    val shouldUpdate = withContext(Dispatchers.IO) {
                        EngineManager.needsAutoUpdate(applicationContext)
                    }
                    if (shouldUpdate) {
                        binding.tvEngineStatus.text = "Memperbarui yt-dlp otomatis..."
                        binding.tvSettingsVersion.text = "Memperbarui yt-dlp otomatis..."
                        val updateRes = withContext(Dispatchers.IO) {
                            runCatching {
                                EngineManager.autoUpdateIfNeeded(applicationContext)
                            }.getOrNull()
                        }
                        if (updateRes != null) {
                            ytDlpVersion = updateRes.version
                            binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                            binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"
                            if (updateRes.didUpdate) {
                                showInfo("yt-dlp otomatis diperbarui (${updateRes.channelName})\nVersi aktif: $ytDlpVersion")
                            }
                        } else {
                            binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                            binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"
                        }
                    }
                }
            } catch (e: Exception) {
                showError("Gagal menyiapkan engine:\n${e.message}")
                binding.tvEngineStatus.text = "Gagal menyiapkan engine"
            }
        }
    }

    private fun updateYoutubeDl() {
        if (DownloadService.state.value is DownloadState.Running) {
            showError("Tunggu unduhan aktif selesai dulu")
            return
        }
        hideError()
        binding.progressUpdate.visibility = View.VISIBLE
        binding.btnUpdateYtdlp.isEnabled = false
        binding.tvSettingsVersion.text = "Mengupdate yt-dlp (nightly)..."

        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    EngineManager.forceUpdate(applicationContext)
                }
                ytDlpVersion = res.version
                val label = when (res.statusName) {
                    "DONE" -> "yt-dlp berhasil diupdate (${res.channelName})"
                    "ALREADY_UP_TO_DATE" -> "yt-dlp sudah terbaru (${res.channelName})"
                    else -> "Status update (${res.channelName}): ${res.statusName}"
                }
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"
                showInfo("$label\nVersi aktif: $ytDlpVersion")
            } catch (e: Exception) {
                binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion (update gagal)"
                showError("Update yt-dlp gagal (versi saat ini: $ytDlpVersion):\n${e.message}")
            } finally {
                binding.progressUpdate.visibility = View.GONE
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
            binding.tvCookiesStatus.text = "Cookies: belum dipasang"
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

        binding.btnClearHistory.setOnClickListener {
            HistoryStore.clear(this)
            refreshHistory()
            showInfo("Semua riwayat dihapus")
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
            if (DownloadService.state.value is DownloadState.Running) {
                showError("Tunggu unduhan aktif selesai atau batalkan dulu")
                return@setOnClickListener
            }
            val meta = currentMeta ?: return@setOnClickListener
            showQualitySheet(meta)
        }

        binding.btnCancelDownload.setOnClickListener {
            binding.btnCancelDownload.isEnabled = false
            binding.tvDownloadStatus.text = "Membatalkan..."
            DownloadService.cancel(this)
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

    private fun observeDownloadState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.state.collect { st ->
                    when (st) {
                        is DownloadState.Idle -> {
                            binding.cardDownload.visibility = View.GONE
                        }
                        is DownloadState.Running -> {
                            binding.cardDownload.visibility = View.VISIBLE
                            binding.btnCancelDownload.isEnabled = true
                            binding.tvDownloadTitle.text = "${st.label} • ${st.title}"
                            binding.progressDownload.isIndeterminate = st.indeterminate
                            if (!st.indeterminate) {
                                binding.progressDownload.progress = st.progress
                            }
                            binding.tvDownloadStatus.text = st.statusText
                        }
                        is DownloadState.Completed -> {
                            binding.cardDownload.visibility = View.VISIBLE
                            binding.btnCancelDownload.isEnabled = false
                            binding.tvDownloadTitle.text = "${st.label} • ${st.title}"
                            binding.progressDownload.isIndeterminate = false
                            binding.progressDownload.progress = 100
                            binding.tvDownloadStatus.text = "Selesai • Tersimpan di ${st.folderLabel}"
                            refreshHistory()
                            if (st.eventId != lastHandledEventId) {
                                lastHandledEventId = st.eventId
                                showInfo("Tersimpan di ${st.folderLabel}")
                            }
                        }
                        is DownloadState.Cancelled -> {
                            binding.cardDownload.visibility = View.VISIBLE
                            binding.btnCancelDownload.isEnabled = false
                            binding.tvDownloadTitle.text = "${st.label} • ${st.title}"
                            binding.progressDownload.isIndeterminate = false
                            binding.tvDownloadStatus.text = "Unduhan dibatalkan"
                            if (st.eventId != lastHandledEventId) {
                                lastHandledEventId = st.eventId
                                showInfo("Unduhan dibatalkan")
                            }
                        }
                        is DownloadState.Failed -> {
                            binding.cardDownload.visibility = View.VISIBLE
                            binding.btnCancelDownload.isEnabled = false
                            binding.tvDownloadTitle.text = "${st.label} • ${st.title}"
                            binding.progressDownload.isIndeterminate = false
                            binding.tvDownloadStatus.text = "Unduhan gagal"
                            if (st.eventId != lastHandledEventId) {
                                lastHandledEventId = st.eventId
                                showError(st.errorText)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        val extracted = YouTubeUrlParser.extract(sharedText)
        if (extracted != null && YouTubeUrlParser.isValidYouTubeUrl(extracted)) {
            binding.bottomNav.selectedItemId = R.id.nav_download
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

    private fun isUpdateHelpfulError(message: String): Boolean {
        return message.contains("Please sign in", ignoreCase = true) ||
            message.contains("Sign in to confirm", ignoreCase = true) ||
            message.contains("Precondition check failed", ignoreCase = true) ||
            message.contains("Requested format is not available", ignoreCase = true) ||
            message.contains("nsig extraction failed", ignoreCase = true)
    }

    private fun tryFetchWithProfiles(
        url: String,
        cookiesActive: Boolean
    ): Triple<VideoMeta, String?, String> {
        val ver = YoutubeDL.getInstance().version(applicationContext)
        if (!ver.isNullOrBlank()) ytDlpVersion = ver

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
                return Triple(videoMeta, args, label)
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
                    val cookiesActive = hasCookies()

                    if (DownloadService.state.value !is DownloadState.Running &&
                        EngineManager.needsAutoUpdate(applicationContext)
                    ) {
                        withContext(Dispatchers.Main) {
                            binding.tvEngineStatus.text = "Memperbarui yt-dlp otomatis..."
                        }
                        val autoRes = runCatching {
                            EngineManager.autoUpdateIfNeeded(applicationContext)
                        }.getOrNull()
                        if (autoRes != null) {
                            ytDlpVersion = autoRes.version
                        }
                    } else {
                        if (EngineManager.isUpdating) {
                            withContext(Dispatchers.Main) {
                                binding.tvEngineStatus.text = "Menunggu update yt-dlp selesai..."
                            }
                        }
                        EngineManager.awaitUpdateIfRunning()
                    }

                    try {
                        tryFetchWithProfiles(url, cookiesActive)
                    } catch (firstError: Exception) {
                        val msg = firstError.message.orEmpty()
                        val canAutoRetry = !shouldStopFallback(msg) &&
                            isUpdateHelpfulError(msg) &&
                            DownloadService.state.value !is DownloadState.Running &&
                            EngineManager.canRetryUpdateOnError(applicationContext)

                        if (!canAutoRetry) throw firstError

                        withContext(Dispatchers.Main) {
                            binding.tvEngineStatus.text = "Auto-update yt-dlp & ulang cek..."
                        }
                        val updateRes = runCatching {
                            EngineManager.autoUpdateIfNeeded(applicationContext, ignoreSchedule = true)
                        }.getOrNull()

                        if (updateRes != null) {
                            ytDlpVersion = updateRes.version
                            tryFetchWithProfiles(url, cookiesActive)
                        } else {
                            throw firstError
                        }
                    }
                }

                currentMeta = meta
                activeExtractorArgs = usedArgs
                activeClientLabel = usedLabel
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion • $activeClientLabel"
                binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"
                binding.tvVideoTitle.text = meta.title
                binding.tvChannel.text = meta.channel
                binding.tvDuration.text = YouTubeUrlParser.formatDuration(meta.durationSec)
                binding.ivThumbnail.load(meta.thumbnailUrl) {
                    crossfade(true)
                }
                binding.cardPreview.visibility = View.VISIBLE
            } catch (e: Exception) {
                binding.tvEngineStatus.text = "Engine siap • yt-dlp $ytDlpVersion"
                binding.tvSettingsVersion.text = "Versi aktif: $ytDlpVersion"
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
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!notifGranted && !askedNotifPermission) {
                askedNotifPermission = true
                pendingDownload = meta to option
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        dispatchDownload(meta, option)
    }

    private fun dispatchDownload(meta: VideoMeta, option: DownloadOption) {
        hideError()
        DownloadService.start(
            context = applicationContext,
            meta = meta,
            option = option,
            extractorArgs = activeExtractorArgs
        )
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

    companion object {
        private const val KEY_LAST_EVENT = "key_last_event"
        private const val KEY_SELECTED_TAB = "key_selected_tab"
        private const val KEY_ASKED_NOTIF = "key_asked_notif"
    }
}
