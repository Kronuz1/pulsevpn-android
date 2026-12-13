package dev.pulsevpn.android.engine

import dev.pulsevpn.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val releaseUrl: String,
    val apkDownloadUrl: String?,
    val notes: String
)

object UpdateChecker {
    private const val LATEST_API = "https://api.github.com/repos/Kronuz1/pulsevpn-android/releases/latest"
    private const val FALLBACK_PAGE = "https://github.com/Kronuz1/pulsevpn-android/releases/latest"

    suspend fun checkLatest(mixedPort: Int?): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        val clients = buildList {
            if (mixedPort != null) {
                add(
                    OkHttpClient.Builder()
                        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", mixedPort)))
                        .connectTimeout(7, TimeUnit.SECONDS)
                        .readTimeout(10, TimeUnit.SECONDS)
                        .build()
                )
            }
            add(
                OkHttpClient.Builder()
                    .connectTimeout(7, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
            )
        }

        var lastErr: Throwable? = null
        for (client in clients) {
            val res = runCatching {
                val req = Request.Builder()
                    .url(LATEST_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "PulseVPN-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("GitHub HTTP ${resp.code}")
                    val j = JSONObject(resp.body?.string().orEmpty())
                    val tag = j.optString("tag_name").trim().ifEmpty { BuildConfig.VERSION_NAME }
                    val cleanLatest = tag.removePrefix("v").removePrefix("V")
                    val htmlUrl = j.optString("html_url").ifEmpty { FALLBACK_PAGE }
                    val notes = j.optString("body").trim()
                    var apkUrl: String? = null
                    val assets = j.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.optJSONObject(i) ?: continue
                            val name = a.optString("name")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkUrl = a.optString("browser_download_url").ifEmpty { null }
                                break
                            }
                        }
                    }
                    val current = BuildConfig.VERSION_NAME
                    UpdateInfo(
                        currentVersion = current,
                        latestVersion = cleanLatest,
                        hasUpdate = isNewerVersion(cleanLatest, current),
                        releaseUrl = htmlUrl,
                        apkDownloadUrl = apkUrl,
                        notes = notes
                    )
                }
            }
            if (res.isSuccess) return@withContext res
            lastErr = res.exceptionOrNull()
        }
        Result.failure(lastErr ?: IllegalStateException("Не удалось проверить обновления"))
    }

    internal fun isNewerVersion(remote: String, current: String): Boolean {
        val r = remote.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val c = current.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val max = maxOf(r.size, c.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}
