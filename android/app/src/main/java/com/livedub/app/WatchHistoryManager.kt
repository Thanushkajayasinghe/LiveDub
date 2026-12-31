package com.livedub.app

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class WatchedVideo(
    val videoId: String,
    val url: String,
    val title: String,
    val positionSeconds: Long,
    val updatedAtMillis: Long,
    val thumbnailUrl: String = ""
)

data class WishlistVideo(
    val videoId: String,
    val url: String,
    val title: String,
    val addedAtMillis: Long
)

class WatchHistoryManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveProgress(
        videoId: String,
        url: String,
        title: String,
        positionSeconds: Long,
        thumbnailUrl: String = ""
    ) {
        if (videoId.isBlank()) return
        val list = getHistory().toMutableList()
        val existingIdx = list.indexOfFirst { it.videoId == videoId }
        val existingThumb = if (existingIdx >= 0) list[existingIdx].thumbnailUrl else ""
        val cleanTitle = title.ifBlank { "YouTube ($videoId)" }
        val entry = WatchedVideo(
            videoId = videoId,
            url = url,
            title = cleanTitle,
            positionSeconds = positionSeconds.coerceAtLeast(0L),
            updatedAtMillis = System.currentTimeMillis(),
            thumbnailUrl = thumbnailUrl.ifBlank { existingThumb }
        )
        if (existingIdx >= 0) {
            list.removeAt(existingIdx)
        }
        list.add(0, entry)
        if (list.size > MAX_HISTORY) {
            list.subList(MAX_HISTORY, list.size).clear()
        }
        persist(list)
    }

    fun getLastWatched(): WatchedVideo? = getHistory().firstOrNull()

    fun getPositionForVideo(videoId: String): Long {
        return getHistory().firstOrNull { it.videoId == videoId }?.positionSeconds ?: 0L
    }

    fun getHistory(): List<WatchedVideo> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<WatchedVideo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    WatchedVideo(
                        videoId = obj.optString("videoId", ""),
                        url = obj.optString("url", ""),
                        title = obj.optString("title", "YouTube Video"),
                        positionSeconds = obj.optLong("positionSeconds", 0L),
                        updatedAtMillis = obj.optLong("updatedAtMillis", 0L),
                        thumbnailUrl = obj.optString("thumbnailUrl", "")
                    )
                )
            }
            result.filter { it.videoId.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun deleteVideo(videoId: String) {
        val list = getHistory().filterNot { it.videoId == videoId }
        persist(list)
    }

    fun addToWishlist(videoId: String, url: String, title: String) {
        if (videoId.isBlank()) return
        val list = getWishlist().filterNot { it.videoId == videoId }.toMutableList()
        val cleanTitle = title.ifBlank { "YouTube ($videoId)" }
        list.add(
            0,
            WishlistVideo(
                videoId = videoId,
                url = url,
                title = cleanTitle,
                addedAtMillis = System.currentTimeMillis()
            )
        )
        persistWishlist(list)
    }

    fun removeFromWishlist(videoId: String) {
        persistWishlist(getWishlist().filterNot { it.videoId == videoId })
    }

    fun getWishlist(): List<WishlistVideo> {
        val raw = prefs.getString(KEY_WISHLIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = ArrayList<WishlistVideo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    WishlistVideo(
                        videoId = obj.optString("videoId", ""),
                        url = obj.optString("url", ""),
                        title = obj.optString("title", "YouTube Video"),
                        addedAtMillis = obj.optLong("addedAtMillis", 0L)
                    )
                )
            }
            result.filter { it.videoId.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persistWishlist(list: List<WishlistVideo>) {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject().apply {
                put("videoId", item.videoId)
                put("url", item.url)
                put("title", item.title)
                put("addedAtMillis", item.addedAtMillis)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_WISHLIST, arr.toString()).apply()
    }

    fun saveServerUrl(url: String) {
        prefs.edit().putString(KEY_SERVER_URL, url.trim().trimEnd('/')).apply()
    }

    fun getServerUrl(defaultUrl: String): String {
        val raw = prefs.getString(KEY_SERVER_URL, defaultUrl) ?: defaultUrl
        return raw.trim().trimEnd('/')
    }

    fun saveAuthToken(token: String) {
        prefs.edit().putString(KEY_AUTH_TOKEN, token.trim()).apply()
    }

    fun getAuthToken(): String {
        return prefs.getString(KEY_AUTH_TOKEN, "") ?: ""
    }

    fun saveSelectedVoice(voiceId: String) {
        prefs.edit().putString(KEY_SELECTED_VOICE, voiceId).apply()
    }

    fun getSelectedVoice(): String {
        return prefs.getString(KEY_SELECTED_VOICE, DEFAULT_VOICE) ?: DEFAULT_VOICE
    }

    fun saveDuckPercent(percent: Int) {
        prefs.edit().putInt(KEY_DUCK_PERCENT, percent.coerceIn(0, 100)).apply()
    }

    fun getDuckPercent(): Int {
        return prefs.getInt(KEY_DUCK_PERCENT, 15)
    }

    fun saveDubPercent(percent: Int) {
        prefs.edit().putInt(KEY_DUB_PERCENT, percent.coerceIn(0, 100)).apply()
    }

    fun getDubPercent(): Int {
        return prefs.getInt(KEY_DUB_PERCENT, 100)
    }

    fun saveSyncOffsetSec(offset: Float) {
        prefs.edit().putFloat(KEY_SYNC_OFFSET, offset.coerceIn(-5.0f, 5.0f)).apply()
    }

    fun getSyncOffsetSec(): Float {
        return prefs.getFloat(KEY_SYNC_OFFSET, 0.0f)
    }

    fun saveSubtitleSizeSp(sizeSp: Float) {
        prefs.edit().putFloat(KEY_SUB_SIZE, sizeSp.coerceIn(11f, 24f)).apply()
    }

    fun getSubtitleSizeSp(): Float {
        return prefs.getFloat(KEY_SUB_SIZE, 15f)
    }

    fun saveBubbleBoostDb(db: Int) {
        prefs.edit().putInt(KEY_BUBBLE_BOOST_DB, db.coerceIn(0, 12)).apply()
    }

    fun getBubbleBoostDb(): Int {
        return prefs.getInt(KEY_BUBBLE_BOOST_DB, 8)
    }

    fun saveTargetLang(lang: String) {
        val norm = if (lang.trim().lowercase().startsWith("si")) "si" else "en"
        prefs.edit().putString(KEY_TARGET_LANG, norm).apply()
    }

    fun getTargetLang(): String {
        val raw = prefs.getString(KEY_TARGET_LANG, "en") ?: "en"
        return if (raw.startsWith("si")) "si" else "en"
    }

    private fun persist(list: List<WatchedVideo>) {
        val arr = JSONArray()
        for (item in list) {
            val obj = JSONObject().apply {
                put("videoId", item.videoId)
                put("url", item.url)
                put("title", item.title)
                put("positionSeconds", item.positionSeconds)
                put("updatedAtMillis", item.updatedAtMillis)
                if (item.thumbnailUrl.isNotBlank()) put("thumbnailUrl", item.thumbnailUrl)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    fun saveResolvedVideo(mediaKey: String, videoId: String) {
        val normKey = normalizeResolveKey(mediaKey)
        if (normKey.isBlank() || videoId.isBlank()) return
        val obj = try {
            JSONObject(prefs.getString(KEY_RESOLVED_MAP, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        obj.put(normKey, videoId)
        while (obj.length() > 100) {
            val first = obj.keys().next()
            obj.remove(first)
        }
        prefs.edit().putString(KEY_RESOLVED_MAP, obj.toString()).apply()
    }

    fun getResolvedVideo(mediaKey: String): String? {
        val normKey = normalizeResolveKey(mediaKey)
        if (normKey.isBlank()) return null
        return try {
            val obj = JSONObject(prefs.getString(KEY_RESOLVED_MAP, "{}") ?: "{}")
            obj.optString(normKey, "").takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeResolveKey(raw: String): String {
        return raw.trim().lowercase().replace(Regex("\\s+"), " ")
    }

    companion object {
        private const val PREFS_NAME = "livedub_prefs"
        private const val KEY_HISTORY = "watch_history_v1"
        private const val KEY_WISHLIST = "wishlist_v1"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_AUTH_TOKEN = "auth_token"
        private const val KEY_SELECTED_VOICE = "selected_voice"
        private const val KEY_DUCK_PERCENT = "duck_percent"
        private const val KEY_DUB_PERCENT = "dub_percent"
        private const val KEY_SYNC_OFFSET = "sync_offset_sec"
        private const val KEY_SUB_SIZE = "subtitle_size_sp"
        private const val KEY_BUBBLE_BOOST_DB = "bubble_boost_db"
        private const val KEY_TARGET_LANG = "target_lang"
        private const val KEY_RESOLVED_MAP = "resolved_video_map"
        private const val DEFAULT_VOICE = "en-US-AndrewNeural"
        private const val MAX_HISTORY = 30

        fun isBilibiliUrl(rawUrl: String): Boolean {
            return try {
                val host = Uri.parse(rawUrl.trim()).host?.lowercase() ?: return false
                host.contains("bilibili.com") || host.contains("bilibili.tv") || host.contains("b23.tv")
            } catch (_: Exception) {
                false
            }
        }

        fun isIgniteDramaUrl(rawUrl: String): Boolean {
            return try {
                val host = Uri.parse(rawUrl.trim()).host?.lowercase() ?: return false
                host.contains("ignitedrama.com")
            } catch (_: Exception) {
                false
            }
        }

        fun isExternalVideoUrl(rawUrl: String): Boolean {
            return isBilibiliUrl(rawUrl) || isIgniteDramaUrl(rawUrl)
        }

        fun makeExternalVideoId(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val bvMatch = Regex("""(BV[0-9A-Za-z]{10})""").find(trimmed)
            if (bvMatch != null) return "bili_${bvMatch.groupValues[1]}"
            val digest = java.security.MessageDigest.getInstance("SHA-1")
                .digest(trimmed.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val prefix = if (isIgniteDramaUrl(trimmed)) "ign" else if (isBilibiliUrl(trimmed)) "bili" else "ext"
            return "${prefix}_${digest.take(10)}"
        }

        fun extractVideoId(rawUrl: String): String? {
            return try {
                val trimmed = rawUrl.trim()
                if (trimmed.isEmpty()) return null
                // Extract URL if clipboard includes surrounding title/share text
                val embedded = Regex("""https?://\S+""").find(trimmed)?.value ?: trimmed
                val normalized = if (embedded.startsWith("http://") || embedded.startsWith("https://")) {
                    embedded
                } else {
                    "https://$embedded"
                }
                val uri = Uri.parse(normalized)
                val host = uri.host?.lowercase() ?: return null
                when {
                    host.contains("youtu.be") -> uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
                    host.contains("youtube.com") || host.contains("youtube-nocookie.com") -> {
                        uri.getQueryParameter("v")?.takeIf { it.isNotBlank() }
                            ?: uri.pathSegments.let { segs ->
                                if (segs.size >= 2 && (segs[0] == "shorts" || segs[0] == "live" || segs[0] == "embed")) {
                                    segs[1].takeIf { it.isNotBlank() }
                                } else null
                            }
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

        fun extractStartSeconds(rawUrl: String): Long {
            return try {
                val uri = Uri.parse(rawUrl.trim())
                val t = uri.getQueryParameter("t") ?: uri.getQueryParameter("start") ?: return 0L
                parseTimeParam(t)
            } catch (_: Exception) {
                0L
            }
        }

        private fun parseTimeParam(t: String): Long {
            t.toLongOrNull()?.let { return it }
            var total = 0L
            var num = 0L
            for (ch in t.lowercase()) {
                when {
                    ch.isDigit() -> num = num * 10 + (ch - '0')
                    ch == 'h' -> { total += num * 3600; num = 0 }
                    ch == 'm' -> { total += num * 60; num = 0 }
                    ch == 's' -> { total += num; num = 0 }
                }
            }
            return total + num
        }

        fun formatDuration(totalSeconds: Long): String {
            val s = totalSeconds.coerceAtLeast(0L)
            val hours = s / 3600
            val mins = (s % 3600) / 60
            val secs = s % 60
            return if (hours > 0) {
                String.format("%02d:%02d:%02d", hours, mins, secs)
            } else {
                String.format("%02d:%02d", mins, secs)
            }
        }
    }
}
