package com.rusttune.player.updater

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class RemoteUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String,
)

object AppUpdater {
    private const val USER_AGENT = "VinyxPlayer/1.3.1"

    private fun isLocalOrLanHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "localhost" ||
            h.startsWith("127.") ||
            h.startsWith("192.168.") ||
            h.startsWith("10.") ||
            h.startsWith("172.")
    }

    internal fun buildMirrorCandidates(originalUrl: String, useChinaMirror: Boolean): List<Pair<String, String>> {
        val trimmed = originalUrl.trim()
        val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return listOf("直连" to trimmed)
        val host = parsed.host.lowercase()
        if (!useChinaMirror || isLocalOrLanHost(host)) {
            return listOf("直连" to trimmed)
        }

        if (host == "raw.githubusercontent.com") {
            val segments = parsed.path.trimStart('/').split('/')
            val jsdelivrUrl = if (segments.size >= 4) {
                val user = segments[0]
                val repo = segments[1]
                val branch = segments[2]
                val rest = segments.drop(3).joinToString("/")
                "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$rest"
            } else {
                null
            }
            return buildList {
                add("gh-proxy.com" to "https://gh-proxy.com/$trimmed")
                add("ghfast.top" to "https://ghfast.top/$trimmed")
                if (jsdelivrUrl != null) add("jsDelivr CDN" to jsdelivrUrl)
                add("直连" to trimmed)
            }
        }

        if (host == "github.com" && trimmed.contains("/releases/download/")) {
            return listOf(
                "gh-proxy.com" to "https://gh-proxy.com/$trimmed",
                "ghfast.top" to "https://ghfast.top/$trimmed",
                "ghproxy.net" to "https://ghproxy.net/$trimmed",
                "直连" to trimmed,
            )
        }

        return listOf("直连" to trimmed)
    }

    suspend fun fetchUpdateInfo(
        manifestUrl: String,
        useChinaMirror: Boolean = true,
    ): Result<RemoteUpdateInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = manifestUrl.trim()
            require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                "请输入以 http:// 或 https:// 开头的更新地址"
            }
            val candidates = buildMirrorCandidates(trimmed, useChinaMirror)
            var lastError: Throwable? = null

            for ((label, candidateUrl) in candidates) {
                val attempt = runCatching {
                    val conn = (URL(candidateUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000
                        readTimeout = 8000
                        instanceFollowRedirects = true
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", USER_AGENT)
                    }
                    try {
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            error("$label 返回 HTTP $code")
                        }
                        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        val json = JSONObject(body)
                        RemoteUpdateInfo(
                            versionCode = json.optInt("versionCode", 1),
                            versionName = json.optString("versionName", "1.0.0"),
                            notes = json.optString("notes", "常规优化与修复"),
                            apkUrl = json.getString("apkUrl"),
                        )
                    } finally {
                        conn.disconnect()
                    }
                }
                if (attempt.isSuccess) {
                    return@runCatching attempt.getOrThrow()
                }
                lastError = attempt.exceptionOrNull()
            }

            throw lastError ?: IllegalStateException("所有更新源均连接失败")
        }
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        useChinaMirror: Boolean = true,
        onProgress: (progress: Float, speedMbPerSec: Float) -> Unit,
        onMirrorSelected: (String) -> Unit = {},
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updateDir, "vinyx-update.apk")
            val candidates = buildMirrorCandidates(apkUrl, useChinaMirror)
            var lastError: Throwable? = null
            var downloadedOk = false

            for ((label, candidateUrl) in candidates) {
                val attempt = runCatching {
                    val conn = (URL(candidateUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000
                        readTimeout = 30000
                        instanceFollowRedirects = true
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", USER_AGENT)
                    }
                    try {
                        val code = conn.responseCode
                        if (code !in 200..299) {
                            error("$label 返回 HTTP $code")
                        }
                        onMirrorSelected(label)
                        val total = conn.contentLengthLong.coerceAtLeast(1L)
                        var downloaded = 0L
                        val startMs = SystemClock.elapsedRealtime()
                        var lastReportMs = 0L
                        conn.inputStream.use { input ->
                            apkFile.outputStream().use { output ->
                                val buf = ByteArray(16 * 1024)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    val now = SystemClock.elapsedRealtime()
                                    if (now - lastReportMs >= 200L || downloaded >= total) {
                                        lastReportMs = now
                                        val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000f
                                        val speedMb = (downloaded / (1024f * 1024f)) / elapsedSec
                                        onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f), speedMb)
                                    }
                                }
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
                if (attempt.isSuccess) {
                    downloadedOk = true
                    break
                }
                lastError = attempt.exceptionOrNull()
            }

            if (!downloadedOk) {
                throw lastError ?: IllegalStateException("所有下载镜像均连接失败")
            }

            withContext(Dispatchers.Main) {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile,
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
        }
    }
}
