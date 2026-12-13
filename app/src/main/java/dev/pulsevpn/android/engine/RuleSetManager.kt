package dev.pulsevpn.android.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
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

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun fileFor(dir: File, tag: String): File = File(dir, "$tag.srs")

    fun statusMap(dir: File): Map<String, Boolean> =
        urls.keys.associateWith { fileFor(dir, it).let { f -> f.exists() && f.length() > 0 } }

    suspend fun downloadMissing(dir: File, includeRu: Boolean, includeAdblock: Boolean): Int =
        withContext(Dispatchers.IO) {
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
                    if (downloadOne(dir, tag)) count++
                }
            }
            count
        }

    suspend fun updateAll(dir: File, includeAdblock: Boolean): Int = withContext(Dispatchers.IO) {
        dir.mkdirs()
        var count = 0
        for (tag in listOf(GEOSITE_RU_TAG, GEOIP_RU_TAG)) {
            if (downloadOne(dir, tag)) count++
        }
        if (includeAdblock && downloadOne(dir, ADBLOCK_TAG)) count++
        count
    }

    private fun downloadOne(dir: File, tag: String): Boolean {
        val url = urls[tag] ?: return false
        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "PulseVPN-Android/1.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val bytes = resp.body?.bytes() ?: return false
                if (bytes.isEmpty()) return false
                val target = fileFor(dir, tag)
                val tmp = File(dir, "$tag.srs.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(target)
                true
            }
        }.getOrDefault(false)
    }
}
