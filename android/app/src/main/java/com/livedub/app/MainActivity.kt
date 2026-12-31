package com.livedub.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.livedub.app.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var historyManager: WatchHistoryManager
    private lateinit var audioMixer: AudioMixer
    private lateinit var dubEngine: DubSyncEngine

    private val handler = Handler(Looper.getMainLooper())

    private var pendingSeekSeconds: Long = 0L
    private var pendingSeekVideoId: String? = null
    private var currentVideoId: String? = null
    private var currentVideoUrl: String = ""
    private var currentVideoThumbUrl: String = ""
    private var currentSourceUrl: String? = null
    private var lastCapturedVttText: String? = null
    private var lastCapturedVttLang: String = "auto"
    private var lastExternalVideoSrc: String = ""
    private var defaultUserAgent: String = ""
    private var currentVideoTitle: String = "YouTube"
    private var duckPercent: Int = 15
    private var dubPercent: Int = 100
    private var syncOffsetSec: Float = 0.0f
    private var subtitleSizeSp: Float = 15f
    private var dubVoiceEnabled: Boolean = true
    private var captionsEnabled: Boolean = true

    private var availableLanguages: List<SubtitleLanguage> = emptyList()
    private var selectedLangCode: String? = null

    private var customFullscreenView: View? = null
    private var isExternalAppFullscreen: Boolean = false
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var lastBackPressedMs: Long = 0L

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val thumbHttp = OkHttpClient()
    private val thumbCache = LruCache<String, Bitmap>(20)

    private val progressTracker = object : Runnable {
        override fun run() {
            saveCurrentPlayerProgress(onlyIfPlaying = true)
            handler.postDelayed(this, 5000L)
        }
    }

    private val syncTicker = object : Runnable {
        override fun run() {
            if (!dubEngine.isActiveDubbing) return
            val js = """
                (function() {
                    var v = document.querySelector('video');
                    if (!v) return null;
                    return JSON.stringify({
                        t: v.currentTime || 0,
                        p: !!v.paused,
                        r: v.playbackRate || 1.0,
                        ad: !!document.querySelector('.ad-showing')
                    });
                })();
            """.trimIndent()
            var nextDelayMs = 200L
            binding.webView.evaluateJavascript(js) { raw ->
                if (!dubEngine.isActiveDubbing) return@evaluateJavascript
                val unquoted = unquoteJsResult(raw)
                if (unquoted != null) {
                    try {
                        val obj = JSONObject(unquoted)
                        val t = obj.optDouble("t", -1.0)
                        val p = obj.optBoolean("p", true)
                        val r = obj.optDouble("r", 1.0).toFloat()
                        val ad = obj.optBoolean("ad", false)
                        if (p) {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            nextDelayMs = 1000L
                        } else {
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            nextDelayMs = 200L
                        }
                        if (t >= 0.0) {
                            dubEngine.onVideoTick(t, p || ad, r)
                        }
                    } catch (_: Exception) {
                    }
                }
                handler.removeCallbacks(this)
                if (dubEngine.isActiveDubbing) {
                    handler.postDelayed(this, nextDelayMs)
                }
            }
        }
    }

    private var pendingBubbleUrl: String? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingBubbleUrl?.let { url ->
            pendingBubbleUrl = null
            launchBubbleMode(url)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        historyManager = WatchHistoryManager(this)
        duckPercent = historyManager.getDuckPercent()
        dubPercent = historyManager.getDubPercent()
        syncOffsetSec = historyManager.getSyncOffsetSec()
        subtitleSizeSp = historyManager.getSubtitleSizeSp()

        audioMixer = AudioMixer(
            onOriginalVolume = { vol -> setPlayerVolume(vol) },
            onSubtitleActive = { textEn, textSrc -> updateOnVideoCaption(textEn, textSrc) }
        ).apply {
            duckFraction = duckPercent / 100f
            dubVolume = dubPercent / 100f
        }

        dubEngine = DubSyncEngine(
            context = this,
            mixer = audioMixer,
            onStatus = { msg ->
                binding.tvStatus.text = msg
                binding.progressPrep.visibility =
                    if (msg.startsWith("Preparing") || msg.startsWith("Reconnecting")) View.VISIBLE
                    else View.GONE
                updateDubButton()
            },
            onLanguagesLoaded = { langName, langs ->
                availableLanguages = langs
                binding.btnLang.isEnabled = langs.isNotEmpty()
                binding.btnLang.text = "Lang: $langName"
            }
        ).apply {
            this.syncOffsetSec = this@MainActivity.syncOffsetSec
        }

        setupWebView()
        setupControls()
        setupExternalControls()
        setupBackNavigation()

        val sharedUrl = extractSharedUrl(intent)
        if (sharedUrl != null) {
            handleIncomingShareUrl(sharedUrl)
        } else {
            showHomePage()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedUrl(intent)?.let { sharedUrl ->
            handleIncomingShareUrl(sharedUrl)
        }
    }

    override fun onResume() {
        super.onResume()
        applySplitScreenLayout(isInMultiWindowMode)
        handler.postDelayed(progressTracker, 5000L)
        if (dubEngine.isActiveDubbing) {
            handler.removeCallbacks(syncTicker)
            handler.post(syncTicker)
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        applySplitScreenLayout(isInMultiWindowMode)
    }

    override fun onPause() {
        saveCurrentPlayerProgress(onlyIfPlaying = false)
        handler.removeCallbacks(progressTracker)
        handler.removeCallbacks(syncTicker)
        audioMixer.pauseClip()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(syncTicker)
        handler.removeCallbacks(progressTracker)
        dubEngine.stop()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = binding.webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mediaPlaybackRequiresUserGesture = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        defaultUserAgent = settings.userAgentString
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)
        binding.webView.addJavascriptInterface(LiveDubWebBridge(), "LiveDubBridge")

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                val lower = url.lowercase()
                if (lower.contains("play.google.com/store") ||
                    lower.contains("apps.apple.com") ||
                    lower.contains("d.bilibili.com")
                ) {
                    return true
                }
                return !(lower.startsWith("http://") || lower.startsWith("https://"))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) {
                    binding.etUrl.setText(url)
                    if (WatchHistoryManager.isExternalVideoUrl(url)) {
                        currentSourceUrl = url
                        currentVideoUrl = url
                        injectExternalVideoBridgeJs()
                    } else {
                        injectCleanVideoPlayerJs()
                    }
                    applyPendingSeekIfReady(url)
                }
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customFullscreenView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customFullscreenView = view
                customViewCallback = callback
                binding.topBar.visibility = View.GONE
                binding.videoContainer.visibility = View.GONE
                binding.bottomCard.visibility = View.GONE
                binding.fullscreenContainer.addView(view, 0)
                binding.fullscreenContainer.visibility = View.VISIBLE
                val isExtFs = WatchHistoryManager.isExternalVideoUrl(currentVideoUrl)
                binding.layoutExternalFsControls.visibility = if (isExtFs) View.VISIBLE else View.GONE
                binding.layoutExternalFsControls.bringToFront()
                binding.tvVideoCaptionFs.bringToFront()
                setFullscreenSystemUi(true)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() {
                setFullscreenSystemUi(false)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                binding.fullscreenContainer.visibility = View.GONE
                binding.layoutExternalFsControls.visibility = View.GONE
                customFullscreenView?.let { binding.fullscreenContainer.removeView(it) }
                customFullscreenView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                binding.topBar.visibility = View.VISIBLE
                binding.videoContainer.visibility = View.VISIBLE
                binding.bottomCard.visibility = View.VISIBLE
            }
        }
    }

    private fun setupControls() {
        binding.seekDuckVol.progress = duckPercent
        binding.tvDuckLabel.text = "Orig: $duckPercent%"
        binding.seekDubVol.progress = dubPercent
        binding.tvDubLabel.text = "Dub: $dubPercent%"
        updateVoiceChip()
        updateDubVoiceChip()
        updateCcChip()
        updateSyncOffsetUi()
        updateSubtitleStyleUi()

        binding.btnPaste.setOnClickListener { pasteFromClipboardAndLoad() }
        binding.btnEmptyPaste.setOnClickListener { pasteFromClipboardAndLoad() }

        binding.btnGo.setOnClickListener {
            val raw = binding.etUrl.text.toString().trim()
            if (raw.isNotEmpty()) {
                val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw
                else "https://$raw"
                loadYouTubeUrl(url)
            }
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                binding.btnGo.performClick()
                true
            } else false
        }

        binding.btnClearUrl.setOnClickListener {
            binding.etUrl.setText("")
            binding.etUrl.requestFocus()
        }
        binding.etUrl.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                binding.btnClearUrl.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        binding.btnSiteYouTube.setOnClickListener { loadYouTubeUrl("https://m.youtube.com") }
        binding.btnSiteBilibili.setOnClickListener { loadYouTubeUrl("https://www.bilibili.com") }
        binding.btnSiteIgniteDrama.setOnClickListener { loadYouTubeUrl("https://www.ignitedrama.com") }

        binding.btnHome.setOnClickListener {
            saveCurrentPlayerProgress()
            stopDubbing()
            stopWebVideoPlayback()
            showHomePage()
        }
        binding.btnHistory.setOnClickListener { showHistoryPage() }
        binding.btnWishlist.setOnClickListener { showWishlistPage() }
        binding.btnVoice.setOnClickListener { showVoicePickerDialog() }
        binding.btnSettings.setOnClickListener { showSettingsPage() }
        binding.btnLang.setOnClickListener { showLanguagePickerDialog() }

        binding.tvBrandTitle.post {
            val w = binding.tvBrandTitle.paint.measureText(binding.tvBrandTitle.text.toString())
            if (w > 0f) {
                binding.tvBrandTitle.paint.shader = android.graphics.LinearGradient(
                    0f, 0f, w, 0f,
                    intArrayOf(0xFF38BDF8.toInt(), 0xFFA855F7.toInt(), 0xFFEC4899.toInt()),
                    null,
                    android.graphics.Shader.TileMode.CLAMP
                )
                binding.tvBrandTitle.invalidate()
            }
        }
        setActiveNavTab(binding.btnHome)
        makeCaptionDraggable(binding.tvVideoCaption)
        makeCaptionDraggable(binding.tvVideoCaptionFs)
        updateDubButton()
        updateDubVoiceChip()
        updateCcChip()

        binding.btnAddToWish.setOnClickListener {
            val vid = currentVideoId
            if (vid != null) {
                historyManager.addToWishlist(vid, currentVideoUrl, currentVideoTitle)
                Toast.makeText(this, "Added to Wishlist", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Open a video first", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnWishlistBack.setOnClickListener {
            binding.wishlistPage.visibility = View.GONE
            setActiveNavTab(binding.btnHome)
            updateDubButton()
            updateDubVoiceChip()
            updateCcChip()
        }
        binding.btnWishlistPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                val url = Regex("https?://\\S+").find(clipText)?.value ?: clipText
                binding.etWishlistUrl.setText(url)
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnWishlistAdd.setOnClickListener {
            val raw = binding.etWishlistUrl.text.toString().trim()
            val vid = WatchHistoryManager.extractVideoId(raw)
            if (vid != null) {
                val cleanUrl = "https://www.youtube.com/watch?v=$vid"
                historyManager.addToWishlist(vid, cleanUrl, "YouTube ($vid)")
                binding.etWishlistUrl.setText("")
                renderWishlistPageList()
                Toast.makeText(this, "Added to Wishlist", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Enter a valid YouTube URL", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnHistoryBack.setOnClickListener {
            binding.historyPage.visibility = View.GONE
            setActiveNavTab(binding.btnHome)
            updateDubButton()
            updateDubVoiceChip()
            updateCcChip()
        }
        binding.btnHistoryClear.setOnClickListener {
            for (item in historyManager.getHistory()) {
                historyManager.deleteVideo(item.videoId)
            }
            renderHistoryPageList()
            renderRecentHomeCards()
            Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
        }

        binding.btnSettingsBack.setOnClickListener {
            binding.settingsPage.visibility = View.GONE
            setActiveNavTab(binding.btnHome)
            updateDubButton()
            updateDubVoiceChip()
            updateCcChip()
        }
        updateTargetLangButtons()
        binding.btnTargetEn.setOnClickListener {
            historyManager.saveTargetLang("en")
            updateTargetLangButtons()
            Toast.makeText(this, "Dubbing language: English", Toast.LENGTH_SHORT).show()
        }
        binding.btnTargetSi.setOnClickListener {
            historyManager.saveTargetLang("si")
            updateTargetLangButtons()
            Toast.makeText(this, "Dubbing language: Sinhala (Spoken)", Toast.LENGTH_SHORT).show()
        }
        binding.cardEngineStatus.setOnClickListener { refreshEngineStatus() }
        binding.btnSaveSettings.setOnClickListener {
            historyManager.saveServerUrl(binding.etSettingsServerUrl.text.toString())
            historyManager.saveAuthToken(binding.etSettingsToken.text.toString())
            Toast.makeText(this, "Server settings saved", Toast.LENGTH_SHORT).show()
            binding.settingsPage.visibility = View.GONE
        }
        binding.btnSettingsClearCache.setOnClickListener {
            dubEngine.clearAllLocalCache()
            updateCacheSizeLabel()
            Toast.makeText(this, "Audio cache deleted", Toast.LENGTH_SHORT).show()
        }
        binding.btnSettingsClearHistory.setOnClickListener {
            for (item in historyManager.getHistory()) {
                historyManager.deleteVideo(item.videoId)
            }
            renderRecentHomeCards()
            Toast.makeText(this, "Watch history cleared", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleDubVoice.setOnClickListener {
            dubVoiceEnabled = !dubVoiceEnabled
            audioMixer.updateDubVoiceEnabled(dubVoiceEnabled)
            updateDubVoiceChip()
            if (dubEngine.isActiveDubbing) {
                binding.tvStatus.text = if (dubVoiceEnabled) "Dubbing Active" else "Subtitles Only"
            }
        }

        binding.btnToggleCc.setOnClickListener {
            captionsEnabled = !captionsEnabled
            updateCcChip()
            if (!captionsEnabled) {
                updateOnVideoCaption("", "")
            }
        }

        binding.btnSyncMinus.setOnClickListener { adjustSyncOffset(-0.5f) }
        binding.btnSyncReset.setOnClickListener {
            syncOffsetSec = 0.0f
            historyManager.saveSyncOffsetSec(0.0f)
            dubEngine.syncOffsetSec = 0.0f
            updateSyncOffsetUi()
        }
        binding.btnSyncPlus.setOnClickListener { adjustSyncOffset(0.5f) }

        binding.btnSubSize.setOnClickListener {
            subtitleSizeSp = when {
                subtitleSizeSp < 14f -> 15f
                subtitleSizeSp < 18f -> 19f
                else -> 12f
            }
            historyManager.saveSubtitleSizeSp(subtitleSizeSp)
            updateSubtitleStyleUi()
        }

        binding.btnMixer.setOnClickListener {
            binding.mixerPanel.visibility =
                if (binding.mixerPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        binding.seekDuckVol.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                duckPercent = progress
                binding.tvDuckLabel.text = "Orig: $duckPercent%"
                historyManager.saveDuckPercent(duckPercent)
                audioMixer.updateDuckFraction(duckPercent / 100f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekDubVol.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                dubPercent = progress
                binding.tvDubLabel.text = "Dub: $dubPercent%"
                historyManager.saveDubPercent(dubPercent)
                audioMixer.updateDubVolume(dubPercent / 100f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnToggleDub.setOnClickListener {
            if (dubEngine.isActiveDubbing) {
                stopDubbing()
            } else {
                startDubbingForCurrentVideo()
            }
        }

        binding.btnBubbleMode.setOnClickListener {
            val url = currentVideoUrl.ifBlank { binding.etUrl.text.toString().trim() }
            launchBubbleMode(url)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customFullscreenView != null) {
                    binding.webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (isExternalAppFullscreen) {
                    toggleExternalFullscreen()
                    return
                }
                if (binding.historyPage.visibility == View.VISIBLE) {
                    binding.historyPage.visibility = View.GONE
                    setActiveNavTab(binding.btnHome)
                    return
                }
                if (binding.wishlistPage.visibility == View.VISIBLE) {
                    binding.wishlistPage.visibility = View.GONE
                    setActiveNavTab(binding.btnHome)
                    return
                }
                if (binding.settingsPage.visibility == View.VISIBLE) {
                    binding.settingsPage.visibility = View.GONE
                    setActiveNavTab(binding.btnHome)
                    return
                }
                if (binding.emptyState.visibility != View.VISIBLE) {
                    saveCurrentPlayerProgress()
                    stopDubbing()
                    stopWebVideoPlayback()
                    showHomePage()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressedMs < 2000L) {
                    finish()
                } else {
                    lastBackPressedMs = now
                    Toast.makeText(
                        this@MainActivity,
                        "Press back again to exit LiveDub",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    private fun pasteFromClipboardAndLoad() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (!clipText.isNullOrEmpty()) {
            val url = Regex("https?://\\S+").find(clipText)?.value ?: clipText
            binding.etUrl.setText(url)
            Toast.makeText(this, "URL pasted — loading...", Toast.LENGTH_SHORT).show()
            loadYouTubeUrl(url)
        } else {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showHomePage() {
        binding.historyPage.visibility = View.GONE
        binding.wishlistPage.visibility = View.GONE
        binding.settingsPage.visibility = View.GONE
        setActiveNavTab(binding.btnHome)
        updateDubButton()
        updateDubVoiceChip()
        updateCcChip()
        renderRecentHomeCards()
        showEmptyState(true)
    }

    private fun showHistoryPage() {
        binding.wishlistPage.visibility = View.GONE
        binding.settingsPage.visibility = View.GONE
        setActiveNavTab(binding.btnHistory)
        renderHistoryPageList()
        binding.historyPage.visibility = View.VISIBLE
        binding.historyPage.bringToFront()
    }

    private fun showWishlistPage() {
        binding.historyPage.visibility = View.GONE
        binding.settingsPage.visibility = View.GONE
        setActiveNavTab(binding.btnWishlist)
        renderWishlistPageList()
        binding.wishlistPage.visibility = View.VISIBLE
        binding.wishlistPage.bringToFront()
    }

    private fun showSettingsPage() {
        binding.historyPage.visibility = View.GONE
        binding.wishlistPage.visibility = View.GONE
        setActiveNavTab(binding.btnSettings)
        binding.etSettingsServerUrl.setText(
            historyManager.getServerUrl(getString(R.string.default_server_url))
        )
        binding.etSettingsToken.setText(historyManager.getAuthToken())
        updateCacheSizeLabel()
        binding.settingsPage.visibility = View.VISIBLE
        refreshEngineStatus()
        binding.settingsPage.bringToFront()
    }

    private fun updateCacheSizeLabel() {
        val mb = dubEngine.getLocalCacheSizeBytes() / (1024.0 * 1024.0)
        binding.tvCacheSizeInfo.text = String.format("Local Audio Cache: %.2f MB", mb)
    }

    private fun renderRecentHomeCards() {
        val recent = historyManager.getHistory().take(2)
        binding.recentVideosContainer.removeAllViews()
        if (recent.isEmpty()) {
            binding.tvRecentHeader.visibility = View.GONE
            return
        }
        binding.tvRecentHeader.visibility = View.VISIBLE
        for (item in recent) {
            binding.recentVideosContainer.addView(
                buildVideoCard(
                    videoId = item.videoId,
                    title = item.title,
                    subtitle = "▶ Resume at ${WatchHistoryManager.formatDuration(item.positionSeconds)}",
                    thumbnailUrl = item.thumbnailUrl,
                    onOpen = {
                        loadYouTubeUrl(item.url, resumeFromSeconds = item.positionSeconds)
                    },
                    onDelete = null
                )
            )
        }
    }

    private fun renderHistoryPageList() {
        val items = historyManager.getHistory().take(10)
        binding.historyListContainer.removeAllViews()
        if (items.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No watched videos yet."
                setTextColor(getColor(R.color.text_secondary))
                textSize = 14f
                setPadding(16, 48, 16, 16)
            }
            binding.historyListContainer.addView(emptyTv)
            return
        }
        for (item in items) {
            binding.historyListContainer.addView(
                buildVideoCard(
                    videoId = item.videoId,
                    title = item.title,
                    subtitle = "▶ Resume at ${WatchHistoryManager.formatDuration(item.positionSeconds)}",
                    thumbnailUrl = item.thumbnailUrl,
                    onOpen = {
                        binding.historyPage.visibility = View.GONE
                        loadYouTubeUrl(item.url, resumeFromSeconds = item.positionSeconds)
                    },
                    onDelete = {
                        historyManager.deleteVideo(item.videoId)
                        renderHistoryPageList()
                        renderRecentHomeCards()
                    }
                )
            )
        }
    }

    private fun renderWishlistPageList() {
        val items = historyManager.getWishlist()
        binding.wishlistListContainer.removeAllViews()
        if (items.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Your wishlist is empty.\nPaste or share videos to watch later."
                setTextColor(getColor(R.color.text_secondary))
                textSize = 14f
                setPadding(16, 48, 16, 16)
            }
            binding.wishlistListContainer.addView(emptyTv)
            return
        }
        for (item in items) {
            binding.wishlistListContainer.addView(
                buildVideoCard(
                    videoId = item.videoId,
                    title = item.title,
                    subtitle = "Tap to watch",
                    onOpen = {
                        binding.wishlistPage.visibility = View.GONE
                        loadYouTubeUrl(item.url)
                    },
                    onDelete = {
                        historyManager.removeFromWishlist(item.videoId)
                        renderWishlistPageList()
                    }
                )
            )
        }
    }

    private fun buildVideoCard(
        videoId: String,
        title: String,
        subtitle: String,
        onOpen: () -> Unit,
        onDelete: (() -> Unit)?,
        thumbnailUrl: String = ""
    ): View {
        val dp = resources.displayMetrics.density
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_glass_pill)
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = (10 * dp).toInt()
            layoutParams = lp
            isClickable = true
            isFocusable = true
            setOnClickListener { onOpen() }
        }

        val thumbFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams((88 * dp).toInt(), (56 * dp).toInt())
            val gradRes = if (kotlin.math.abs(videoId.hashCode()) % 2 == 0) R.drawable.bg_thumb_grad_1 else R.drawable.bg_thumb_grad_2
            setBackgroundResource(gradRes)
            clipToOutline = true
        }
        val ivThumb = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val ivPlayBadge = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt()).apply {
                gravity = Gravity.CENTER
            }
            setImageResource(android.R.drawable.ic_media_play)
            setColorFilter(getColor(R.color.text_primary))
            setBackgroundResource(R.drawable.bg_glass_caption)
            setPadding((5 * dp).toInt(), (5 * dp).toInt(), (5 * dp).toInt(), (5 * dp).toInt())
        }
        thumbFrame.addView(ivThumb)
        thumbFrame.addView(ivPlayBadge)
        loadThumbnailAsync(videoId, ivThumb, thumbnailUrl)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12 * dp).toInt()
            }
        }
        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(getColor(R.color.text_primary))
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 2
        }
        val tvTime = TextView(this).apply {
            text = subtitle
            setTextColor(getColor(R.color.accent_green))
            textSize = 11f
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        val progressTrack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (3 * dp).toInt()
            ).apply {
                topMargin = (6 * dp).toInt()
            }
            setBackgroundColor(0x26FFFFFF)
        }
        val progressFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams((96 * dp).toInt(), FrameLayout.LayoutParams.MATCH_PARENT)
            setBackgroundColor(getColor(R.color.accent_cyan))
        }
        progressTrack.addView(progressFill)
        textCol.addView(tvTitle)
        textCol.addView(tvTime)
        if (subtitle.contains("Resume")) {
            textCol.addView(progressTrack)
        }

        card.addView(thumbFrame)
        card.addView(textCol)

        if (onDelete != null) {
            val btnDel = TextView(this).apply {
                text = "✕"
                setTextColor(getColor(R.color.accent_red))
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding((10 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener { onDelete() }
            }
            card.addView(btnDel)
        }
        return card
    }

    private fun loadThumbnailAsync(videoId: String, target: ImageView, customThumbUrl: String = "") {
        thumbCache.get(videoId)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        val url = when {
            customThumbUrl.isNotBlank() -> customThumbUrl
            videoId.length == 11 && !videoId.contains("_") -> "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
            else -> return
        }
        uiScope.launch(Dispatchers.IO) {
            val bmp = try {
                val reqBuilder = Request.Builder().url(url)
                if (url.contains("hdslb.com") || url.contains("bilibili")) {
                    reqBuilder.addHeader("Referer", "https://www.bilibili.com/")
                }
                thumbHttp.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else resp.body?.bytes()?.let { bytes ->
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                thumbCache.put(videoId, bmp)
                withContext(Dispatchers.Main) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun stopWebVideoPlayback() {
        binding.webView.evaluateJavascript(
            "try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();m.muted=true;});}catch(e){}",
            null
        )
        binding.webView.onPause()
        binding.webView.pauseTimers()
    }

    private fun showEmptyState(show: Boolean) {
        binding.emptyState.visibility = if (show) View.VISIBLE else View.GONE
        binding.webView.visibility = if (show) View.GONE else View.VISIBLE
        if (show) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        applySplitScreenLayout(isInMultiWindowMode)
    }

    private fun applySplitScreenLayout(inSplit: Boolean) {
        if (customFullscreenView != null) return
        val videoVisible = binding.emptyState.visibility != View.VISIBLE
        val hideBars = inSplit && videoVisible
        binding.topBar.visibility = if (hideBars) View.GONE else View.VISIBLE
        binding.bottomCard.visibility = if (hideBars) View.GONE else View.VISIBLE
    }

    private fun loadYouTubeUrl(rawUrl: String, resumeFromSeconds: Long? = null) {
        binding.webView.onResume()
        binding.webView.resumeTimers()
        val trimmed = rawUrl.trim()
        val ytId = WatchHistoryManager.extractVideoId(trimmed)
        if (ytId == null && WatchHistoryManager.isExternalVideoUrl(trimmed)) {
            stopDubbing()
            selectedLangCode = null
            availableLanguages = emptyList()
            binding.btnLang.isEnabled = false
            binding.btnLang.text = "Lang: Auto"

            val extId = WatchHistoryManager.makeExternalVideoId(trimmed)
            currentVideoId = extId
            currentVideoUrl = trimmed
            currentSourceUrl = trimmed
            lastCapturedVttText = null
            lastCapturedVttLang = "auto"
            lastExternalVideoSrc = ""
            currentVideoTitle = when {
                WatchHistoryManager.isIgniteDramaUrl(trimmed) -> "IgniteDrama"
                WatchHistoryManager.isBilibiliUrl(trimmed) -> "Bilibili"
                else -> "Web Video"
            }
            pendingSeekVideoId = null
            pendingSeekSeconds = 0L
            binding.tvResumeInfo.text = ""
            val isBili = WatchHistoryManager.isBilibiliUrl(trimmed)
            binding.webView.settings.userAgentString = if (isBili) {
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
            } else {
                defaultUserAgent
            }
            val loadUrl = if (isBili) {
                trimmed.replace("://m.bilibili.com/", "://www.bilibili.com/")
            } else {
                trimmed
            }
            currentVideoUrl = loadUrl
            currentSourceUrl = loadUrl
            binding.etUrl.setText(loadUrl)
            binding.historyPage.visibility = View.GONE
            binding.wishlistPage.visibility = View.GONE
            binding.settingsPage.visibility = View.GONE
            showEmptyState(false)
            updateExternalControlsVisibility(true)
            binding.webView.loadUrl(loadUrl)
            return
        }

        val videoId = ytId
        if (videoId == null) {
            Toast.makeText(this, "Enter a valid YouTube, Bilibili, or IgniteDrama URL", Toast.LENGTH_SHORT).show()
            return
        }

        currentSourceUrl = null
        updateExternalControlsVisibility(false)
        lastCapturedVttText = null
        lastCapturedVttLang = "auto"
        lastExternalVideoSrc = ""
        if (defaultUserAgent.isNotEmpty()) {
            binding.webView.settings.userAgentString = defaultUserAgent
        }

        stopDubbing()
        selectedLangCode = null
        availableLanguages = emptyList()
        binding.btnLang.isEnabled = false
        binding.btnLang.text = "Lang: Auto"

        val urlStart = WatchHistoryManager.extractStartSeconds(rawUrl)
        val savedStart = historyManager.getPositionForVideo(videoId)
        val targetSeconds = resumeFromSeconds
            ?: if (urlStart > 0L) urlStart else savedStart

        currentVideoId = videoId
        currentVideoUrl = "https://www.youtube.com/watch?v=$videoId"
        currentVideoTitle = "YouTube ($videoId)"
        pendingSeekVideoId = videoId
        pendingSeekSeconds = targetSeconds

        binding.tvResumeInfo.text = if (targetSeconds > 0L) {
            "Resume: ${WatchHistoryManager.formatDuration(targetSeconds)}"
        } else ""

        val watchUrl = if (targetSeconds > 0L) {
            "https://m.youtube.com/watch?v=$videoId&t=${targetSeconds}s"
        } else {
            "https://m.youtube.com/watch?v=$videoId"
        }
        binding.etUrl.setText(currentVideoUrl)
        binding.historyPage.visibility = View.GONE
        binding.wishlistPage.visibility = View.GONE
        binding.settingsPage.visibility = View.GONE
        showEmptyState(false)
        binding.webView.loadUrl(watchUrl)
    }

    private inner class LiveDubWebBridge {
        @JavascriptInterface
        fun onVttCaptured(lang: String, vttText: String) {
            if (vttText.isBlank() || !vttText.contains("-->")) return
            handler.post {
                val cleanLang = lang.ifBlank { "auto" }
                val isBetter = lastCapturedVttText.isNullOrBlank() ||
                    (cleanLang.lowercase().startsWith("en") && !lastCapturedVttLang.lowercase().startsWith("en"))
                if (isBetter) {
                    lastCapturedVttLang = cleanLang
                    lastCapturedVttText = vttText
                }
            }
        }

        @JavascriptInterface
        fun onVideoSrcChanged(src: String) {
            if (src.isBlank()) return
            handler.post {
                if (lastExternalVideoSrc.isNotBlank() && lastExternalVideoSrc != src) {
                    // New episode started inside IgniteDrama / Bilibili SPA player
                    val wasDubbing = dubEngine.isActiveDubbing
                    stopDubbing()
                    lastCapturedVttText = null
                    lastCapturedVttLang = "auto"
                    currentVideoId = WatchHistoryManager.makeExternalVideoId(src)
                    if (wasDubbing) {
                        handler.postDelayed({ startDubbingForCurrentVideo() }, 900L)
                    }
                }
                lastExternalVideoSrc = src
            }
        }

        @JavascriptInterface
        fun onMetaCaptured(title: String, thumbUrl: String) {
            handler.post {
                val cleanTitle = title.trim()
                if (cleanTitle.isNotBlank()) currentVideoTitle = cleanTitle
                var cleanThumb = thumbUrl.trim()
                if (cleanThumb.startsWith("//")) cleanThumb = "https:$cleanThumb"
                if (cleanThumb.startsWith("http")) {
                    currentVideoThumbUrl = cleanThumb
                }
            }
        }

        @JavascriptInterface
        fun onFullscreenChanged(enter: Boolean) {
            handler.post {
                if (customFullscreenView != null) return@post
                setFullscreenSystemUi(enter)
                requestedOrientation = if (enter) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    private fun injectExternalVideoBridgeJs() {
        val js = """
            (function() {
                if (window._ldExtInjected) return;
                window._ldExtInjected = true;

                function sendVtt(lang, txt) {
                    if (txt && txt.indexOf('-->') !== -1 && window.LiveDubBridge) {
                        window.LiveDubBridge.onVttCaptured(lang || 'auto', txt);
                    }
                }

                // Hook fetch for .vtt subtitles
                if (window.fetch) {
                    var origFetch = window.fetch;
                    window.fetch = function() {
                        var args = arguments;
                        var reqUrl = (typeof args[0] === 'string') ? args[0] : (args[0] && args[0].url) || '';
                        return origFetch.apply(this, args).then(function(resp) {
                            try {
                                if (reqUrl && /\.vtt(\?|$)/i.test(reqUrl)) {
                                    var lang = (reqUrl.match(/[\/_\-.](en|zh|zh-Hans|zh-CN|ja|ko|si)(?:[\/_\-.]|$)/i) || [])[1] || 'auto';
                                    resp.clone().text().then(function(t) { sendVtt(lang, t); }).catch(function(){});
                                }
                            } catch(e) {}
                            return resp;
                        });
                    };
                }

                // Hook XMLHttpRequest for .vtt subtitles
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(m, u) {
                    this._ldUrl = u || '';
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    var xhr = this;
                    xhr.addEventListener('load', function() {
                        try {
                            if (xhr._ldUrl && /\.vtt(\?|$)/i.test(xhr._ldUrl) && typeof xhr.responseText === 'string') {
                                var lang = (xhr._ldUrl.match(/[\/_\-.](en|zh|zh-Hans|zh-CN|ja|ko|si)(?:[\/_\-.]|$)/i) || [])[1] || 'auto';
                                sendVtt(lang, xhr.responseText);
                            }
                        } catch(e) {}
                    });
                    return origSend.apply(this, arguments);
                };

                function sendMeta() {
                    try {
                        var og = document.querySelector('meta[property="og:image"]') || document.querySelector('meta[name="twitter:image"]');
                        var v = document.querySelector('video');
                        var thumb = (og && og.content) || (v && v.poster) || '';
                        var t = (document.title || '').replace(/\s*-\s*bilibili.*$/i, '').trim();
                        if (window.LiveDubBridge && window.LiveDubBridge.onMetaCaptured && (t || thumb)) {
                            window.LiveDubBridge.onMetaCaptured(t, thumb);
                        }
                    } catch(e) {}
                }
                sendMeta();
                setTimeout(sendMeta, 2500);

                // Poll <video> src, <track> elements, and Bilibili CSS fullscreen state
                var lastSrc = '';
                var lastFs = false;
                var fetchedTracks = {};
                function reportFs(on) {
                    if (on !== lastFs) {
                        lastFs = on;
                        if (window.LiveDubBridge && window.LiveDubBridge.onFullscreenChanged) {
                            window.LiveDubBridge.onFullscreenChanged(on);
                        }
                    }
                }
                document.addEventListener('fullscreenchange', function() {
                    reportFs(!!document.fullscreenElement);
                });
                document.addEventListener('webkitfullscreenchange', function() {
                    reportFs(!!document.webkitFullscreenElement);
                });
                setInterval(function() {
                    try {
                        var biliFs = !!document.querySelector('.bpx-player-container[data-screen="full"], .bpx-player-container[data-screen="web"], .bpx-state-entered');
                        if (biliFs || document.fullscreenElement) {
                            reportFs(true);
                        } else if (lastFs) {
                            reportFs(false);
                        }
                        var v = document.querySelector('video');
                        if (!v) return;
                        var s = v.currentSrc || v.src || '';
                        if (s && s !== lastSrc) {
                            lastSrc = s;
                            if (window.LiveDubBridge) window.LiveDubBridge.onVideoSrcChanged(s);
                        }
                        var tracks = v.querySelectorAll('track[src]');
                        for (var i = 0; i < tracks.length; i++) {
                            var tr = tracks[i];
                            var tsrc = tr.src;
                            if (tsrc && !fetchedTracks[tsrc]) {
                                fetchedTracks[tsrc] = true;
                                (function(url, lang) {
                                    fetch(url).then(function(r) { return r.text(); })
                                        .then(function(t) { sendVtt(lang, t); }).catch(function(){});
                                })(tsrc, tr.srclang || tr.label || 'auto');
                            }
                        }
                    } catch(e) {}
                }, 1500);
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeCaptionDraggable(captionView: View) {
        var startRawX = 0f
        var startRawY = 0f
        var initTransX = 0f
        var initTransY = 0f
        captionView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    initTransX = v.translationX
                    initTransY = v.translationY
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    v.translationX = initTransX + (event.rawX - startRawX)
                    v.translationY = initTransY + (event.rawY - startRawY)
                    true
                }
                else -> false
            }
        }
    }

    private fun injectCleanVideoPlayerJs() {
        val js = """
            (function() {
                if (!document.getElementById('ld-clean-style')) {
                    var st = document.createElement('style');
                    st.id = 'ld-clean-style';
                    st.textContent = 'ytm-mobile-topbar-renderer, ytm-related-chips-cloud-renderer, ytm-item-section-renderer, ytm-comments-entry-point-header-renderer, ytm-watch-next-secondary-results-renderer, .related-chips-slot-wrapper { display: none !important; }';
                    document.head.appendChild(st);
                }
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    private fun applyPendingSeekIfReady(currentUrl: String) {
        val targetId = pendingSeekVideoId ?: return
        val targetSec = pendingSeekSeconds
        if (targetSec <= 0L) return
        val currentId = WatchHistoryManager.extractVideoId(currentUrl)
        if (currentId != targetId) return

        val delays = longArrayOf(800L, 2000L, 4000L)
        for (delay in delays) {
            handler.postDelayed({
                if (pendingSeekVideoId != targetId || pendingSeekSeconds <= 0L) return@postDelayed
                val js = """
                    (function() {
                        var v = document.querySelector('video');
                        if (v && v.readyState >= 1) {
                            if (Math.abs(v.currentTime - $targetSec) > 5) {
                                v.currentTime = $targetSec;
                            }
                            return 'seeked';
                        }
                        return 'waiting';
                    })();
                """.trimIndent()
                binding.webView.evaluateJavascript(js) { res ->
                    if (res?.contains("seeked") == true) {
                        pendingSeekSeconds = 0L
                    }
                }
            }, delay)
        }
    }

    private fun startDubbingForCurrentVideo() {
        val videoId = currentVideoId
        if (videoId == null) {
            Toast.makeText(this, "Open or paste a YouTube, Bilibili, or IgniteDrama URL first", Toast.LENGTH_SHORT).show()
            return
        }

        val js = """
            (function() {
                var v = document.querySelector('video');
                return v ? (v.currentTime || 0) : 0;
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js) { raw ->
            val currentSec = raw?.trim()?.toDoubleOrNull() ?: 0.0

            val serverUrl = historyManager.getServerUrl(getString(R.string.default_server_url))
            val token = historyManager.getAuthToken()
            val voice = historyManager.getSelectedVoice()
            val targetLang = historyManager.getTargetLang()

            dubEngine.start(
                videoId = videoId,
                startSeconds = currentSec,
                serverUrl = serverUrl,
                authToken = token,
                voice = voice,
                lang = selectedLangCode,
                targetLang = targetLang,
                sourceUrl = currentSourceUrl,
                vttText = lastCapturedVttText,
                vttLang = lastCapturedVttLang
            )
            updateDubButton()
            handler.removeCallbacks(syncTicker)
            handler.post(syncTicker)
        }
    }

    private fun updateTargetLangButtons() {
        val isSi = historyManager.getTargetLang() == "si"
        val blue = ContextCompat.getColorStateList(this, R.color.accent_blue)
        val dim = android.content.res.ColorStateList.valueOf(0x26FFFFFF)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        val secondary = ContextCompat.getColor(this, R.color.text_secondary)
        binding.btnTargetEn.backgroundTintList = if (!isSi) blue else dim
        binding.btnTargetEn.setTextColor(if (!isSi) primary else secondary)
        binding.btnTargetSi.backgroundTintList = if (isSi) blue else dim
        binding.btnTargetSi.setTextColor(if (isSi) primary else secondary)
    }

    private fun stopDubbing() {
        handler.removeCallbacks(syncTicker)
        dubEngine.stop()
        setPlayerVolume(1.0f)
        updateOnVideoCaption("", "")
        binding.progressPrep.visibility = View.GONE
        binding.tvStatus.text = "Ready to dub"
        updateDubButton()
    }

    private fun setActiveNavTab(active: View) {
        val tabs = listOf(binding.btnHome, binding.btnHistory, binding.btnWishlist, binding.btnSettings)
        for (tab in tabs) {
            if (tab == active) {
                tab.setBackgroundResource(R.drawable.bg_nav_tab_active)
                tab.setTextColor(getColor(R.color.text_primary))
            } else {
                tab.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                tab.setTextColor(getColor(R.color.text_secondary))
            }
        }
    }

    private fun updateDubButton() {
        binding.btnToggleDub.backgroundTintList = null
        if (dubEngine.isActiveDubbing) {
            binding.btnToggleDub.text = "Stop Dubbing"
            binding.btnToggleDub.setBackgroundResource(R.drawable.bg_grad_stop)
        } else {
            binding.btnToggleDub.text = "Start Dubbing"
            binding.btnToggleDub.setBackgroundResource(R.drawable.bg_grad_start)
        }
    }

    private fun updateVoiceChip() {
        val currentId = historyManager.getSelectedVoice()
        val match = DubSyncEngine.DEFAULT_VOICES.firstOrNull { it.id == currentId }
        binding.btnVoice.text = match?.name ?: "Voice"
    }

    private fun updateDubVoiceChip() {
        if (dubVoiceEnabled) {
            binding.btnToggleDubVoice.text = "Dub: ON"
            binding.btnToggleDubVoice.setTextColor(getColor(R.color.text_primary))
            binding.btnToggleDubVoice.backgroundTintList =
                ColorStateList.valueOf(getColor(R.color.accent_green))
        } else {
            binding.btnToggleDubVoice.text = "Dub: OFF"
            binding.btnToggleDubVoice.setTextColor(getColor(R.color.text_secondary))
            binding.btnToggleDubVoice.backgroundTintList =
                ColorStateList.valueOf(0x26FFFFFF)
        }
    }

    private fun updateCcChip() {
        if (captionsEnabled) {
            binding.btnToggleCc.text = "CC: ON"
            binding.btnToggleCc.setTextColor(getColor(R.color.text_primary))
            binding.btnToggleCc.backgroundTintList =
                ColorStateList.valueOf(getColor(R.color.accent_cyan))
        } else {
            binding.btnToggleCc.text = "CC: OFF"
            binding.btnToggleCc.setTextColor(getColor(R.color.text_secondary))
            binding.btnToggleCc.backgroundTintList =
                ColorStateList.valueOf(0x26FFFFFF)
        }
    }

    private fun adjustSyncOffset(delta: Float) {
        syncOffsetSec = (syncOffsetSec + delta).coerceIn(-5.0f, 5.0f)
        historyManager.saveSyncOffsetSec(syncOffsetSec)
        dubEngine.syncOffsetSec = syncOffsetSec
        updateSyncOffsetUi()
    }

    private fun updateSyncOffsetUi() {
        val sign = if (syncOffsetSec > 0f) "+" else ""
        binding.tvSyncOffset.text = String.format("Sync: %s%.1fs", sign, syncOffsetSec)
    }

    private fun updateSubtitleStyleUi() {
        binding.tvVideoCaption.textSize = subtitleSizeSp
        binding.tvVideoCaptionFs.textSize = subtitleSizeSp + 1f
        val sizeLabel = when {
            subtitleSizeSp < 14f -> "S"
            subtitleSizeSp < 18f -> "M"
            else -> "L"
        }
        binding.btnSubSize.text = "Size: $sizeLabel"
    }

    private fun updateOnVideoCaption(textEn: String, @Suppress("UNUSED_PARAMETER") textSrc: String) {
        val display = textEn.trim()
        val show = captionsEnabled && display.isNotEmpty()
        val isFs = customFullscreenView != null
        binding.tvVideoCaption.text = display
        binding.tvVideoCaption.visibility = if (show && !isFs) View.VISIBLE else View.GONE
        binding.tvVideoCaptionFs.text = display
        binding.tvVideoCaptionFs.visibility = if (show && isFs) View.VISIBLE else View.GONE
    }

    private fun setFullscreenSystemUi(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, binding.fullscreenContainer)
        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setPlayerVolume(vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        val js = """
            (function() {
                var v = document.querySelector('video');
                if (v) { v.volume = $clamped; }
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    private fun saveCurrentPlayerProgress(onlyIfPlaying: Boolean = false) {
        val videoId = currentVideoId ?: return
        val js = """
            (function() {
                if (window.__ldState) return window.__ldState();
                var v = document.querySelector('video');
                if (!v) return null;
                return JSON.stringify({
                    t: v.currentTime || 0,
                    p: !!v.paused,
                    r: v.playbackRate || 1.0,
                    title: document.title || 'YouTube'
                });
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js) { raw ->
            val unquoted = unquoteJsResult(raw) ?: return@evaluateJavascript
            try {
                val obj = JSONObject(unquoted)
                val paused = obj.optBoolean("p", false)
                if (onlyIfPlaying && paused) return@evaluateJavascript
                val sec = obj.optDouble("t", -1.0).toLong()
                val rawTitle = obj.optString("title", "").replace(" - YouTube", "").trim()
                val title = rawTitle.ifBlank { currentVideoTitle }
                currentVideoTitle = title
                if (sec > 0L) {
                    historyManager.saveProgress(videoId, currentVideoUrl, title, sec, currentVideoThumbUrl)
                    binding.tvResumeInfo.text =
                        "Saved: ${WatchHistoryManager.formatDuration(sec)}"
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun showVoicePickerDialog() {
        val serverUrl = historyManager.getServerUrl(getString(R.string.default_server_url))
        val token = historyManager.getAuthToken()
        dubEngine.fetchVoices(serverUrl, token) { voices ->
            val currentId = historyManager.getSelectedVoice()
            val labels = voices.map { v ->
                val mark = if (v.id == currentId) "✓ " else ""
                "$mark${v.name}"
            }.toTypedArray()

            AlertDialog.Builder(this)
                .setTitle("Select Dubbing Voice")
                .setItems(labels) { _, which ->
                    val chosen = voices[which]
                    historyManager.saveSelectedVoice(chosen.id)
                    updateVoiceChip()
                    Toast.makeText(this, "Voice: ${chosen.name}", Toast.LENGTH_SHORT).show()
                    if (dubEngine.isActiveDubbing) {
                        startDubbingForCurrentVideo()
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showLanguagePickerDialog() {
        if (availableLanguages.isEmpty()) return
        val labels = availableLanguages.map { lang ->
            val tag = if (lang.generated) " (Auto)" else ""
            "${lang.name} [${lang.code}]$tag"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Subtitle Source Language")
            .setItems(labels) { _, which ->
                val chosen = availableLanguages[which]
                selectedLangCode = chosen.code
                if (dubEngine.isActiveDubbing) {
                    startDubbingForCurrentVideo()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun handleIncomingShareUrl(sharedUrl: String) {
        val options = arrayOf(
            "Play in LiveDub (Exact Sync & 15% Vol)",
            "Floating Bubble over YouTube (Low Battery)"
        )
        AlertDialog.Builder(this)
            .setTitle("Choose Dubbing Mode")
            .setItems(options) { _, which ->
                if (which == 0) {
                    loadYouTubeUrl(sharedUrl)
                } else {
                    launchBubbleMode(sharedUrl)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchBubbleMode(rawUrl: String) {
        val videoId = WatchHistoryManager.extractVideoId(rawUrl) ?: ""
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Grant 'Display over other apps' for the floating bubble",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (!DubNotificationListener.isNotificationAccessEnabled(this)) {
            Toast.makeText(
                this,
                "Enable 'LiveDub Media Sync' in Notification Access so the bubble syncs with YouTube",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingBubbleUrl = rawUrl
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        stopDubbing()
        val startSec = if (videoId.isNotEmpty()) {
            val urlStart = WatchHistoryManager.extractStartSeconds(rawUrl)
            val savedStart = historyManager.getPositionForVideo(videoId)
            if (urlStart > 0L) urlStart else savedStart
        } else {
            0L
        }

        val serviceIntent = Intent(this, BubbleDubService::class.java).apply {
            action = BubbleDubService.ACTION_START
            putExtra(BubbleDubService.EXTRA_VIDEO_ID, videoId)
            putExtra(BubbleDubService.EXTRA_START_SECONDS, startSec.toDouble())
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        moveTaskToBack(true)
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        val regex = Regex("https?://\\S+")
        return regex.find(text)?.value?.trimEnd('.', ',', ')', ']', '"', '\'')
    }

    private fun setupExternalControls() {
        binding.btnExtBack10.setOnClickListener { seekExternalVideoBy(-10.0) }
        binding.btnExtBack5.setOnClickListener { seekExternalVideoBy(-5.0) }
        binding.btnExtFwd10.setOnClickListener { seekExternalVideoBy(10.0) }
        binding.btnExtFullscreen.setOnClickListener { toggleExternalFullscreen() }

        binding.btnExtFsBack10.setOnClickListener { seekExternalVideoBy(-10.0) }
        binding.btnExtFsBack5.setOnClickListener { seekExternalVideoBy(-5.0) }
        binding.btnExtFsFwd10.setOnClickListener { seekExternalVideoBy(10.0) }
        binding.btnExtFsExit.setOnClickListener { toggleExternalFullscreen() }

        makeBarDraggable(
            binding.layoutExternalControls,
            binding.btnExtBack10,
            binding.btnExtBack5,
            binding.btnExtFwd10,
            binding.btnExtFullscreen
        )
        makeBarDraggable(
            binding.layoutExternalFsControls,
            binding.btnExtFsBack10,
            binding.btnExtFsBack5,
            binding.btnExtFsFwd10,
            binding.btnExtFsExit
        )

        // Double-tap on non-YouTube player: left=-10s, center=fullscreen, right=+10s
        val doubleTapDetector = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    if (!WatchHistoryManager.isExternalVideoUrl(currentVideoUrl)) return false
                    val w = binding.webView.width.coerceAtLeast(1)
                    val ratio = e.x / w.toFloat()
                    when {
                        ratio < 0.35f -> seekExternalVideoBy(-10.0)
                        ratio > 0.65f -> seekExternalVideoBy(10.0)
                        else -> toggleExternalFullscreen()
                    }
                    return false
                }
            }
        )
        binding.webView.setOnTouchListener { _, event ->
            if (WatchHistoryManager.isExternalVideoUrl(currentVideoUrl)) {
                doubleTapDetector.onTouchEvent(event)
            }
            false
        }
    }

    private fun makeBarDraggable(bar: View, vararg touchTargets: View) {
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startTx = 0f
        var startTy = 0f
        var dragging = false
        val listener = View.OnTouchListener { _, event ->
            val parent = bar.parent as? View ?: return@OnTouchListener false
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTx = bar.translationX
                    startTy = bar.translationY
                    dragging = false
                    false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxLeft = -bar.left.toFloat()
                        val maxRight = (parent.width - bar.right).toFloat().coerceAtLeast(maxLeft)
                        val maxTop = -bar.top.toFloat()
                        val maxBottom = (parent.height - bar.bottom).toFloat().coerceAtLeast(maxTop)
                        bar.translationX = (startTx + dx).coerceIn(maxLeft, maxRight)
                        bar.translationY = (startTy + dy).coerceIn(maxTop, maxBottom)
                        true
                    } else {
                        false
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        dragging = false
                        true
                    } else {
                        false
                    }
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    false
                }
                else -> false
            }
        }
        bar.setOnTouchListener(listener)
        touchTargets.forEach { it.setOnTouchListener(listener) }
    }

    private fun updateExternalControlsVisibility(isExternal: Boolean) {
        if (!isExternal && isExternalAppFullscreen) {
            setExternalAppFullscreen(false)
        }
        binding.layoutExternalControls.visibility = if (isExternal) View.VISIBLE else View.GONE
        if (!isExternal) {
            binding.layoutExternalFsControls.visibility = View.GONE
        }
    }

    private fun seekExternalVideoBy(deltaSec: Double) {
        val js = """
            (function() {
              var vids = document.querySelectorAll('video');
              var v = null;
              for (var i = 0; i < vids.length; i++) {
                if (vids[i].readyState >= 1 || !isNaN(vids[i].duration)) { v = vids[i]; break; }
              }
              if (!v && vids.length > 0) v = vids[0];
              if (!v) return false;
              var maxT = isFinite(v.duration) && v.duration > 0 ? v.duration : 1e9;
              v.currentTime = Math.max(0, Math.min(maxT, (v.currentTime || 0) + ($deltaSec)));
              return true;
            })();
        """.trimIndent()
        binding.webView.evaluateJavascript(js, null)
    }

    private fun setExternalAppFullscreen(enable: Boolean) {
        isExternalAppFullscreen = enable
        val lp = binding.videoContainer.layoutParams as? android.view.ViewGroup.MarginLayoutParams
        val d = resources.displayMetrics.density
        if (enable) {
            binding.topBar.visibility = View.GONE
            binding.bottomCard.visibility = View.GONE
            lp?.setMargins(0, 0, 0, 0)
            binding.videoContainer.layoutParams = lp
            binding.btnExtFullscreen.text = "✕"
            binding.btnExtFullscreen.setTextColor(0xFFFCA5A5.toInt())
            setFullscreenSystemUi(true)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            // Break out of any parent transform/overflow/z-index stacking context (e.g. Bilibili)
            val enterJs = """
                (function() {
                  var old = document.getElementById('ld-app-fs-style');
                  if (old) old.remove();
                  var st = document.createElement('style');
                  st.id = 'ld-app-fs-style';
                  st.textContent = [
                    'html, body { background: #000 !important; overflow: hidden !important; margin: 0 !important; padding: 0 !important; }',
                    '.ld-fs-ancestor { position: static !important; transform: none !important; filter: none !important; perspective: none !important; contain: none !important; overflow: visible !important; z-index: auto !important; }',
                    '.ld-fs-hide { display: none !important; }',
                    '.ld-fs-video { position: fixed !important; top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important; width: 100vw !important; height: 100vh !important; max-width: 100vw !important; max-height: 100vh !important; object-fit: contain !important; background: #000 !important; z-index: 2147483647 !important; margin: 0 !important; padding: 0 !important; }'
                  ].join('\n');
                  document.head.appendChild(st);
                  var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                  var v = vids.find(function(x){ return !x.paused && x.readyState >= 1; })
                       || vids.find(function(x){ return x.readyState >= 1 && x.clientWidth > 100; })
                       || vids[0];
                  if (!v) return;
                  v.classList.add('ld-fs-video');
                  var el = v.parentElement;
                  while (el && el !== document.documentElement) {
                    el.classList.add('ld-fs-ancestor');
                    el = el.parentElement;
                  }
                  var hideSel = 'header, #biliMainHeader, .bili-header, .international-header, .bpx-player-control-wrap, .bpx-player-sending-bar, .right-container, .playlist-container, .recommend-list-v1, .comment, footer, nav';
                  document.querySelectorAll(hideSel).forEach(function(n) {
                    if (!n.contains(v)) n.classList.add('ld-fs-hide');
                  });
                })();
            """.trimIndent()
            binding.webView.evaluateJavascript(enterJs, null)
        } else {
            binding.topBar.visibility = View.VISIBLE
            binding.bottomCard.visibility = View.VISIBLE
            val mh = (10 * d).toInt()
            lp?.setMargins(mh, 0, mh, mh)
            binding.videoContainer.layoutParams = lp
            binding.btnExtFullscreen.text = "⛶"
            binding.btnExtFullscreen.setTextColor(0xFFFFFFFF.toInt())
            setFullscreenSystemUi(false)
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            val exitJs = """
                (function() {
                  var st = document.getElementById('ld-app-fs-style');
                  if (st) st.remove();
                  document.querySelectorAll('.ld-fs-video').forEach(function(x){ x.classList.remove('ld-fs-video'); });
                  document.querySelectorAll('.ld-fs-ancestor').forEach(function(x){ x.classList.remove('ld-fs-ancestor'); });
                  document.querySelectorAll('.ld-fs-hide').forEach(function(x){ x.classList.remove('ld-fs-hide'); });
                })();
            """.trimIndent()
            binding.webView.evaluateJavascript(exitJs, null)
        }
    }

    private fun toggleExternalFullscreen() {
        if (customFullscreenView != null) {
            binding.webView.webChromeClient?.onHideCustomView()
            return
        }
        setExternalAppFullscreen(!isExternalAppFullscreen)
    }

    private fun refreshEngineStatus() {
        val baseUrl = historyManager.getServerUrl(getString(R.string.default_server_url)).trimEnd('/')
        val token = historyManager.getAuthToken()
        binding.tvEngineStatus.text = "Checking server..."
        kotlin.concurrent.thread {
            try {
                val url = java.net.URL("$baseUrl/api/status")
                val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    if (token.isNotEmpty()) setRequestProperty("X-Dub-Token", token)
                }
                val code = conn.responseCode
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().readText()
                } else {
                    conn.disconnect()
                    runOnUiThread { binding.tvEngineStatus.text = "Server returned HTTP $code" }
                    return@thread
                }
                conn.disconnect()
                val obj = org.json.JSONObject(body)
                val engine = obj.optString("active_engine", "Unknown")
                val keys = obj.optInt("gemini_keys", 0)
                val cd = if (obj.optBoolean("gemini_in_cooldown", false)) " (cooldown)" else ""
                val wh = if (obj.optBoolean("whisper_enabled", false)) {
                    val m = obj.optString("whisper_model", "small")
                    val st = if (obj.optBoolean("whisper_loaded", false)) "loaded"
                        else if (obj.optBoolean("whisper_failed", false)) "unavailable"
                        else "standby"
                    "$m ($st)"
                } else "off"
                val onnx = if (obj.optBoolean("onnx_loaded", false)) "loaded"
                    else if (obj.optBoolean("onnx_cached", false)) "cached"
                    else "pending"
                val cookies = if (obj.optBoolean("cookies_present", false)) "OK" else "not set"
                val text = "Active: $engine\nGemini keys: $keys$cd • Whisper: $wh\nONNX gender: $onnx • Cookies: $cookies"
                runOnUiThread { binding.tvEngineStatus.text = text }
            } catch (e: Exception) {
                runOnUiThread { binding.tvEngineStatus.text = "Unreachable: ${e.message ?: "error"}" }
            }
        }
    }

    private fun unquoteJsResult(raw: String?): String? {
        if (raw == null || raw == "null" || raw == "\"null\"") return null
        return if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            raw.substring(1, raw.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        } else raw
    }
}
