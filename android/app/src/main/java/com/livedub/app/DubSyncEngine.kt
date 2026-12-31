package com.livedub.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class DubCue(
    val index: Int,
    val start: Double,
    val duration: Double,
    val textSrc: String,
    val textEn: String,
    val audioUrl: String
)

class HttpFatalException(message: String) : RuntimeException(message)

data class SubtitleLanguage(
    val code: String,
    val name: String,
    val generated: Boolean
)

data class VoiceOption(
    val id: String,
    val name: String,
    val gender: String
)

/**
 * Preparation + Master-Clock Synchronization Engine.
 * - Pre-fetches cues and downloads MP3s ahead of playback
 * - Guards against seek/restart races with sessionGeneration
 * - Compensates for polling/Audio start latency (120ms * playbackRate)
 * - Cleans up old cached MP3s (>10 min behind) for 10+ hour movies
 */
class DubSyncEngine(
    private val context: Context,
    private val mixer: AudioMixer,
    private val onStatus: (String) -> Unit,
    private val onLanguagesLoaded: (String, List<SubtitleLanguage>) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val cueMap = ConcurrentHashMap<Int, DubCue>()
    private val downloadingSet = ConcurrentHashMap.newKeySet<Int>()
    private val triggeredCueIds = ConcurrentHashMap.newKeySet<Int>()
    private val shownSubIds = ConcurrentHashMap.newKeySet<Int>()
    private val sessionGeneration = AtomicInteger(0)

    private var fetchJob: Job? = null
    private var seekJob: Job? = null
    @Volatile private var activeSeekCall: Call? = null

    @Volatile var isActiveDubbing: Boolean = false
        private set
    @Volatile var syncOffsetSec: Float = 0.0f

    private var currentVideoId: String = ""
    private var currentSourceUrl: String? = null
    private var currentVttText: String? = null
    private var currentVttLang: String? = null
    private var currentServerUrl: String = ""
    private var currentToken: String = ""
    private var currentVoice: String = "en-US-AndrewNeural"
    private var currentLang: String? = null
    private var currentTargetLang: String = "en"

    private var lastTickTimeSec: Double = -1.0
    private var lastFetchFromSec: Double = -100.0
    private var lastCleanupSec: Double = 0.0
    private var waitingForDubAudio: Boolean = false

    fun start(
        videoId: String,
        startSeconds: Double,
        serverUrl: String,
        authToken: String,
        voice: String,
        lang: String? = null,
        targetLang: String = "en",
        sourceUrl: String? = null,
        vttText: String? = null,
        vttLang: String? = null
    ) {
        stop()
        val gen = sessionGeneration.incrementAndGet()
        isActiveDubbing = true
        currentVideoId = videoId
        currentSourceUrl = sourceUrl?.takeIf { it.isNotBlank() }
        currentVttText = vttText?.takeIf { it.isNotBlank() }
        currentVttLang = vttLang?.takeIf { it.isNotBlank() }
        currentServerUrl = serverUrl.trimEnd('/')
        currentToken = authToken
        currentVoice = voice
        currentLang = lang
        currentTargetLang = if (targetLang.startsWith("si")) "si" else "en"
        lastTickTimeSec = startSeconds
        lastFetchFromSec = -100.0
        lastCleanupSec = startSeconds

        onStatus("Preparing captions & voice...")

        fetchJob = scope.launch(Dispatchers.IO) {
            pruneTotalCacheIfNeeded()
            try {
                var prep: JSONObject? = null
                var prepAttempt = 0
                while (isActive && isActiveDubbing && gen == sessionGeneration.get() && prep == null) {
                    try {
                        prep = callPrepare(videoId, startSeconds, voice, lang)
                    } catch (fatal: HttpFatalException) {
                        throw fatal
                    } catch (transient: Exception) {
                        prepAttempt++
                        if (prepAttempt >= 4) throw transient
                        withContext(Dispatchers.Main) {
                            if (gen == sessionGeneration.get()) {
                                onStatus("Reconnecting (${prepAttempt}/3)...")
                            }
                        }
                        delay(2500L * prepAttempt)
                    }
                }
                if (prep == null || gen != sessionGeneration.get()) return@launch

                val langName = prep.optString("language_name", "Auto")
                val langsJson = prep.optJSONArray("available_languages") ?: JSONArray()
                val langs = ArrayList<SubtitleLanguage>(langsJson.length())
                for (i in 0 until langsJson.length()) {
                    val obj = langsJson.getJSONObject(i)
                    langs.add(
                        SubtitleLanguage(
                            code = obj.optString("code"),
                            name = obj.optString("name"),
                            generated = obj.optBoolean("generated", false)
                        )
                    )
                }
                val readyLabel = if (mixer.dubVoiceEnabled) "Dubbing ready ($langName)" else "Subtitles ready ($langName)"
                withContext(Dispatchers.Main) {
                    if (gen != sessionGeneration.get()) return@withContext
                    onLanguagesLoaded(langName, langs)
                    onStatus(readyLabel)
                }

                var failStreak = 0
                while (isActive && isActiveDubbing && gen == sessionGeneration.get()) {
                    try {
                        val targetSec = lastTickTimeSec.coerceAtLeast(0.0)
                        if (!hasBufferedAhead(targetSec, 60.0)) {
                            fetchAndPreloadCues(targetSec, gen)
                        }
                        cleanupOldCacheIfNeeded(targetSec)
                        if (failStreak > 0) {
                            failStreak = 0
                            withContext(Dispatchers.Main) {
                                if (gen == sessionGeneration.get()) onStatus(readyLabel)
                            }
                        }
                        delay(3500L)
                    } catch (fatal: HttpFatalException) {
                        throw fatal
                    } catch (_: Exception) {
                        failStreak++
                        withContext(Dispatchers.Main) {
                            if (gen == sessionGeneration.get()) onStatus("Reconnecting...")
                        }
                        delay((2000L * failStreak).coerceAtMost(10000L))
                    }
                }
            } catch (e: Exception) {
                if (gen == sessionGeneration.get()) {
                    withContext(Dispatchers.Main) {
                        stop()
                        onStatus("Error: ${e.message ?: "Failed to prepare"}")
                    }
                }
            }
        }
    }

    fun stop() {
        sessionGeneration.incrementAndGet()
        isActiveDubbing = false
        fetchJob?.cancel()
        fetchJob = null
        seekJob?.cancel()
        seekJob = null
        activeSeekCall?.cancel()
        activeSeekCall = null
        mixer.resetAll()
        cueMap.clear()
        downloadingSet.clear()
        triggeredCueIds.clear()
        shownSubIds.clear()
    }

    fun onVideoTick(currentTimeSec: Double, isPaused: Boolean, playbackRate: Float) {
        if (!isActiveDubbing) return
        val gen = sessionGeneration.get()

        // Detect seek jump (>2.0s discontinuity)
        if (lastTickTimeSec >= 0.0 && kotlin.math.abs(currentTimeSec - lastTickTimeSec) > 2.0) {
            mixer.resetAll()
            markCuesBeforeAsTriggered(currentTimeSec)
            lastFetchFromSec = -100.0
            seekJob?.cancel()
            activeSeekCall?.cancel()
            seekJob = scope.launch(Dispatchers.IO) {
                try {
                    delay(300L) // Debounce rapid finger scrubbing
                    if (gen == sessionGeneration.get() && isActiveDubbing) {
                        fetchAndPreloadCues(currentTimeSec, gen, isSeek = true)
                    }
                } catch (_: Exception) {
                }
            }
        }
        lastTickTimeSec = currentTimeSec

        if (isPaused) {
            mixer.pauseClip()
            return
        } else {
            mixer.resumeClip()
        }

        // Apply user sync offset + 200ms startup latency compensation
        val effectiveTime = currentTimeSec + syncOffsetSec
        val compensatedTime = effectiveTime + (0.20 * playbackRate.coerceAtLeast(0.5f))
        val sorted = cueMap.values.sortedBy { it.start }
        val candidatePos = sorted.indexOfFirst { cue ->
            !triggeredCueIds.contains(cue.index) &&
                compensatedTime >= cue.start &&
                effectiveTime <= cue.start + cue.duration + 0.5
        }
        if (candidatePos < 0) return
        val candidate = sorted[candidatePos]

        val nextCue = sorted.getOrNull(candidatePos + 1)
        val maxWindowSec = if (nextCue != null) {
            (nextCue.start - effectiveTime).coerceAtLeast(0.8)
        } else {
            candidate.duration.coerceAtLeast(1.0)
        }

        if (!mixer.dubVoiceEnabled) {
            triggeredCueIds.add(candidate.index)
            shownSubIds.add(candidate.index)
            mixer.playClip(File(""), candidate.textEn, candidate.textSrc, maxWindowSec, playbackRate)
            return
        }

        if (candidate.audioUrl.isBlank()) {
            if (!waitingForDubAudio) {
                waitingForDubAudio = true
                onStatus("Please wait, loading dubbing...")
            }
            triggeredCueIds.add(candidate.index)
            shownSubIds.add(candidate.index)
            mixer.playClip(File(""), candidate.textEn, candidate.textSrc, maxWindowSec, playbackRate)
            return
        }

        val mp3File = getLocalMp3File(currentVideoId, currentVoice, candidate.index, candidate.audioUrl)
        if (!mp3File.exists() || mp3File.length() == 0L) {
            if (!waitingForDubAudio) {
                waitingForDubAudio = true
                onStatus("Please wait, loading dubbing...")
            }
            // Show subtitle immediately even if MP3 is still finishing download
            if (shownSubIds.add(candidate.index)) {
                mixer.showSubtitleOnly(candidate.textEn, candidate.textSrc, maxWindowSec, playbackRate)
            }
            return
        }

        if (waitingForDubAudio) {
            waitingForDubAudio = false
            onStatus("Dubbing ready")
        }
        triggeredCueIds.add(candidate.index)
        shownSubIds.add(candidate.index)
        mixer.playClip(mp3File, candidate.textEn, candidate.textSrc, maxWindowSec, playbackRate)

        if (nextCue != null && nextCue.audioUrl.isNotBlank()) {
            val nextFile = getLocalMp3File(currentVideoId, currentVoice, nextCue.index, nextCue.audioUrl)
            if (nextFile.exists() && nextFile.length() > 0L) {
                mixer.prePrepareClip(nextFile)
            }
        }
    }

    private fun hasBufferedAhead(currentSec: Double, minAheadSec: Double): Boolean {
        val targetUntil = currentSec + minAheadSec
        var maxReadyTime = currentSec
        for (cue in cueMap.values) {
            if (cue.start >= currentSec && cue.start <= targetUntil + 5.0) {
                val ready = !mixer.dubVoiceEnabled || cue.audioUrl.isBlank() ||
                    getLocalMp3File(currentVideoId, currentVoice, cue.index, cue.audioUrl).let {
                        it.exists() && it.length() > 0L
                    }
                if (ready && cue.start + cue.duration > maxReadyTime) {
                    maxReadyTime = cue.start + cue.duration
                }
            }
        }
        return maxReadyTime >= targetUntil
    }

    private fun markCuesBeforeAsTriggered(seconds: Double) {
        triggeredCueIds.clear()
        shownSubIds.clear()
        for (cue in cueMap.values) {
            if (cue.start + cue.duration < seconds) {
                triggeredCueIds.add(cue.index)
                shownSubIds.add(cue.index)
            }
        }
    }

    private fun callPrepare(
        videoId: String,
        startSeconds: Double,
        voice: String,
        lang: String?
    ): JSONObject {
        val vtt = currentVttText
        val useVttEndpoint = !vtt.isNullOrBlank()
        val endpoint = if (useVttEndpoint) "$currentServerUrl/api/prepare_cues" else "$currentServerUrl/api/prepare"
        val bodyObj = JSONObject().apply {
            put("video_id", videoId)
            put("start_seconds", startSeconds)
            put("voice", voice)
            put("target_lang", currentTargetLang)
            if (useVttEndpoint) {
                put("vtt_text", vtt)
                put("lang", currentVttLang ?: lang ?: "auto")
            } else if (!lang.isNullOrBlank()) {
                put("lang", lang)
            }
            if (!currentSourceUrl.isNullOrBlank()) {
                put("source_url", currentSourceUrl)
            }
        }
        val reqBuilder = Request.Builder()
            .url(endpoint)
            .post(bodyObj.toString().toMediaTypeJson())
        if (currentToken.isNotEmpty()) {
            reqBuilder.addHeader("X-Dub-Token", currentToken)
        }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val text = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                val msg = try {
                    JSONObject(text).optString("detail", "HTTP ${resp.code}")
                } catch (_: Exception) {
                    "HTTP ${resp.code}"
                }
                if (resp.code in 400..499) {
                    throw HttpFatalException(msg)
                }
                throw RuntimeException(msg)
            }
            return JSONObject(text)
        }
    }

    private suspend fun fetchAndPreloadCues(fromSeconds: Double, gen: Int, isSeek: Boolean = false) {
        if (gen != sessionGeneration.get()) return
        lastFetchFromSec = fromSeconds
        val url = "$currentServerUrl/api/cues?video_id=$currentVideoId&from_seconds=$fromSeconds&voice=$currentVoice&target_lang=$currentTargetLang"
        val reqBuilder = Request.Builder().url(url)
        if (currentToken.isNotEmpty()) {
            reqBuilder.addHeader("X-Dub-Token", currentToken)
        }
        val toDownload = ArrayList<DubCue>()
        val call = httpClient.newCall(reqBuilder.build())
        if (isSeek) {
            activeSeekCall = call
        }
        call.execute().use { resp ->
            if (!resp.isSuccessful || gen != sessionGeneration.get()) return
            val root = JSONObject(resp.body?.string() ?: "{}")
            val statusHint = root.optString("status_hint", "")
            if (statusHint == "quota_cooldown") {
                withContext(Dispatchers.Main) {
                    if (gen == sessionGeneration.get()) onStatus("Gemini quota reached — retrying...")
                }
            }
            val arr = root.optJSONArray("cues") ?: return
            for (i in 0 until arr.length()) {
                if (gen != sessionGeneration.get()) return
                val obj = arr.getJSONObject(i)
                val cue = DubCue(
                    index = obj.getInt("index"),
                    start = obj.getDouble("start"),
                    duration = obj.getDouble("duration"),
                    textSrc = obj.optString("text_src", ""),
                    textEn = obj.getString("text_en"),
                    audioUrl = obj.getString("audio_url")
                )
                cueMap[cue.index] = cue
                if (cue.audioUrl.isNotBlank()) {
                    toDownload.add(cue)
                }
            }
        }
        // Download upcoming MP3s in parallel chunks of 4 for fast seek recovery
        coroutineScope {
            for (chunk in toDownload.chunked(4)) {
                if (gen != sessionGeneration.get()) break
                chunk.map { cue ->
                    async(Dispatchers.IO) { preloadMp3WithRetry(cue, gen) }
                }.awaitAll()
            }
        }
    }

    private fun preloadMp3WithRetry(cue: DubCue, gen: Int) {
        val outFile = getLocalMp3File(currentVideoId, currentVoice, cue.index, cue.audioUrl)
        if (outFile.exists() && outFile.length() > 0L) return
        if (!downloadingSet.add(cue.index)) return

        try {
            val dir = outFile.parentFile
            dir?.mkdirs()
            // Remove older versions of the same cue index so stale MP3s don't pile up
            dir?.listFiles()?.forEach { f ->
                if (f != outFile && f.name.endsWith(".mp3") && (f.name == "${cue.index}.mp3" || f.name.startsWith("${cue.index}_"))) {
                    f.delete()
                }
            }
            val fullUrl = "$currentServerUrl${cue.audioUrl}"
            for (attempt in 1..2) {
                if (gen != sessionGeneration.get()) return
                try {
                    val reqBuilder = Request.Builder().url(fullUrl)
                    if (currentToken.isNotEmpty()) {
                        reqBuilder.addHeader("X-Dub-Token", currentToken)
                    }
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val bytes = resp.body?.bytes()
                            if (bytes != null && bytes.isNotEmpty()) {
                                val tmp = File(outFile.parentFile, "${cue.index}.tmp")
                                tmp.writeBytes(bytes)
                                tmp.renameTo(outFile)
                                return
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (attempt == 2) break
                }
            }
        } finally {
            downloadingSet.remove(cue.index)
        }
    }

    private fun cleanupOldCacheIfNeeded(currentSec: Double) {
        if (currentSec - lastCleanupSec < 120.0) return
        lastCleanupSec = currentSec
        val cutoffSec = currentSec - 600.0 // Remove clips >10 minutes behind
        if (cutoffSec <= 0.0) return

        val expired = cueMap.values.filter { it.start + it.duration < cutoffSec }
        for (cue in expired) {
            cueMap.remove(cue.index)
            val f = getLocalMp3File(currentVideoId, currentVoice, cue.index, cue.audioUrl)
            if (f.exists()) f.delete()
        }
    }

    fun getLocalCacheSizeBytes(): Long {
        val root = File(context.cacheDir, "dub_audio")
        if (!root.exists()) return 0L
        return root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clearAllLocalCache() {
        val root = File(context.cacheDir, "dub_audio")
        if (root.exists()) {
            root.deleteRecursively()
        }
    }

    private fun pruneTotalCacheIfNeeded(maxBytes: Long = 100L * 1024 * 1024) {
        try {
            val root = File(context.cacheDir, "dub_audio")
            if (!root.exists()) return
            val files = root.walkTopDown().filter { it.isFile }.toList()
            var total = files.sumOf { it.length() }
            if (total <= maxBytes) return
            for (f in files.sortedBy { it.lastModified() }) {
                val len = f.length()
                if (f.delete()) {
                    total -= len
                    if (total <= maxBytes * 80 / 100) break
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun getLocalMp3File(videoId: String, voice: String, index: Int, audioUrl: String = ""): File {
        val langTag = if (currentLang.isNullOrBlank()) currentTargetLang else "${currentTargetLang}_${currentLang}"
        val ver = Regex("[?&]v=([0-9A-Za-z]+)").find(audioUrl)?.groupValues?.getOrNull(1)
        val fileName = if (!ver.isNullOrBlank()) "${index}_${ver}.mp3" else "$index.mp3"
        return File(context.cacheDir, "dub_audio/$videoId/${voice}_$langTag/$fileName")
    }

    fun fetchVoices(serverUrl: String, authToken: String, callback: (List<VoiceOption>) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val result = try {
                val reqBuilder = Request.Builder().url("${serverUrl.trimEnd('/')}/voices")
                if (authToken.isNotEmpty()) {
                    reqBuilder.addHeader("X-Dub-Token", authToken)
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else {
                        val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("voices")
                            ?: JSONArray()
                        val list = ArrayList<VoiceOption>(arr.length())
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            list.add(
                                VoiceOption(
                                    id = o.getString("id"),
                                    name = o.getString("name"),
                                    gender = o.getString("gender")
                                )
                            )
                        }
                        list
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
            val finalVoices = result.ifEmpty { DEFAULT_VOICES }
            withContext(Dispatchers.Main) {
                callback(finalVoices)
            }
        }
    }

    private fun String.toMediaTypeJson() = this.toRequestBody("application/json; charset=utf-8".toMediaType())

    companion object {
        val DEFAULT_VOICES = listOf(
            VoiceOption("auto", "Auto Multi-Voice (Male/Female + Emotion)", "Auto"),
            VoiceOption("auto_pair", "Andrew & Ava (All Male/Female)", "Auto"),
            VoiceOption("en-US-AndrewNeural", "Andrew (US Male)", "Male"),
            VoiceOption("en-US-BrianNeural", "Brian (US Male)", "Male"),
            VoiceOption("en-US-GuyNeural", "Guy (US Male)", "Male"),
            VoiceOption("en-GB-RyanNeural", "Ryan (UK Male)", "Male"),
            VoiceOption("en-US-AvaNeural", "Ava (US Female)", "Female"),
            VoiceOption("en-US-AriaNeural", "Aria (US Female)", "Female"),
            VoiceOption("en-US-EmmaNeural", "Emma (US Female)", "Female"),
            VoiceOption("en-US-JennyNeural", "Jenny (US Female)", "Female"),
            VoiceOption("en-GB-SoniaNeural", "Sonia (UK Female)", "Female"),
            VoiceOption("si-LK-SameeraNeural", "Sameera (Sinhala Male)", "Male"),
            VoiceOption("si-LK-ThiliniNeural", "Thilini (Sinhala Female)", "Female")
        )
    }
}
