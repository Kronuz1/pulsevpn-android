package dev.pulsevpn.android.engine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.pulsevpn.android.BuildConfig
import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.util.SecurityUtils.applyLocalProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URI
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
    private val trustedDownloadHosts = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    internal fun isTrustedReleaseUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return runCatching {
            val uri = URI(url.trim())
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.host?.lowercase() in trustedDownloadHosts
        }.getOrDefault(false)
    }

    /**
     * Verifies that a downloaded APK archive matches the signing certificate(s) of the
     * currently installed app before allowing installation.
     */
    @Suppress("DEPRECATION")
    fun verifyApkSignature(context: Context, apkFile: File): Boolean = runCatching {
        if (!apkFile.exists() || apkFile.length() == 0L) return false
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installed = pm.getPackageInfo(context.packageName, flags)
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        if (archive.packageName != context.packageName) return false

        val installedSigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            installed.signingInfo?.apkContentsSigners
        } else {
            installed.signatures
        }?.map { it.toByteArray().contentHashCode() }?.toSet().orEmpty()

        val archiveSigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.signingInfo?.apkContentsSigners
        } else {
            archive.signatures
        }?.map { it.toByteArray().contentHashCode() }?.toSet().orEmpty()

        installedSigs.isNotEmpty() && installedSigs == archiveSigs
    }.getOrDefault(false)

    suspend fun checkLatest(proxy: LocalProxyConfig?): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        val clients = buildList {
            if (proxy != null) {
                add(
                    OkHttpClient.Builder()
                        .applyLocalProxy(proxy)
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
                    val rawHtmlUrl = j.optString("html_url").ifEmpty { FALLBACK_PAGE }
                    val htmlUrl = if (isTrustedReleaseUrl(rawHtmlUrl)) rawHtmlUrl else FALLBACK_PAGE
                    val notes = j.optString("body").trim()
                    var apkUrl: String? = null
                    val assets = j.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.optJSONObject(i) ?: continue
                            val name = a.optString("name")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                val candidate = a.optString("browser_download_url").ifEmpty { null }
                                if (isTrustedReleaseUrl(candidate)) {
                                    apkUrl = candidate
                                    break
                                }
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
