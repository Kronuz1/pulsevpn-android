package dev.pulsevpn.android.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

object RuleSetManager {
    const val GEOSITE_RU_TAG = "geosite-category-ru"
    const val GEOIP_RU_TAG = "geoip-ru"
    const val ADBLOCK_TAG = "geosite-category-ads-all"

    private val urls = mapOf(
        GEOSITE_RU_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-category-ru.srs",
        GEOIP_RU_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/geoip-ru.srs",
        ADBLOCK_TAG to "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/geosite-category-ads-all.srs"
    )

    private val directClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun clientsFor(proxyPort: Int?): List<OkHttpClient> = buildList {
        if (proxyPort != null) {
            add(
                OkHttpClient.Builder()
                    .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
            )
        }
        add(directClient)
    }

    fun fileFor(dir: File, tag: String): File = File(dir, "$tag.srs")

    fun statusMap(dir: File): Map<String, Boolean> =
        urls.keys.associateWith { fileFor(dir, it).let { f -> f.exists() && f.length() > 0 } }

    suspend fun downloadMissing(
        dir: File,
        includeRu: Boolean,
        includeAdblock: Boolean,
        proxyPort: Int? = null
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
            if (!target.exists() || target.length() == 0L) {
                if (downloadOne(dir, tag, proxyPort)) count++
            }
        }
        count
    }

    suspend fun updateAll(dir: File, includeAdblock: Boolean, proxyPort: Int? = null): Int =
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            var count = 0
            for (tag in listOf(GEOSITE_RU_TAG, GEOIP_RU_TAG)) {
                if (downloadOne(dir, tag, proxyPort)) count++
            }
            if (includeAdblock && downloadOne(dir, ADBLOCK_TAG, proxyPort)) count++
            count
        }

    private fun downloadOne(dir: File, tag: String, proxyPort: Int?): Boolean {
        val url = urls[tag] ?: return false
        val req = Request.Builder().url(url).header("User-Agent", "PulseVPN-Android/1.2").build()
        for (client in clientsFor(proxyPort)) {
            val ok = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val bytes = resp.body?.bytes() ?: return@use false
                    if (bytes.isEmpty()) return@use false
                    val target = fileFor(dir, tag)
                    val tmp = File(dir, "$tag.srs.tmp")
                    tmp.writeBytes(bytes)
                    tmp.renameTo(target)
                    true
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }
}
