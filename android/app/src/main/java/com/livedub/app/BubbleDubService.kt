package com.livedub.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.service.notification.NotificationListenerService
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import androidx.core.app.NotificationCompat

class BubbleDubService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var historyManager: WatchHistoryManager
    private lateinit var audioMixer: AudioMixer
    private lateinit var dubEngine: DubSyncEngine

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var drawerOverlayView: View? = null
    private var drawerParams: WindowManager.LayoutParams? = null
    private var bubbleDrawerView: View? = null
    private var bubbleBarView: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var captionOverlayView: View? = null
    private var captionParams: WindowManager.LayoutParams? = null
    private var pasteOverlayView: View? = null
    private var tvBubbleCaption: TextView? = null
    private var tvBubbleStatus: TextView? = null
    private var btnBubbleStart: TextView? = null
    private var btnBubbleCc: TextView? = null
    private var btnBubbleDub: TextView? = null
    private var btnBubbleMore: TextView? = null
    private var layoutBubbleTrackSection: View? = null
    private var btnBubbleTrack: TextView? = null
    private var bubbleTrackDropdown: View? = null
    private var bubbleTrackDropdownList: LinearLayout? = null
    private var btnBubbleTargetEn: TextView? = null
    private var btnBubbleTargetSi: TextView? = null
    private var btnBubbleVoice: TextView? = null
    private var bubbleVoiceDropdown: View? = null
    private var bubbleVoiceDropdownList: LinearLayout? = null
    private var btnBubbleSizeS: TextView? = null
    private var btnBubbleSizeM: TextView? = null
    private var btnBubbleSizeL: TextView? = null
    private var btnBubbleSizeXl: TextView? = null
    private var btnBubblePasteUrl: TextView? = null
    private var boostButtons: List<Pair<Int, TextView>> = emptyList()
    private var drawerExpanded: Boolean = false
    private var availableTracks: List<SubtitleLanguage> = emptyList()
    private var selectedTrackCode: String? = null

    private var audioManager: AudioManager? = null
    private var duckFocusRequest: AudioFocusRequest? = null

    private var currentVideoId: String = ""
    private var currentVideoUrl: String = ""
    private var resolvedMediaKey: String = ""
    private var resolvingMediaKey: String = ""
    private var dubRequested: Boolean = false
    private var captionsEnabled: Boolean = true
    private var lastCaptionText: String = ""
    private var dubVoiceEnabled: Boolean = true
    private var lastHistorySaveMs: Long = 0L

    private var activeController: MediaController? = null
    private var lastPlaybackState: PlaybackState? = null
    private var lastMetadata: MediaMetadata? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            lastPlaybackState = state
            scheduleNextTick()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            lastMetadata = metadata
            maybeResolveAndStart()
        }

        override fun onSessionDestroyed() {
            detachController()
            if (isRunning && dubRequested) {
                handler.removeCallbacks(discoverControllerRunnable)
                handler.postDelayed(discoverControllerRunnable, 2000L)
            }
        }
    }

    private val discoverControllerRunnable = Runnable {
        if (!isRunning || !dubRequested) return@Runnable
        ensureControllerAttached()
    }

    private val playbackTickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning || !dubRequested) return
            val state = lastPlaybackState ?: return
            val isPlaying = state.state == PlaybackState.STATE_PLAYING
            val speed = state.playbackSpeed.let { if (it > 0f) it else 1.0f }
            val posSec = computePositionSec(state)

            if (currentVideoId.isNotBlank()) {
                dubEngine.onVideoTick(posSec, !isPlaying, speed)
                val now = System.currentTimeMillis()
                if (isPlaying && posSec >= 1.0 && now - lastHistorySaveMs >= 5000L) {
                    lastHistorySaveMs = now
                    val metaTitle = extractTitle(lastMetadata)
                    val title = if (metaTitle.isNotBlank()) metaTitle else "YouTube ($currentVideoId)"
                    historyManager.saveProgress(currentVideoId, currentVideoUrl, title, posSec.toLong())
                }
            }
            if (isPlaying) {
                handler.postDelayed(this, 400L)
            }
        }
    }

    private fun computePositionSec(state: PlaybackState?): Double {
        if (state == null) return 0.0
        val isPlaying = state.state == PlaybackState.STATE_PLAYING
        val speed = state.playbackSpeed.let { if (it > 0f) it else 1.0f }
        var posMs = state.position
        if (isPlaying && state.lastPositionUpdateTime > 0L) {
            val elapsed = (SystemClock.elapsedRealtime() - state.lastPositionUpdateTime)
                .coerceAtLeast(0L)
            posMs += (elapsed * speed).toLong()
        }
        return (posMs / 1000.0).coerceAtLeast(0.0)
    }

    private fun extractTitle(meta: MediaMetadata?): String {
        return meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
            .ifBlank { meta?.description?.title?.toString()?.trim().orEmpty() }
    }

    private fun ensureControllerAttached() {
        if (!DubNotificationListener.isNotificationAccessEnabled(this)) {
            if (currentVideoId.isBlank()) {
                tvBubbleStatus?.post { tvBubbleStatus?.text = "No Access" }
            }
            return
        }
        val fresh = DubNotificationListener.getYouTubeController(this)
        if (fresh == null) {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, DubNotificationListener::class.java)
                )
            } catch (_: Exception) {
            }
            if (currentVideoId.isBlank()) {
                tvBubbleStatus?.post { tvBubbleStatus?.text = "Play YT" }
            }
            if (isRunning && dubRequested) {
                handler.removeCallbacks(discoverControllerRunnable)
                handler.postDelayed(discoverControllerRunnable, 2000L)
            }
            return
        }
        if (activeController?.sessionToken != fresh.sessionToken) {
            detachController()
            activeController = fresh
            fresh.registerCallback(controllerCallback, handler)
        }
        lastPlaybackState = fresh.playbackState
        lastMetadata = fresh.metadata
        maybeResolveAndStart()
        scheduleNextTick()
        if (isRunning && dubRequested) {
            handler.removeCallbacks(discoverControllerRunnable)
            handler.postDelayed(discoverControllerRunnable, 2000L)
        }
    }

    private fun detachController() {
        activeController?.let { ctrl ->
            try {
                ctrl.unregisterCallback(controllerCallback)
            } catch (_: Exception) {
            }
        }
        activeController = null
        lastPlaybackState = null
        lastMetadata = null
    }

    private fun scheduleNextTick() {
        handler.removeCallbacks(playbackTickRunnable)
        if (!isRunning || !dubRequested) return
        val state = lastPlaybackState ?: return
        val posSec = computePositionSec(state)
        val isPlaying = state.state == PlaybackState.STATE_PLAYING
        val speed = state.playbackSpeed.let { if (it > 0f) it else 1.0f }
        if (currentVideoId.isNotBlank()) {
            dubEngine.onVideoTick(posSec, !isPlaying, speed)
        }
        if (isPlaying) {
            handler.postDelayed(playbackTickRunnable, 400L)
        }
    }

    private fun maybeResolveAndStart() {
        if (!isRunning || !dubRequested) return
        val meta = lastMetadata ?: run {
            if (currentVideoId.isBlank()) tvBubbleStatus?.post { tvBubbleStatus?.text = "Play YT" }
            return
        }
        val metaTitle = extractTitle(meta)
        if (metaTitle.isBlank()) {
            if (currentVideoId.isBlank()) tvBubbleStatus?.post { tvBubbleStatus?.text = "No Title" }
            return
        }
        val mediaId = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim().orEmpty()
        val metaChannel = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
            .ifBlank { meta.getString(MediaMetadata.METADATA_KEY_AUTHOR)?.trim().orEmpty() }
        val metaDurSec = ((meta.getLong(MediaMetadata.METADATA_KEY_DURATION)) / 1000.0)
            .coerceAtLeast(0.0)
        val posSec = computePositionSec(lastPlaybackState)

        val mediaKey = "$metaTitle|$metaChannel|${metaDurSec.toLong()}"
        if (mediaKey != resolvedMediaKey && mediaKey != resolvingMediaKey) {
            if (currentVideoId.isNotBlank() && resolvedMediaKey.isNotBlank()) {
                // Stop previous video immediately so old dubbing/subtitles never play over the new video
                dubEngine.stop()
                handleAudioFocusDuck(false)
                updateBubbleCaption("")
                lastCaptionText = ""
                currentVideoId = ""
                currentVideoUrl = ""
                selectedTrackCode = null
                availableTracks = emptyList()
                layoutBubbleTrackSection?.post { layoutBubbleTrackSection?.visibility = View.GONE }
            }
            val savedVid = historyManager.getResolvedVideo("$metaTitle|$metaChannel")
            if (YOUTUBE_ID_REGEX.matches(mediaId)) {
                resolvedMediaKey = mediaKey
                if (mediaId != currentVideoId) {
                    startOrSwitchVideo(mediaId, posSec)
                }
            } else if (!savedVid.isNullOrBlank() && YOUTUBE_ID_REGEX.matches(savedVid)) {
                resolvedMediaKey = mediaKey
                if (savedVid != currentVideoId) {
                    startOrSwitchVideo(savedVid, posSec)
                }
            } else {
                resolveVideoFromMetadata(mediaKey, metaTitle, metaChannel, metaDurSec, posSec)
            }
        }
    }

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private fun startOrSwitchVideo(videoId: String, startSec: Double) {
        if (!isRunning) return
        if (currentVideoId.isNotBlank() && currentVideoId != videoId) {
            dubEngine.stop()
        }
        currentVideoId = videoId
        currentVideoUrl = "https://www.youtube.com/watch?v=$videoId"
        val serverUrl = historyManager.getServerUrl(getString(R.string.default_server_url))
        val token = historyManager.getAuthToken()
        val voice = historyManager.getSelectedVoice()
        val targetLang = historyManager.getTargetLang()
        dubEngine.start(
            videoId = videoId,
            startSeconds = startSec,
            serverUrl = serverUrl,
            authToken = token,
            voice = voice,
            lang = selectedTrackCode,
            targetLang = targetLang
        )
    }

    private fun resolveVideoFromMetadata(
        mediaKey: String,
        title: String,
        channel: String,
        durationSec: Double,
        posSec: Double
    ) {
        resolvingMediaKey = mediaKey
        if (currentVideoId.isBlank()) {
            tvBubbleStatus?.post { tvBubbleStatus?.text = "Finding..." }
        }
        val serverUrl = historyManager.getServerUrl(getString(R.string.default_server_url)).trimEnd('/')
        val token = historyManager.getAuthToken()
        Thread {
            try {
                val qTitle = URLEncoder.encode(title, "UTF-8")
                val qChan = URLEncoder.encode(channel, "UTF-8")
                val url = "$serverUrl/api/resolve?title=$qTitle&channel=$qChan&duration=${durationSec.toInt()}"
                val reqBuilder = Request.Builder().url(url).get()
                if (token.isNotBlank()) {
                    reqBuilder.addHeader("X-Dub-Token", token)
                }
                var failStatus = "Not found"
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && body.isNotBlank()) {
                        val vid = JSONObject(body).optString("video_id", "").trim()
                        if (vid.isNotBlank()) {
                            handler.post {
                                if (!isRunning) return@post
                                resolvedMediaKey = mediaKey
                                resolvingMediaKey = ""
                                if (vid != currentVideoId) {
                                    startOrSwitchVideo(vid, posSec)
                                }
                            }
                            return@use
                        }
                    } else {
                        failStatus = "Err ${resp.code}"
                    }
                }
                handler.post {
                    if (resolvingMediaKey == mediaKey) {
                        resolvingMediaKey = ""
                    }
                    if (currentVideoId.isBlank()) {
                        tvBubbleStatus?.text = failStatus
                    }
                }
                return@Thread
            } catch (_: Exception) {
            }
            handler.post {
                if (resolvingMediaKey == mediaKey) {
                    resolvingMediaKey = ""
                }
                if (currentVideoId.isBlank()) {
                    tvBubbleStatus?.text = "No Server"
                }
            }
        }.start()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        historyManager = WatchHistoryManager(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        audioMixer = AudioMixer(
            onOriginalVolume = {},
            onSubtitleActive = { textEn, _ ->
                lastCaptionText = textEn.trim()
                updateBubbleCaption(lastCaptionText)
            },
            onDuckStateChanged = { duck -> handleAudioFocusDuck(duck) }
        ).apply {
            dubVolume = historyManager.getDubPercent() / 100f
            boostGainMb = historyManager.getBubbleBoostDb() * 100
            dubVoiceEnabled = true
        }

        dubEngine = DubSyncEngine(
            context = this,
            mixer = audioMixer,
            onStatus = { msg ->
                val shortMsg = when {
                    msg.contains("quota", ignoreCase = true) -> "Quota limit..."
                    msg.contains("loading dubbing", ignoreCase = true) -> "Wait, dubbing..."
                    msg.startsWith("Preparing") -> "Loading..."
                    msg.startsWith("Reconnecting") -> "Reconn..."
                    msg.contains("ready", ignoreCase = true) -> "LiveDub"
                    msg.startsWith("Error") -> "Error"
                    else -> "LiveDub"
                }
                tvBubbleStatus?.post { tvBubbleStatus?.text = shortMsg }
            },
            onLanguagesLoaded = { activeName, langs ->
                val usable = langs.filter { it.code != "audio" }
                availableTracks = usable
                handler.post {
                    if (usable.isNotEmpty()) {
                        layoutBubbleTrackSection?.visibility = View.VISIBLE
                        btnBubbleTrack?.text = "$activeName ▾"
                    } else {
                        layoutBubbleTrackSection?.visibility = View.GONE
                    }
                }
            }
        ).apply {
            syncOffsetSec = historyManager.getSyncOffsetSec()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBubble()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val videoId = intent.getStringExtra(EXTRA_VIDEO_ID) ?: ""
                val startSec = intent.getDoubleExtra(EXTRA_START_SECONDS, 0.0)
                if (!Settings.canDrawOverlays(this)) {
                    stopBubble()
                    return START_NOT_STICKY
                }
                currentVideoId = videoId
                currentVideoUrl = if (videoId.isNotBlank()) "https://www.youtube.com/watch?v=$videoId" else ""
                resolvedMediaKey = ""
                resolvingMediaKey = ""
                dubRequested = videoId.isNotBlank()
                isRunning = true

                startForegroundServiceNotification()
                showBubbleOverlay()
                updateStartButtonUi()

                if (videoId.isNotBlank()) {
                    startOrSwitchVideo(videoId, startSec)
                    ensureControllerAttached()
                } else {
                    tvBubbleStatus?.post { tvBubbleStatus?.text = "Ready" }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundServiceNotification() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "LiveDub Floating Bubble",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)

        val stopIntent = Intent(this, BubbleDubService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LiveDub Bubble Active")
            .setContentText("Syncing English dubbing over YouTube")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubbleOverlay() {
        if (overlayView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = LayoutInflater.from(this).inflate(R.layout.bubble_overlay, null)
        val dOverlay = LayoutInflater.from(this).inflate(R.layout.bubble_drawer_overlay, null)
        drawerOverlayView = dOverlay
        bubbleDrawerView = dOverlay.findViewById(R.id.bubbleDrawer)
        layoutBubbleTrackSection = dOverlay.findViewById(R.id.layoutBubbleTrackSection)
        btnBubbleTrack = dOverlay.findViewById(R.id.btnBubbleTrack)
        bubbleTrackDropdown = dOverlay.findViewById(R.id.bubbleTrackDropdown)
        bubbleTrackDropdownList = dOverlay.findViewById(R.id.bubbleTrackDropdownList)
        btnBubbleTargetEn = dOverlay.findViewById(R.id.btnBubbleTargetEn)
        btnBubbleTargetSi = dOverlay.findViewById(R.id.btnBubbleTargetSi)
        btnBubbleVoice = dOverlay.findViewById(R.id.btnBubbleVoice)
        bubbleVoiceDropdown = dOverlay.findViewById(R.id.bubbleVoiceDropdown)
        bubbleVoiceDropdownList = dOverlay.findViewById(R.id.bubbleVoiceDropdownList)
        btnBubbleSizeS = dOverlay.findViewById(R.id.btnBubbleSizeS)
        btnBubbleSizeM = dOverlay.findViewById(R.id.btnBubbleSizeM)
        btnBubbleSizeL = dOverlay.findViewById(R.id.btnBubbleSizeL)
        btnBubbleSizeXl = dOverlay.findViewById(R.id.btnBubbleSizeXl)
        btnBubblePasteUrl = dOverlay.findViewById(R.id.btnBubblePasteUrl)
        boostButtons = listOf(
            0 to dOverlay.findViewById(R.id.btnBubbleBoost0),
            2 to dOverlay.findViewById(R.id.btnBubbleBoost2),
            4 to dOverlay.findViewById(R.id.btnBubbleBoost4),
            6 to dOverlay.findViewById(R.id.btnBubbleBoost6),
            8 to dOverlay.findViewById(R.id.btnBubbleBoost8),
            10 to dOverlay.findViewById(R.id.btnBubbleBoost10),
            12 to dOverlay.findViewById(R.id.btnBubbleBoost12)
        )

        tvBubbleStatus = view.findViewById(R.id.tvBubbleStatus)
        btnBubbleStart = view.findViewById(R.id.btnBubbleStart)
        btnBubbleCc = view.findViewById(R.id.btnBubbleCc)
        btnBubbleDub = view.findViewById(R.id.btnBubbleDub)
        btnBubbleMore = view.findViewById(R.id.btnBubbleMore)

        val btnMinus = view.findViewById<TextView>(R.id.btnBubbleMinus)
        val btnPlus = view.findViewById<TextView>(R.id.btnBubblePlus)
        val btnStop = view.findViewById<TextView>(R.id.btnBubbleStop)
        val bubbleBar = view.findViewById<LinearLayout>(R.id.bubbleBar)
        bubbleBarView = bubbleBar

        btnBubbleStart?.setOnClickListener {
            if (dubRequested) {
                dubRequested = false
                handler.removeCallbacks(discoverControllerRunnable)
                handler.removeCallbacks(playbackTickRunnable)
                dubEngine.stop()
                handleAudioFocusDuck(false)
                updateBubbleCaption("")
                lastCaptionText = ""
                currentVideoId = ""
                currentVideoUrl = ""
                resolvedMediaKey = ""
                resolvingMediaKey = ""
                tvBubbleStatus?.text = "Paused"
                updateStartButtonUi()
            } else {
                dubRequested = true
                resolvedMediaKey = ""
                resolvingMediaKey = ""
                tvBubbleStatus?.text = "Finding..."
                updateStartButtonUi()
                ensureControllerAttached()
            }
        }
        btnMinus.setOnClickListener { nudgeSync(-0.5f) }
        btnPlus.setOnClickListener { nudgeSync(0.5f) }
        btnBubbleCc?.setOnClickListener {
            captionsEnabled = !captionsEnabled
            updateCcButtonUi()
            updateBubbleCaption(if (captionsEnabled) lastCaptionText else "")
        }
        btnBubbleDub?.setOnClickListener {
            dubVoiceEnabled = !dubVoiceEnabled
            audioMixer.updateDubVoiceEnabled(dubVoiceEnabled)
            updateDubButtonUi()
        }
        btnBubbleMore?.setOnClickListener {
            drawerExpanded = !drawerExpanded
            drawerOverlayView?.visibility = if (drawerExpanded) View.VISIBLE else View.GONE
            updateMoreButtonUi()
            if (drawerExpanded) {
                dOverlay.post { positionDrawerSmartly() }
            }
        }
        btnBubbleTrack?.setOnClickListener {
            if (availableTracks.isEmpty()) return@setOnClickListener
            val show = bubbleTrackDropdown?.visibility != View.VISIBLE
            bubbleVoiceDropdown?.visibility = View.GONE
            if (show) populateTrackDropdown()
            bubbleTrackDropdown?.visibility = if (show) View.VISIBLE else View.GONE
            dOverlay.post { positionDrawerSmartly() }
        }
        btnBubbleTargetEn?.setOnClickListener {
            historyManager.saveTargetLang("en")
            val curV = historyManager.getSelectedVoice()
            if (curV.startsWith("si-")) {
                historyManager.saveSelectedVoice(
                    if (curV.contains("Thilini")) "en-US-AvaNeural" else "en-US-AndrewNeural"
                )
            }
            bubbleVoiceDropdown?.visibility = View.GONE
            updateDrawerUi()
            restartActiveDubbingAtCurrentPos()
        }
        btnBubbleTargetSi?.setOnClickListener {
            historyManager.saveTargetLang("si")
            val curV = historyManager.getSelectedVoice()
            if (curV != "auto" && !curV.startsWith("si-")) {
                val isFemale = curV.contains("Ava") || curV.contains("Emma") ||
                    curV.contains("Jenny") || curV.contains("Sonia")
                historyManager.saveSelectedVoice(
                    if (isFemale) "si-LK-ThiliniNeural" else "si-LK-SameeraNeural"
                )
            }
            bubbleVoiceDropdown?.visibility = View.GONE
            updateDrawerUi()
            restartActiveDubbingAtCurrentPos()
        }
        btnBubbleVoice?.setOnClickListener {
            val show = bubbleVoiceDropdown?.visibility != View.VISIBLE
            bubbleTrackDropdown?.visibility = View.GONE
            if (show) populateVoiceDropdown()
            bubbleVoiceDropdown?.visibility = if (show) View.VISIBLE else View.GONE
            dOverlay.post { positionDrawerSmartly() }
        }
        btnBubbleSizeS?.setOnClickListener { setBubbleFontSize(13f) }
        btnBubbleSizeM?.setOnClickListener { setBubbleFontSize(15f) }
        btnBubbleSizeL?.setOnClickListener { setBubbleFontSize(18f) }
        btnBubbleSizeXl?.setOnClickListener { setBubbleFontSize(21f) }
        for ((db, btn) in boostButtons) {
            btn.setOnClickListener { setBubbleBoostDb(db) }
        }
        btnBubblePasteUrl?.setOnClickListener { pasteUrlFromClipboard() }
        btnStop.setOnClickListener { stopBubble() }

        val r = 12f * resources.displayMetrics.density
        val rPill = 15f * resources.displayMetrics.density
        dOverlay.findViewById<View>(R.id.layoutLangSegment)?.background = makePillBg(0x1EFFFFFF, 0x33FFFFFF, rPill)
        btnMinus.background = null
        btnPlus.background = null
        btnStop.background = null
        btnBubbleTrack?.background = makePillBg(0x26FFFFFF, 0x38FFFFFF, rPill)
        btnBubbleVoice?.background = makePillBg(0x26FFFFFF, 0x38FFFFFF, rPill)
        bubbleTrackDropdown?.background = makePillBg(0xE6151126.toInt(), 0x448B5CF6, r)
        bubbleVoiceDropdown?.background = makePillBg(0xE6151126.toInt(), 0x448B5CF6, r)
        updateStartButtonUi()
        updateCcButtonUi()
        updateDubButtonUi()
        updateMoreButtonUi()
        updateDrawerUi()

        tvBubbleStatus?.post {
            val tv = tvBubbleStatus ?: return@post
            val w = tv.paint.measureText(tv.text.toString()).coerceAtLeast(36f)
            tv.paint.shader = android.graphics.LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(0xFF38BDF8.toInt(), 0xFFA855F7.toInt(), 0xFFEC4899.toInt()),
                null,
                android.graphics.Shader.TileMode.CLAMP
            )
            tv.invalidate()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        bubbleParams = params
        applyBubbleOrientation(params, bubbleBar)

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        val dragOrTapListener = View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (realW, realH) = getRealScreenSize()
                        params.x = (initialX + dx.toInt()).coerceIn(0, (realW - view.width).coerceAtLeast(0))
                        params.y = (initialY + dy.toInt()).coerceIn(0, (realH - view.height).coerceAtLeast(0))
                        wm.updateViewLayout(view, params)
                        if (drawerExpanded) positionDrawerSmartly()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging && v != bubbleBar) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleBar.setOnTouchListener(dragOrTapListener)
        for (i in 0 until bubbleBar.childCount) {
            bubbleBar.getChildAt(i).setOnTouchListener(dragOrTapListener)
        }

        wm.addView(view, params)
        overlayView = view

        val dParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        dOverlay.visibility = View.GONE
        wm.addView(dOverlay, dParams)
        drawerParams = dParams

        val capView = LayoutInflater.from(this).inflate(R.layout.bubble_caption_overlay, null)
        val capText = capView.findViewById<TextView>(R.id.tvBubbleCaption)
        capText.textSize = historyManager.getSubtitleSizeSp()
        applyCaptionMaxWidth(capText)
        tvBubbleCaption = capText

        val cParams = WindowManager.LayoutParams(
            computeCaptionMaxWidth(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = defaultCaptionY()
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        var capInitX = 0
        var capInitY = 0
        var capTouchX = 0f
        var capTouchY = 0f
        capText.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    capInitX = cParams.x
                    capInitY = cParams.y
                    capTouchX = event.rawX
                    capTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    cParams.x = capInitX + (event.rawX - capTouchX).toInt()
                    cParams.y = (capInitY + (event.rawY - capTouchY).toInt()).coerceAtLeast(0)
                    wm.updateViewLayout(capView, cParams)
                    true
                }
                else -> false
            }
        }

        wm.addView(capView, cParams)
        captionOverlayView = capView
        captionParams = cParams
    }

    private fun computeCaptionMaxWidth(): Int {
        val (realW, _) = getRealScreenSize()
        val dp = resources.displayMetrics.density
        val sideMargin = (32 * dp).toInt()
        return (realW - sideMargin).coerceAtLeast((240 * dp).toInt())
    }

    private fun applyCaptionMaxWidth(capText: TextView) {
        val targetW = computeCaptionMaxWidth()
        capText.maxWidth = targetW
        captionParams?.width = targetW
    }

    private fun defaultCaptionY(): Int {
        val dm = resources.displayMetrics
        val density = dm.density
        val statusResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarH = if (statusResId > 0) resources.getDimensionPixelSize(statusResId) else (24 * density).toInt()
        return if (dm.heightPixels > dm.widthPixels) {
            // Portrait: inside the bottom edge of the 16:9 YouTube player
            statusBarH + (dm.widthPixels * 9 / 16) - (60 * density).toInt()
        } else {
            // Landscape: bottom area of the fullscreen video
            (dm.heightPixels - (84 * density).toInt()).coerceAtLeast(0)
        }
    }

    private fun makePillBg(fillColor: Int, strokeColor: Int, radiusPx: Float): android.graphics.drawable.GradientDrawable {
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke((1 * resources.displayMetrics.density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    private fun makeGradPillBg(
        startColor: Int,
        endColor: Int,
        strokeColor: Int,
        radiusPx: Float
    ): android.graphics.drawable.GradientDrawable {
        return android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(startColor, endColor)
        ).apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setStroke((1 * resources.displayMetrics.density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    private fun updateStartButtonUi() {
        btnBubbleStart?.post {
            if (dubRequested) {
                btnBubbleStart?.text = "Pause"
                btnBubbleStart?.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_bubble_pause, 0, 0)
                btnBubbleStart?.setTextColor(Color.parseColor("#F8FAFC"))
            } else {
                btnBubbleStart?.text = "Start"
                btnBubbleStart?.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_bubble_play, 0, 0)
                btnBubbleStart?.setTextColor(Color.parseColor("#10B981"))
            }
            btnBubbleStart?.background = null
        }
    }

    private fun updateCcButtonUi() {
        val r = 12f * resources.displayMetrics.density
        btnBubbleCc?.post {
            if (captionsEnabled) {
                btnBubbleCc?.setTextColor(Color.parseColor("#FFFFFF"))
                btnBubbleCc?.background = makeGradPillBg(0x6606B6D4, 0x66EC4899, 0xCC38BDF8.toInt(), r)
            } else {
                btnBubbleCc?.setTextColor(Color.parseColor("#94A3B8"))
                btnBubbleCc?.background = makePillBg(0x1AFFFFFF, 0x26FFFFFF, r)
            }
        }
    }

    private fun updateDubButtonUi() {
        val r = 12f * resources.displayMetrics.density
        btnBubbleDub?.post {
            if (dubVoiceEnabled) {
                btnBubbleDub?.setTextColor(Color.parseColor("#FFFFFF"))
                btnBubbleDub?.background = makeGradPillBg(0x6606B6D4, 0x66EC4899, 0xCC38BDF8.toInt(), r)
            } else {
                btnBubbleDub?.setTextColor(Color.parseColor("#94A3B8"))
                btnBubbleDub?.background = makePillBg(0x1AFFFFFF, 0x26FFFFFF, r)
            }
        }
    }

    private fun updateMoreButtonUi() {
        val r = 12f * resources.displayMetrics.density
        btnBubbleMore?.post {
            if (drawerExpanded) {
                btnBubbleMore?.setTextColor(Color.parseColor("#FFFFFF"))
                btnBubbleMore?.background = makeGradPillBg(0x558B5CF6, 0x55EC4899, 0xAA8B5CF6.toInt(), r)
            } else {
                btnBubbleMore?.setTextColor(Color.parseColor("#CBD5E1"))
                btnBubbleMore?.background = null
            }
        }
    }

    private fun updateDrawerUi() {
        val r = 13f * resources.displayMetrics.density
        val isSi = historyManager.getTargetLang() == "si"
        btnBubbleTargetEn?.apply {
            setTextColor(Color.parseColor(if (!isSi) "#FFFFFF" else "#94A3B8"))
            background = if (!isSi) makeGradPillBg(0xCC06B6D4.toInt(), 0xCCEC4899.toInt(), 0xFF38BDF8.toInt(), r) else null
        }
        btnBubbleTargetSi?.apply {
            setTextColor(Color.parseColor(if (isSi) "#FFFFFF" else "#94A3B8"))
            background = if (isSi) makeGradPillBg(0xCC06B6D4.toInt(), 0xCCEC4899.toInt(), 0xFFEC4899.toInt(), r) else null
        }
        val curVoiceId = historyManager.getSelectedVoice()
        val voiceName = DubSyncEngine.DEFAULT_VOICES.firstOrNull { it.id == curVoiceId }?.name ?: "Auto"
        btnBubbleVoice?.text = "$voiceName ▾"

        val sz = historyManager.getSubtitleSizeSp()
        val sizeButtons = listOf(
            btnBubbleSizeS to (sz <= 13.5f),
            btnBubbleSizeM to (sz in 13.6f..16.5f),
            btnBubbleSizeL to (sz in 16.6f..19.5f),
            btnBubbleSizeXl to (sz > 19.5f)
        )
        for ((btn, active) in sizeButtons) {
            btn?.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#94A3B8"))
            btn?.background = if (active) {
                makeGradPillBg(0x4406B6D4, 0x44EC4899, 0xCC38BDF8.toInt(), r)
            } else {
                makePillBg(0x1AFFFFFF, 0x2EFFFFFF, r)
            }
        }

        val curBoostDb = historyManager.getBubbleBoostDb()
        for ((db, btn) in boostButtons) {
            val active = db == curBoostDb
            btn.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#94A3B8"))
            btn.background = if (active) {
                makeGradPillBg(0x4406B6D4, 0x44EC4899, 0xCC38BDF8.toInt(), r)
            } else {
                makePillBg(0x1AFFFFFF, 0x2EFFFFFF, r)
            }
        }
        btnBubblePasteUrl?.background = makeGradPillBg(0x4406B6D4, 0x44EC4899, 0xCC38BDF8.toInt(), r)
    }

    private fun showOverlayAlert(msg: String) {
        handler.post {
            tvBubbleStatus?.text = msg
            updateBubbleCaption(msg)
            handler.postDelayed({
                if (lastCaptionText == msg) {
                    updateBubbleCaption("")
                }
            }, 2800L)
        }
    }

    private fun dismissPasteOverlay() {
        pasteOverlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        pasteOverlayView = null
    }

    private fun pasteUrlFromClipboard() {
        if (drawerExpanded) {
            drawerExpanded = false
            drawerOverlayView?.visibility = View.GONE
            updateMoreButtonUi()
            updateDrawerUi()
        }
        showPasteUrlOverlay()
    }

    private fun showPasteUrlOverlay() {
        dismissPasteOverlay()
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = makePillBg(0xF00B1020.toInt(), 0x8838BDF8.toInt(), 16f * density)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "Paste YouTube URL"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnClose = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFCBD5E1.toInt())
            textSize = 16f
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { dismissPasteOverlay() }
        }
        header.addView(titleTv)
        header.addView(btnClose)
        container.addView(header)

        val editUrl = android.widget.EditText(this).apply {
            hint = "https://youtu.be/..."
            setHintTextColor(0xFF94A3B8.toInt())
            setTextColor(Color.WHITE)
            textSize = 13f
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makePillBg(0x26FFFFFF, 0x44FFFFFF, 10f * density)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        container.addView(editUrl)

        val errorTv = TextView(this).apply {
            setTextColor(0xFFFCA5A5.toInt())
            textSize = 11.5f
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        container.addView(errorTv)

        fun tryReadClipboard(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val btnDoPaste = TextView(this).apply {
            text = "Paste"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = makePillBg(0x33FFFFFF, 0x55FFFFFF, 10f * density)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                val clip = tryReadClipboard()
                if (clip.isNotBlank()) {
                    editUrl.setText(clip)
                    editUrl.setSelection(clip.length)
                    errorTv.visibility = View.GONE
                } else {
                    errorTv.text = "Clipboard empty — long-press the box and tap Paste"
                    errorTv.visibility = View.VISIBLE
                }
            }
        }

        val btnLoad = TextView(this).apply {
            text = "Load"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = makeGradPillBg(0xAA06B6D4.toInt(), 0xAAEC4899.toInt(), 0xCC38BDF8.toInt(), 10f * density)
            setOnClickListener {
                val raw = editUrl.text?.toString()?.trim().orEmpty()
                val vid = WatchHistoryManager.extractVideoId(raw)
                if (vid.isNullOrBlank()) {
                    errorTv.text = if (raw.isBlank()) "Paste a YouTube link first" else "Not a valid YouTube URL"
                    errorTv.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val meta = activeController?.metadata
                if (meta != null) {
                    val metaTitle = meta.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
                    val metaChannel = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
                        .ifBlank { meta.getString(MediaMetadata.METADATA_KEY_AUTHOR)?.trim().orEmpty() }
                    val metaDurSec = (meta.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000.0).coerceAtLeast(0.0)
                    resolvedMediaKey = "$metaTitle|$metaChannel|${metaDurSec.toLong()}"
                    resolvingMediaKey = ""
                    if (metaTitle.isNotBlank()) {
                        historyManager.saveResolvedVideo("$metaTitle|$metaChannel", vid)
                    }
                }
                val posSec = computePositionSec(activeController?.playbackState ?: lastPlaybackState)
                dubRequested = true
                lastCaptionText = ""
                updateBubbleCaption("")
                tvBubbleStatus?.post { tvBubbleStatus?.text = "Wait, dubbing..." }
                dismissPasteOverlay()
                startOrSwitchVideo(vid, posSec)
                showOverlayAlert("Loaded pasted video!")
                updateStartButtonUi()
            }
        }

        btnRow.addView(btnDoPaste)
        btnRow.addView(btnLoad)
        container.addView(btnRow)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels - dp(32)).coerceAtMost(dp(380)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(90)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }

        // Auto-fill clipboard as soon as this focused overlay window receives focus
        container.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && editUrl.text.isNullOrBlank()) {
                val clip = tryReadClipboard()
                if (clip.isNotBlank()) {
                    editUrl.setText(clip)
                    editUrl.setSelection(clip.length)
                }
            }
        }

        try {
            wm.addView(container, params)
            pasteOverlayView = container
            editUrl.requestFocus()
        } catch (_: Exception) {
            showOverlayAlert("Could not open paste box")
        }
    }

    private fun setBubbleBoostDb(db: Int) {
        historyManager.saveBubbleBoostDb(db)
        audioMixer.updateBoostGainMb(db * 100)
        updateDrawerUi()
    }

    private fun setBubbleFontSize(sizeSp: Float) {
        historyManager.saveSubtitleSizeSp(sizeSp)
        tvBubbleCaption?.post { tvBubbleCaption?.textSize = sizeSp }
        updateDrawerUi()
    }

    private fun populateTrackDropdown() {
        val container = bubbleTrackDropdownList ?: return
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val r = 8f * dp
        for ((idx, track) in availableTracks.withIndex()) {
            val active = track.code == selectedTrackCode
            val tv = TextView(this).apply {
                text = if (track.generated) "${track.name} (Auto)" else track.name
                textSize = 11f
                setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#CBD5E1"))
                setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                if (active) {
                    background = makeGradPillBg(0x5506B6D4, 0x55EC4899, 0x9938BDF8.toInt(), r)
                }
                setOnClickListener {
                    selectedTrackCode = track.code
                    btnBubbleTrack?.text = "${track.name} ▾"
                    bubbleTrackDropdown?.visibility = View.GONE
                    restartActiveDubbingAtCurrentPos()
                }
            }
            container.addView(tv)
            if (idx < availableTracks.size - 1) {
                container.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1 * dp).toInt().coerceAtLeast(1)
                    )
                    setBackgroundColor(0x1FFFFFFF)
                })
            }
        }
    }

    private fun populateVoiceDropdown() {
        val container = bubbleVoiceDropdownList ?: return
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val r = 8f * dp
        val curId = historyManager.getSelectedVoice()
        val isSi = historyManager.getTargetLang() == "si"
        val voices = if (isSi) {
            DubSyncEngine.DEFAULT_VOICES.filter { it.id == "auto" || it.id == "auto_pair" || it.id.startsWith("si-") }
        } else {
            DubSyncEngine.DEFAULT_VOICES.filter { it.id == "auto" || it.id == "auto_pair" || it.id.startsWith("en-") }
        }
        for ((idx, voice) in voices.withIndex()) {
            val active = voice.id == curId
            val tv = TextView(this).apply {
                text = voice.name
                textSize = 11f
                setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#CBD5E1"))
                setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
                if (active) {
                    background = makeGradPillBg(0x5506B6D4, 0x55EC4899, 0x9938BDF8.toInt(), r)
                }
                setOnClickListener {
                    historyManager.saveSelectedVoice(voice.id)
                    bubbleVoiceDropdown?.visibility = View.GONE
                    updateDrawerUi()
                    restartActiveDubbingAtCurrentPos()
                }
            }
            container.addView(tv)
            if (idx < voices.size - 1) {
                container.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1 * dp).toInt().coerceAtLeast(1)
                    )
                    setBackgroundColor(0x1FFFFFFF)
                })
            }
        }
    }

    private fun restartActiveDubbingAtCurrentPos() {
        if (!dubRequested || currentVideoId.isBlank()) return
        val liveState = activeController?.playbackState ?: lastPlaybackState
        lastPlaybackState = liveState
        val posSec = computePositionSec(liveState)
        tvBubbleStatus?.post { tvBubbleStatus?.text = "Loading..." }
        startOrSwitchVideo(currentVideoId, posSec)
    }

    private fun positionDrawerSmartly() {
        val dView = drawerOverlayView ?: return
        val dParams = drawerParams ?: return
        val bView = overlayView ?: return
        val bParams = bubbleParams ?: return
        val (realW, realH) = getRealScreenSize()
        val dp = resources.displayMetrics.density
        val gap = (8 * dp).toInt()
        val margin = (8 * dp).toInt()

        val dW = if (dView.width > 0) dView.width else (256 * dp).toInt()
        val dH = if (dView.height > 0) dView.height else (180 * dp).toInt()
        val bW = bView.width
        val bH = bView.height
        val isLandscape = realW > realH

        if (isLandscape) {
            val spaceLeft = bParams.x - gap
            val spaceRight = realW - (bParams.x + bW) - gap
            dParams.x = if (spaceLeft >= dW || spaceLeft >= spaceRight) {
                (bParams.x - gap - dW).coerceAtLeast(margin)
            } else {
                (bParams.x + bW + gap).coerceAtMost((realW - dW - margin).coerceAtLeast(margin))
            }
            dParams.y = (bParams.y + (bH - dH) / 2).coerceIn(margin, (realH - dH - margin).coerceAtLeast(margin))
        } else {
            val spaceAbove = bParams.y - gap
            val spaceBelow = realH - (bParams.y + bH) - gap
            dParams.y = if (spaceAbove >= dH || spaceAbove >= spaceBelow) {
                (bParams.y - gap - dH).coerceAtLeast(margin)
            } else {
                (bParams.y + bH + gap).coerceAtMost((realH - dH - margin).coerceAtLeast(margin))
            }
            dParams.x = (bParams.x + (bW - dW) / 2).coerceIn(margin, (realW - dW - margin).coerceAtLeast(margin))
        }
        try {
            windowManager?.updateViewLayout(dView, dParams)
        } catch (_: Exception) {
        }
    }

    private fun clampOverlayToScreen() {
        val v = overlayView ?: return
        val p = bubbleParams ?: return
        val (realW, realH) = getRealScreenSize()
        p.x = p.x.coerceIn(0, (realW - v.width).coerceAtLeast(0))
        p.y = p.y.coerceIn(0, (realH - v.height).coerceAtLeast(0))
        try {
            windowManager?.updateViewLayout(v, p)
        } catch (_: Exception) {
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun applyBubbleOrientation(params: WindowManager.LayoutParams, bar: LinearLayout) {
        val dm = resources.displayMetrics
        val (realW, realH) = getRealScreenSize()
        val density = dm.density
        val isLandscape = realW > realH
        bar.orientation = if (isLandscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        val targetBarWidth = if (isLandscape) {
            WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            (realW * 0.90f).toInt()
        }
        params.width = targetBarWidth

        if (isLandscape) {
            bar.setPadding((6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt())
        } else {
            bar.setPadding((12 * density).toInt(), (7 * density).toInt(), (12 * density).toInt(), (7 * density).toInt())
        }

        val childCount = bar.childCount
        for (i in 0 until childCount) {
            val v = bar.getChildAt(i)
            if (v.tag == "div") {
                val dlp = v.layoutParams as? LinearLayout.LayoutParams ?: continue
                if (isLandscape) {
                    dlp.width = (28 * density).toInt()
                    dlp.height = (1 * density).toInt().coerceAtLeast(1)
                    dlp.weight = 0f
                    dlp.setMargins(0, (2 * density).toInt(), 0, (2 * density).toInt())
                } else {
                    dlp.width = (1 * density).toInt().coerceAtLeast(1)
                    dlp.height = (24 * density).toInt()
                    dlp.weight = 0f
                    dlp.setMargins((2 * density).toInt(), 0, (2 * density).toInt(), 0)
                }
                v.layoutParams = dlp
                continue
            }
            val child = v as? TextView ?: continue
            val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            if (isLandscape) {
                lp.width = (46 * density).toInt()
                lp.height = (38 * density).toInt()
                lp.weight = 0f
                lp.marginEnd = 0
                lp.bottomMargin = 0
                child.setPadding(0, (3 * density).toInt(), 0, (3 * density).toInt())
                child.textSize = if (child.id == R.id.btnBubbleStop) 13f else 9.5f
            } else {
                lp.width = 0
                lp.height = (38 * density).toInt()
                lp.weight = 1f
                lp.marginEnd = 0
                lp.bottomMargin = 0
                child.setPadding((2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt(), (4 * density).toInt())
                child.textSize = if (child.id == R.id.btnBubbleStop) 13f else 9.5f
            }
            child.layoutParams = lp
        }

        if (isLandscape) {
            // Compact vertical capsule on right edge; draggable to camera side or anywhere
            params.x = (realW - (62 * density).toInt()).coerceAtLeast(0)
            params.y = ((realH / 2) - (165 * density).toInt()).coerceAtLeast((8 * density).toInt())
        } else {
            params.x = ((realW - targetBarWidth) / 2).coerceAtLeast(0)
            params.y = (realH - (104 * density).toInt()).coerceAtLeast((16 * density).toInt())
        }
        overlayView?.post {
            clampOverlayToScreen()
            if (drawerExpanded) positionDrawerSmartly()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val bView = overlayView
        val bParams = bubbleParams
        val bBar = bubbleBarView
        if (bView != null && bParams != null && bBar != null) {
            applyBubbleOrientation(bParams, bBar)
            try {
                windowManager?.updateViewLayout(bView, bParams)
            } catch (_: Exception) {
            }
        }
        val capView = captionOverlayView ?: return
        val cParams = captionParams ?: return
        tvBubbleCaption?.let { applyCaptionMaxWidth(it) }
        cParams.x = 0
        cParams.y = defaultCaptionY()
        try {
            windowManager?.updateViewLayout(capView, cParams)
        } catch (_: Exception) {
        }
    }

    private fun nudgeSync(delta: Float) {
        val next = (dubEngine.syncOffsetSec + delta).coerceIn(-5.0f, 5.0f)
        dubEngine.syncOffsetSec = next
        historyManager.saveSyncOffsetSec(next)
        val sign = if (next > 0f) "+" else ""
        tvBubbleStatus?.text = String.format("%s%.1fs", sign, next)
    }

    private fun updateBubbleCaption(text: String) {
        val clean = text.trim()
        val show = captionsEnabled && clean.isNotEmpty()
        val sizeSp = historyManager.getSubtitleSizeSp()
        tvBubbleCaption?.post {
            val cap = tvBubbleCaption ?: return@post
            val wasGone = cap.visibility != View.VISIBLE
            val prevMaxW = cap.maxWidth
            applyCaptionMaxWidth(cap)
            cap.textSize = sizeSp
            cap.text = if (show) clean else ""
            val vis = if (show) View.VISIBLE else View.GONE
            cap.visibility = vis
            captionOverlayView?.visibility = vis
            if (show && (wasGone || cap.maxWidth != prevMaxW)) {
                cap.requestLayout()
                val capView = captionOverlayView
                val cParams = captionParams
                if (capView != null && cParams != null) {
                    try {
                        windowManager?.updateViewLayout(capView, cParams)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private val abandonDuckRunnable = Runnable {
        duckFocusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
    }

    private fun handleAudioFocusDuck(duck: Boolean) {
        val mgr = audioManager ?: return
        handler.removeCallbacks(abandonDuckRunnable)
        if (duck) {
            if (duckFocusRequest == null) {
                duckFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
            }
            duckFocusRequest?.let { mgr.requestAudioFocus(it) }
        } else {
            if (!isRunning || !dubRequested) {
                duckFocusRequest?.let { mgr.abandonAudioFocusRequest(it) }
            } else {
                handler.postDelayed(abandonDuckRunnable, 1500L)
            }
        }
    }

    private fun removeBubbleOverlay() {
        overlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        drawerOverlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        dismissPasteOverlay()
        captionOverlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        drawerOverlayView = null
        drawerParams = null
        bubbleDrawerView = null
        bubbleBarView = null
        bubbleParams = null
        captionOverlayView = null
        captionParams = null
        tvBubbleCaption = null
        tvBubbleStatus = null
        btnBubbleStart = null
        btnBubbleCc = null
        btnBubbleDub = null
        btnBubbleMore = null
        layoutBubbleTrackSection = null
        btnBubbleTrack = null
        bubbleTrackDropdown = null
        bubbleTrackDropdownList = null
        btnBubbleTargetEn = null
        btnBubbleTargetSi = null
        btnBubbleVoice = null
        bubbleVoiceDropdown = null
        bubbleVoiceDropdownList = null
        btnBubbleSizeS = null
        btnBubbleSizeM = null
        btnBubbleSizeL = null
        btnBubbleSizeXl = null
        btnBubblePasteUrl = null
        boostButtons = emptyList()
        drawerExpanded = false
    }

    private fun stopBubble() {
        isRunning = false
        dubRequested = false
        handler.removeCallbacks(discoverControllerRunnable)
        handler.removeCallbacks(playbackTickRunnable)
        detachController()
        dubEngine.stop()
        handleAudioFocusDuck(false)
        removeBubbleOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        dubRequested = false
        handler.removeCallbacks(discoverControllerRunnable)
        handler.removeCallbacks(playbackTickRunnable)
        detachController()
        dubEngine.stop()
        handleAudioFocusDuck(false)
        removeBubbleOverlay()
        super.onDestroy()
    }

    companion object {
        private val YOUTUBE_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        const val ACTION_START = "com.livedub.app.BUBBLE_START"
        const val ACTION_STOP = "com.livedub.app.BUBBLE_STOP"
        const val EXTRA_VIDEO_ID = "video_id"
        const val EXTRA_START_SECONDS = "start_seconds"

        private const val CHANNEL_ID = "livedub_bubble_channel"
        private const val NOTIFICATION_ID = 4301

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
