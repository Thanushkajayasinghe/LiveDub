package com.livedub.app

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Handles dubbed MP3 playback, speed matching (playbackRate + fit-to-window),
 * dubbed volume control, and smooth 150ms fade ducking on the original video.
 */
class AudioMixer(
    private val onOriginalVolume: (Float) -> Unit,
    private val onSubtitleActive: (String, String) -> Unit,
    private val onDuckStateChanged: ((Boolean) -> Unit)? = null
) {
    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var nextMediaPlayer: MediaPlayer? = null
    private var nextPreparedFile: File? = null
    private var isNextPreparedReady: Boolean = false
    private var fadeRunnable: Runnable? = null
    private var clearSubRunnable: Runnable? = null

    @Volatile var duckFraction: Float = 0.15f
    @Volatile var dubVolume: Float = 1.0f
    @Volatile var boostGainMb: Int = 800
    @Volatile var dubVoiceEnabled: Boolean = true
    private var currentVideoVol: Float = 1.0f
    private var isDucked: Boolean = false
    private var playSessionId: Int = 0

    fun updateDubVolume(fraction: Float) {
        dubVolume = fraction.coerceIn(0f, 1f)
        try {
            mediaPlayer?.setVolume(dubVolume, dubVolume)
        } catch (_: Exception) {
        }
    }

    fun updateDuckFraction(fraction: Float) {
        duckFraction = fraction.coerceIn(0f, 1f)
        if (isDucked) {
            fadeOriginalTo(duckFraction)
        }
    }

    fun updateBoostGainMb(gainMb: Int) {
        boostGainMb = gainMb.coerceIn(0, 1200)
        mediaPlayer?.let { mp ->
            try {
                applyLoudnessBoost(mp)
            } catch (_: Exception) {
            }
        }
    }

    fun updateDubVoiceEnabled(enabled: Boolean) {
        dubVoiceEnabled = enabled
        if (!enabled) {
            stopClip()
            fadeDuck(false)
        }
    }

    fun showSubtitleOnly(
        subtitleEn: String,
        subtitleSrc: String,
        maxWindowSec: Double,
        videoPlaybackRate: Float
    ) {
        clearSubRunnable?.let { handler.removeCallbacks(it) }
        onSubtitleActive(subtitleEn, subtitleSrc)
        val delayMs = ((maxWindowSec / videoPlaybackRate.coerceAtLeast(0.5f)) * 1000.0)
            .toLong().coerceIn(800L, 8000L)
        val r = Runnable { onSubtitleActive("", "") }
        clearSubRunnable = r
        handler.postDelayed(r, delayMs)
    }

    fun prePrepareClip(file: File) {
        if (!dubVoiceEnabled || !file.exists() || file.length() == 0L) return
        if (file.absolutePath == nextPreparedFile?.absolutePath) return
        releaseNextPlayer()
        nextPreparedFile = file
        isNextPreparedReady = false
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnPreparedListener {
                    if (nextPreparedFile?.absolutePath == file.absolutePath) {
                        isNextPreparedReady = true
                    } else {
                        it.release()
                    }
                }
                setOnErrorListener { _, _, _ ->
                    releaseNextPlayer()
                    true
                }
                prepareAsync()
            }
            nextMediaPlayer = mp
        } catch (_: Exception) {
            releaseNextPlayer()
        }
    }

    fun playClip(
        file: File,
        subtitleEn: String,
        subtitleSrc: String,
        maxWindowSec: Double,
        videoPlaybackRate: Float
    ) {
        clearSubRunnable?.let { handler.removeCallbacks(it) }
        onSubtitleActive(subtitleEn, subtitleSrc)

        if (!dubVoiceEnabled) {
            // Subtitles-only mode: keep original audio at 100%, clear subtitle after window
            fadeDuck(false)
            val delayMs = ((maxWindowSec / videoPlaybackRate.coerceAtLeast(0.5f)) * 1000.0)
                .toLong().coerceIn(800L, 8000L)
            val r = Runnable { onSubtitleActive("", "") }
            clearSubRunnable = r
            handler.postDelayed(r, delayMs)
            return
        }

        stopClip()
        val sessionId = ++playSessionId

        // Fast path: reuse already-prepared MediaPlayer for zero startup delay
        val preReady = nextMediaPlayer
        if (preReady != null && isNextPreparedReady &&
            nextPreparedFile?.absolutePath == file.absolutePath
        ) {
            nextMediaPlayer = null
            nextPreparedFile = null
            isNextPreparedReady = false
            mediaPlayer = preReady
            startPreparedPlayer(preReady, sessionId, subtitleEn, subtitleSrc, maxWindowSec, videoPlaybackRate)
            return
        }

        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnPreparedListener { player ->
                    startPreparedPlayer(player, sessionId, subtitleEn, subtitleSrc, maxWindowSec, videoPlaybackRate)
                }
                setOnErrorListener { _, _, _ ->
                    if (sessionId == playSessionId) {
                        fadeDuck(false)
                        onSubtitleActive("", "")
                        stopClip()
                    }
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            fadeDuck(false)
        }
    }

    private fun startPreparedPlayer(
        player: MediaPlayer,
        sessionId: Int,
        subtitleEn: String,
        subtitleSrc: String,
        maxWindowSec: Double,
        videoPlaybackRate: Float
    ) {
        if (sessionId != playSessionId) {
            try { player.release() } catch (_: Exception) {}
            return
        }
        try {
            player.setVolume(dubVolume, dubVolume)
            applyLoudnessBoost(player)
            val clipSec = (player.duration / 1000.0).coerceAtLeast(0.3)
            val effectiveWindow = (maxWindowSec / videoPlaybackRate.coerceAtLeast(0.5f))
                .coerceAtLeast(0.5)
            val fitFactor = if (clipSec > effectiveWindow) {
                (clipSec / effectiveWindow).toFloat().coerceIn(1.0f, 1.35f)
            } else 1.0f
            val finalSpeed = (videoPlaybackRate * fitFactor).coerceIn(0.5f, 2.5f)
            try {
                player.playbackParams = player.playbackParams.setSpeed(finalSpeed)
            } catch (_: Exception) {
            }
            player.setOnCompletionListener {
                if (sessionId == playSessionId) {
                    fadeDuck(false)
                    onSubtitleActive("", "")
                    stopClip()
                }
            }
            player.setOnErrorListener { _, _, _ ->
                if (sessionId == playSessionId) {
                    fadeDuck(false)
                    onSubtitleActive("", "")
                    stopClip()
                }
                true
            }
            fadeDuck(true)
            onSubtitleActive(subtitleEn, subtitleSrc)
            player.start()
        } catch (_: Exception) {
            fadeDuck(false)
            stopClip()
        }
    }

    private fun releaseNextPlayer() {
        nextMediaPlayer?.let { mp ->
            try { mp.release() } catch (_: Exception) {}
        }
        nextMediaPlayer = null
        nextPreparedFile = null
        isNextPreparedReady = false
    }

    fun pauseClip() {
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    fadeDuck(false)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun resumeClip() {
        mediaPlayer?.let { mp ->
            try {
                if (!mp.isPlaying) {
                    mp.start()
                    fadeDuck(true)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun applyLoudnessBoost(player: MediaPlayer) {
        releaseLoudnessEnhancer()
        if (dubVolume < 0.8f || boostGainMb <= 0) return
        try {
            loudnessEnhancer = LoudnessEnhancer(player.audioSessionId).apply {
                setTargetGain(boostGainMb)
                enabled = true
            }
        } catch (_: Exception) {
            releaseLoudnessEnhancer()
        }
    }

    private fun releaseLoudnessEnhancer() {
        loudnessEnhancer?.let { le ->
            try { le.release() } catch (_: Exception) {}
        }
        loudnessEnhancer = null
    }

    fun stopClip() {
        playSessionId++
        releaseLoudnessEnhancer()
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }
        mediaPlayer = null
    }

    fun resetAll() {
        clearSubRunnable?.let { handler.removeCallbacks(it) }
        stopClip()
        releaseNextPlayer()
        fadeDuck(false)
        onSubtitleActive("", "")
    }

    private fun fadeDuck(duck: Boolean) {
        if (isDucked == duck) return
        isDucked = duck
        onDuckStateChanged?.invoke(duck)
        fadeOriginalTo(if (duck) duckFraction else 1.0f)
    }

    private fun fadeOriginalTo(targetVol: Float) {
        fadeRunnable?.let { handler.removeCallbacks(it) }
        val startVol = currentVideoVol
        val steps = 3
        val stepDelayMs = 50L
        var step = 0

        val runnable = object : Runnable {
            override fun run() {
                step++
                val t = (step.toFloat() / steps).coerceIn(0f, 1f)
                currentVideoVol = startVol + (targetVol - startVol) * t
                onOriginalVolume(currentVideoVol)
                if (step < steps) {
                    handler.postDelayed(this, stepDelayMs)
                }
            }
        }
        fadeRunnable = runnable
        handler.post(runnable)
    }
}
