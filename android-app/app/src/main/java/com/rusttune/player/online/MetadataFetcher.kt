package com.rusttune.player.online

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Pure-Kotlin multi-source online metadata fetcher (zero third-party HTTP dependencies).
 * Only invoked on explicit user action (respects Vinyx's zero-tracking privacy design).
 */
object MetadataFetcher {
    private const val USER_AGENT = "VinyxPlayer/1.3.0"
    private const val CONNECT_TIMEOUT_MS = 7_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_COVER_BYTES = 512_000

    private val AUDIO_EXT_REGEX = Regex(
        "\\.(flac|mp3|wav|m4a|aac|ogg|opus|ape|alac|wma|dsf|dff)$",
        RegexOption.IGNORE_CASE,
    )
    private val PLACEHOLDER_VALUES = setOf(
        "未知歌手", "未知专辑", "未知艺术家", "unknown", "unknown artist", "unknown album", "<unknown>",
    )

    private fun cleanPart(raw: String): String {
        val stripped = raw.trim().replace(AUDIO_EXT_REGEX, "").trim()
        if (stripped.isEmpty()) return ""
        if (stripped.lowercase() in PLACEHOLDER_VALUES) return ""
        return stripped
    }

    private fun buildQuery(title: String, artist: String, album: String = ""): String {
        val t = cleanPart(title)
        val a = cleanPart(artist)
        val al = cleanPart(album)
        return listOf(t, a, al).filter { it.isNotEmpty() }.distinct().joinToString(" ")
    }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
    ): String? = withContext(Dispatchers.IO) {
        val cleanTitle = cleanPart(title)
        if (cleanTitle.isEmpty()) return@withContext null
        val cleanArtist = cleanPart(artist)
        val query = listOf(cleanTitle, cleanArtist).filter { it.isNotEmpty() }.joinToString(" ")

        // Source 1: LRCLIB
        val lrcLibResult = runCatching { fetchFromLrcLib(query, durationMs) }.getOrNull()
        if (lrcLibResult != null && lrcLibResult.isSynced) {
            return@withContext lrcLibResult.text
        }

        // Source 2: NetEase public API (strong for Chinese & bilingual synced LRC)
        val neteaseLrc = runCatching { fetchLyricsFromNetEase(query, durationMs) }.getOrNull()
        if (!neteaseLrc.isNullOrBlank()) {
            return@withContext neteaseLrc
        }

        // Fallback to plain lyrics from LRCLIB if synced wasn't found anywhere
        lrcLibResult?.text?.takeIf { it.isNotBlank() }
    }

    suspend fun fetchCoverBytes(
        title: String,
        artist: String,
        album: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cleanTitle = cleanPart(title)
        if (cleanTitle.isEmpty()) return@withContext null
        val query = buildQuery(cleanTitle, artist, album)

        // Source 1: iTunes Search API (600x600 HD cover)
        val itunesBytes = runCatching { fetchCoverFromItunes(query) }.getOrNull()
        if (itunesBytes != null && itunesBytes.isNotEmpty()) {
            return@withContext itunesBytes
        }

        // Source 2: NetEase album picUrl (500x500)
        val neteaseQuery = listOf(cleanTitle, cleanPart(artist)).filter { it.isNotEmpty() }.joinToString(" ")
        runCatching { fetchCoverFromNetEase(neteaseQuery) }.getOrNull()
    }

    private data class LrcLibMatch(val text: String, val isSynced: Boolean)

    private fun fetchFromLrcLib(query: String, durationMs: Long): LrcLibMatch? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = httpGetText("https://lrclib.net/api/search?q=$encoded") ?: return null
        val arr = JSONArray(body)
        if (arr.length() == 0) return null

        val targetSecs = durationMs / 1000.0
        var bestSynced: Pair<Double, String>? = null
        var firstPlain: String? = null

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val synced = obj.optString("syncedLyrics", "").trim()
            val plain = obj.optString("plainLyrics", "").trim()
            val dur = obj.optDouble("duration", -1.0)
            if (synced.isNotEmpty()) {
                val diff = if (durationMs > 0L && dur > 0.0) abs(dur - targetSecs) else i.toDouble()
                if (bestSynced == null || diff < bestSynced.first) {
                    bestSynced = diff to synced
                }
            } else if (firstPlain == null && plain.isNotEmpty()) {
                firstPlain = plain
            }
        }

        if (bestSynced != null) return LrcLibMatch(bestSynced.second, isSynced = true)
        if (firstPlain != null) return LrcLibMatch(firstPlain, isSynced = false)
        return null
    }

    private fun searchNetEaseSongs(query: String): JSONArray? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = httpGetText(
            urlStr = "https://music.163.com/api/search/get?s=$encoded&type=1&limit=5",
            referer = "https://music.163.com/",
        ) ?: return null
        val root = JSONObject(body)
        return root.optJSONObject("result")?.optJSONArray("songs")
    }

    private fun fetchLyricsFromNetEase(query: String, durationMs: Long): String? {
        val songs = searchNetEaseSongs(query) ?: return null
        if (songs.length() == 0) return null

        var bestId = -1L
        var bestDiff = Long.MAX_VALUE
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val id = song.optLong("id", -1L)
            if (id <= 0L) continue
            val dur = song.optLong("duration", -1L)
            val diff = if (durationMs > 0L && dur > 0L) abs(dur - durationMs) else i.toLong()
            if (bestId <= 0L || diff < bestDiff) {
                bestId = id
                bestDiff = diff
            }
        }
        if (bestId <= 0L) return null

        val lrcBody = httpGetText(
            urlStr = "https://music.163.com/api/song/lyric?id=$bestId&lv=1&tv=1",
            referer = "https://music.163.com/",
        ) ?: return null
        val root = JSONObject(lrcBody)
        val mainLrc = root.optJSONObject("lrc")?.optString("lyric", "")?.trim().orEmpty()
        val transLrc = root.optJSONObject("tlyric")?.optString("lyric", "")?.trim().orEmpty()

        return when {
            mainLrc.isNotEmpty() && transLrc.isNotEmpty() -> "$mainLrc\n$transLrc"
            mainLrc.isNotEmpty() -> mainLrc
            else -> null
        }
    }

    private fun fetchCoverFromItunes(query: String): ByteArray? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = httpGetText(
            "https://itunes.apple.com/search?term=$encoded&media=music&entity=song&limit=5"
        ) ?: return null
        val results = JSONObject(body).optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val art100 = item.optString("artworkUrl100", "").trim()
            if (art100.isEmpty()) continue
            val art600 = art100
                .replace("100x100bb", "600x600bb")
                .replace("100x100", "600x600")
            val hdBytes = httpGetBytes(art600, MAX_COVER_BYTES)
            if (hdBytes != null && hdBytes.isNotEmpty()) return hdBytes
            val fallback300 = art100
                .replace("100x100bb", "300x300bb")
                .replace("100x100", "300x300")
            val mdBytes = httpGetBytes(fallback300, MAX_COVER_BYTES)
            if (mdBytes != null && mdBytes.isNotEmpty()) return mdBytes
        }
        return null
    }

    private fun fetchCoverFromNetEase(query: String): ByteArray? {
        val songs = searchNetEaseSongs(query) ?: return null
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val album = song.optJSONObject("album")
            val rawUrl = album?.optString("picUrl", "")?.trim().orEmpty()
            if (rawUrl.isEmpty()) continue
            val httpsUrl = rawUrl.replaceFirst("http://", "https://")
            val sizedUrl = if (httpsUrl.contains("?")) "$httpsUrl&param=500y500" else "$httpsUrl?param=500y500"
            val bytes = httpGetBytes(sizedUrl, MAX_COVER_BYTES, referer = "https://music.163.com/")
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun httpGetText(urlStr: String, referer: String? = null): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            if (referer != null) setRequestProperty("Referer", referer)
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetBytes(urlStr: String, maxBytes: Int, referer: String? = null): ByteArray? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            if (referer != null) setRequestProperty("Referer", referer)
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val contentLen = conn.contentLengthLong
            if (contentLen > maxBytes) return null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }
}
