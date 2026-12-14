package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.util.SecurityUtils.applyLocalProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

object RuleSetManager {
    const val GEOSITE_RU_TAG = "geosite-category-ru"
    const val GEOIP_RU_TAG = "geoip-ru"
    const val ADBLOCK_TAG = "geosite-category-ads-all"

    private const val MIN_SRS_BYTES = 16
    private const val MAX_SRS_BYTES = 50 * 1024 * 1024 // 50 MB sanity bound

    private val urls = mapOf(
        GEOSITE_RU_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-category-ru.srs",
        GEOIP_RU_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-ru.srs",
        ADBLOCK_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-category-ads-all.srs"
    )

    private val directClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun clientsFor(proxy: LocalProxyConfig?): List<OkHttpClient> = buildList {
        if (proxy != null) {
            add(
                OkHttpClient.Builder()
                    .applyLocalProxy(proxy)
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
            )
        }
        add(directClient)
    }

    /**
     * Validates binary sing-box rule-set (.srs) magic header ("SRS" + supported format version 1..4)
     * and reasonable byte size to reject captive portals, HTML error pages, or truncated responses.
     */
    internal fun isValidSrsBinary(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_SRS_BYTES || bytes.size > MAX_SRS_BYTES) return false
        return bytes[0] == 'S'.code.toByte() &&
            bytes[1] == 'R'.code.toByte() &&
            bytes[2] == 'S'.code.toByte() &&
            bytes[3].toInt() in 1..4
    }

    fun fileFor(dir: File, tag: String): File = File(dir, "$tag.srs")

    fun statusMap(dir: File): Map<String, Boolean> =
        urls.keys.associateWith { fileFor(dir, it).let { f -> f.exists() && f.length() > MIN_SRS_BYTES } }

    suspend fun downloadMissing(
        dir: File,
        includeRu: Boolean,
        includeAdblock: Boolean,
        proxy: LocalProxyConfig? = null
    ): Int = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val needed = mutableListOf<String>()
        if (includeRu) {
            needed.add(GEOSITE_RU_TAG)
            needed.add(GEOIP_RU_TAG)
        }
        if (includeAdblock) {
            needed.add(ADBLOCK_TAG)
        }
        var count = 0
        for (tag in needed) {
            val target = fileFor(dir, tag)
            if (!target.exists() || target.length() < MIN_SRS_BYTES) {
                if (downloadOne(dir, tag, proxy)) count++
            }
        }
        count
    }

    suspend fun updateAll(dir: File, includeAdblock: Boolean, proxy: LocalProxyConfig? = null): Int =
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            var count = 0
            for (tag in listOf(GEOSITE_RU_TAG, GEOIP_RU_TAG)) {
                if (downloadOne(dir, tag, proxy)) count++
            }
            if (includeAdblock && downloadOne(dir, ADBLOCK_TAG, proxy)) count++
            count
        }

    private fun downloadOne(dir: File, tag: String, proxy: LocalProxyConfig?): Boolean {
        val url = urls[tag] ?: return false
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val req = Request.Builder().url(url).header("User-Agent", "PulseVPN-Android/1.4").build()
        for (client in clientsFor(proxy)) {
            val ok = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val bytes = resp.body?.bytes() ?: return@use false
                    if (!isValidSrsBinary(bytes)) return@use false
                    val target = fileFor(dir, tag)
                    val tmp = File(dir, "$tag.srs.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(target)) {
                        runCatching {
                            Files.move(
                                tmp.toPath(),
                                target.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                                StandardCopyOption.ATOMIC_MOVE
                            )
                            true
                        }.recoverCatching {
                            Files.move(
                                tmp.toPath(),
                                target.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            true
                        }.getOrElse {
                            tmp.delete()
                            false
                        }
                    } else {
                        true
                    }
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
