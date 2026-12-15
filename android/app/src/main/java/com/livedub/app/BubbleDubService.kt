package com.livedub.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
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
    private var bubbleBarView: LinearLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var captionOverlayView: View? = null
    private var captionParams: WindowManager.LayoutParams? = null
    private var tvBubbleCaption: TextView? = null
    private var tvBubbleStatus: TextView? = null
    private var btnBubbleStart: TextView? = null
    private var btnBubbleCc: TextView? = null
    private var btnBubbleDub: TextView? = null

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
        val fresh = DubNotificationListener.getYouTubeController(this)
        if (fresh == null) {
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
        val meta = lastMetadata ?: return
        val metaTitle = extractTitle(meta)
        if (metaTitle.isBlank()) return
        val mediaId = meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim().orEmpty()
        val metaChannel = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
            .ifBlank { meta.getString(MediaMetadata.METADATA_KEY_AUTHOR)?.trim().orEmpty() }
        val metaDurSec = ((meta.getLong(MediaMetadata.METADATA_KEY_DURATION)) / 1000.0)
            .coerceAtLeast(0.0)
        val posSec = computePositionSec(lastPlaybackState)

        val mediaKey = "$metaTitle|$metaChannel|${metaDurSec.toLong()}"
        if (mediaKey != resolvedMediaKey && mediaKey != resolvingMediaKey) {
            if (YOUTUBE_ID_REGEX.matches(mediaId)) {
                resolvedMediaKey = mediaKey
                if (mediaId != currentVideoId) {
                    startOrSwitchVideo(mediaId, posSec)
                }
            } else {
                resolveVideoFromMetadata(mediaKey, metaTitle, metaChannel, metaDurSec, posSec)
            }
        }
    }

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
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
        dubEngine.start(
            videoId = videoId,
            startSeconds = startSec,
            serverUrl = serverUrl,
            authToken = token,
            voice = voice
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
                    }
                }
            } catch (_: Exception) {
            }
            handler.post {
                if (resolvingMediaKey == mediaKey) {
                    resolvingMediaKey = ""
                }
                if (currentVideoId.isBlank()) {
                    tvBubbleStatus?.text = "Waiting..."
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
            dubVoiceEnabled = true
        }

        dubEngine = DubSyncEngine(
            context = this,
            mixer = audioMixer,
            onStatus = { msg ->
                val shortMsg = when {
                    msg.startsWith("Preparing") -> "Loading..."
                    msg.startsWith("Reconnecting") -> "Reconn..."
                    msg.contains("ready", ignoreCase = true) -> "LiveDub"
                    msg.startsWith("Error") -> "Error"
                    else -> "LiveDub"
                }
                tvBubbleStatus?.post { tvBubbleStatus?.text = shortMsg }
            },
            onLanguagesLoaded = { _, _ -> }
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
        tvBubbleStatus = view.findViewById(R.id.tvBubbleStatus)
        btnBubbleStart = view.findViewById(R.id.btnBubbleStart)
        btnBubbleCc = view.findViewById(R.id.btnBubbleCc)
        btnBubbleDub = view.findViewById(R.id.btnBubbleDub)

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
            btnBubbleCc?.setTextColor(
                if (captionsEnabled) Color.parseColor("#10B981") else Color.parseColor("#64748B")
            )
            updateBubbleCaption(if (captionsEnabled) lastCaptionText else "")
        }
        btnBubbleDub?.setOnClickListener {
            dubVoiceEnabled = !dubVoiceEnabled
            audioMixer.updateDubVoiceEnabled(dubVoiceEnabled)
            btnBubbleDub?.setTextColor(
                if (dubVoiceEnabled) Color.parseColor("#10B981") else Color.parseColor("#94A3B8")
            )
        }
        btnStop.setOnClickListener { stopBubble() }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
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
                        val dm = resources.displayMetrics
                        params.x = (initialX + dx.toInt()).coerceIn(0, (dm.widthPixels - view.width).coerceAtLeast(0))
                        params.y = (initialY + dy.toInt()).coerceIn(0, (dm.heightPixels - view.height).coerceAtLeast(0))
                        wm.updateViewLayout(view, params)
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

        val capView = LayoutInflater.from(this).inflate(R.layout.bubble_caption_overlay, null)
        val capText = capView.findViewById<TextView>(R.id.tvBubbleCaption)
        tvBubbleCaption = capText

        val cParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = defaultCaptionY()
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

    private fun defaultCaptionY(): Int {
        val dm = resources.displayMetrics
        val density = dm.density
        val statusResId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarH = if (statusResId > 0) resources.getDimensionPixelSize(statusResId) else (24 * density).toInt()
        return if (dm.heightPixels > dm.widthPixels) {
            // Portrait: bottom edge of the 16:9 YouTube player at the top of the screen
            statusBarH + (dm.widthPixels * 9 / 16) - (44 * density).toInt()
        } else {
            // Landscape: bottom area of the fullscreen video
            (dm.heightPixels - (84 * density).toInt()).coerceAtLeast(0)
        }
    }

    private fun updateStartButtonUi() {
        btnBubbleStart?.post {
            if (dubRequested) {
                btnBubbleStart?.text = "Pause"
                btnBubbleStart?.setTextColor(Color.parseColor("#F59E0B"))
            } else {
                btnBubbleStart?.text = "Start"
                btnBubbleStart?.setTextColor(Color.parseColor("#10B981"))
            }
        }
    }

    private fun applyBubbleOrientation(params: WindowManager.LayoutParams, bar: LinearLayout) {
        val dm = resources.displayMetrics
        val density = dm.density
        val isLandscape = dm.widthPixels > dm.heightPixels
        bar.orientation = if (isLandscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL

        val statusLp = tvBubbleStatus?.layoutParams as? LinearLayout.LayoutParams
        if (statusLp != null) {
            statusLp.marginEnd = if (isLandscape) 0 else (6 * density).toInt()
            statusLp.bottomMargin = if (isLandscape) (4 * density).toInt() else 0
            tvBubbleStatus?.layoutParams = statusLp
        }

        if (isLandscape) {
            // Right edge vertically centered in fullscreen; user can drag to left or anywhere
            params.x = (dm.widthPixels - (68 * density).toInt()).coerceAtLeast(0)
            params.y = ((dm.heightPixels / 2) - (115 * density).toInt()).coerceAtLeast((12 * density).toInt())
        } else {
            params.x = ((dm.widthPixels / 2) - (145 * density).toInt()).coerceAtLeast((8 * density).toInt())
            params.y = (dm.heightPixels - (96 * density).toInt()).coerceAtLeast((16 * density).toInt())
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
        tvBubbleCaption?.post {
            tvBubbleCaption?.text = clean
            val vis = if (show) View.VISIBLE else View.GONE
            tvBubbleCaption?.visibility = vis
            captionOverlayView?.visibility = vis
        }
    }

    private fun handleAudioFocusDuck(duck: Boolean) {
        val mgr = audioManager ?: return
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
            duckFocusRequest?.let { mgr.abandonAudioFocusRequest(it) }
        }
    }

    private fun removeBubbleOverlay() {
        overlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        captionOverlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        bubbleBarView = null
        bubbleParams = null
        captionOverlayView = null
        captionParams = null
        tvBubbleCaption = null
        tvBubbleStatus = null
        btnBubbleStart = null
        btnBubbleCc = null
        btnBubbleDub = null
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
