package dev.pulsevpn.android.engine

import dev.pulsevpn.android.model.DnsLeakInfo
import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.model.MultiIpCheckResult
import dev.pulsevpn.android.model.SiteCheckItem
import dev.pulsevpn.android.util.SecurityUtils.applyLocalProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

object NetworkCheck {

    suspend fun runMultiSiteCheck(proxy: LocalProxyConfig?): MultiIpCheckResult = withContext(Dispatchers.IO) {
        val builder = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)

        val viaProxy = if (proxy != null) {
            builder.applyLocalProxy(proxy)
            true
        } else {
            false
        }
        val client = builder.build()

        // IMPORTANT: PulseVPN's own UID is excluded from Android TUN (addDisallowedApplication)
        // to prevent socket loops, so when VPN is active we MUST probe DNS through the local
        // sing-box proxy (`client`) to inspect the actual tunnel DNS resolver rather than the
        // carrier's direct DNS!
        val dnsClient = client

        coroutineScope {
            val p1 = async { probeIpWho(client) }
            val p2 = async { probeIpApi(client) }
            val p3 = async { probeIpSb(client) }
            val p4 = async { probePing(client, "Cloudflare", "http://cp.cloudflare.com/generate_204") }
            val p5 = async { probePing(client, "Google / YT", "http://www.gstatic.com/generate_204") }
            val dns = async { probeDnsLeak(dnsClient) }

            val sites = listOf(p1.await(), p2.await(), p3.await(), p4.await(), p5.await())
            val primary = sites.firstOrNull { it.kind == "geoip" && it.ok && it.ip != null }
            // Average ping is computed from real ping endpoints (Cloudflare + Google/YT), not slow GeoIP APIs
            val pingLats = sites.filter { it.kind == "ping" && it.ok && it.latencyMs != null }.mapNotNull { it.latencyMs }
            val fallbackLats = sites.filter { it.ok && it.latencyMs != null }.mapNotNull { it.latencyMs }
            val lats = pingLats.ifEmpty { fallbackLats }
            val avg = if (lats.isEmpty()) null else lats.sum() / lats.size

            var dnsInfo = dns.await()
            if (viaProxy && primary?.countryCode != null && !primary.countryCode.equals("RU", ignoreCase = true)) {
                val geo = dnsInfo.resolverGeo?.lowercase().orEmpty()
                if (geo.contains("russia") || geo.contains("rostelecom") || geo.contains("megafon") ||
                    geo.contains("mts") || geo.contains("beeline") || geo.contains("yandex")
                ) {
                    dnsInfo = dnsInfo.copy(leakSuspected = true)
                }
            }

            MultiIpCheckResult(
                primaryIp = primary?.ip,
                primaryCountry = primary?.country,
                primaryCountryCode = primary?.countryCode,
                primaryCity = primary?.city,
                primaryIsp = primary?.isp,
                avgLatencyMs = avg,
                viaProxy = viaProxy,
                checkedAt = System.currentTimeMillis() / 1000,
                sites = sites,
                dnsLeak = dnsInfo
            )
        }
    }

    private fun probeIpWho(client: OkHttpClient): SiteCheckItem {
        val start = System.currentTimeMillis()
        return runCatching {
            val req = Request.Builder().url("https://ipwho.is/").header("User-Agent", "PulseVPN-Android/1.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val ms = (System.currentTimeMillis() - start).toInt()
                val j = JSONObject(resp.body?.string().orEmpty())
                val ip = j.optString("ip").ifEmpty { null }
                SiteCheckItem(
                    site = "ipwho.is",
                    kind = "geoip",
                    ok = ip != null,
                    ip = ip,
                    country = j.optString("country").ifEmpty { null },
                    countryCode = j.optString("country_code").ifEmpty { null },
                    city = j.optString("city").ifEmpty { null },
                    isp = j.optJSONObject("connection")?.optString("isp")?.ifEmpty { null },
                    latencyMs = ms
                )
            }
        }.getOrElse { SiteCheckItem("ipwho.is", "geoip", false, error = it.message) }
    }

    private fun probeIpApi(client: OkHttpClient): SiteCheckItem {
        val start = System.currentTimeMillis()
        return runCatching {
            val req = Request.Builder()
                .url("http://ip-api.com/json/?fields=status,country,countryCode,city,isp,query")
                .header("User-Agent", "PulseVPN-Android/1.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val ms = (System.currentTimeMillis() - start).toInt()
                val j = JSONObject(resp.body?.string().orEmpty())
                val ip = j.optString("query").ifEmpty { null }
                SiteCheckItem(
                    site = "ip-api.com",
                    kind = "geoip",
                    ok = ip != null,
                    ip = ip,
                    country = j.optString("country").ifEmpty { null },
                    countryCode = j.optString("countryCode").ifEmpty { null },
                    city = j.optString("city").ifEmpty { null },
                    isp = j.optString("isp").ifEmpty { null },
                    latencyMs = ms
                )
            }
        }.getOrElse { SiteCheckItem("ip-api.com", "geoip", false, error = it.message) }
    }

    private fun probeIpSb(client: OkHttpClient): SiteCheckItem {
        val start = System.currentTimeMillis()
        return runCatching {
            val req = Request.Builder().url("https://api.ip.sb/geoip").header("User-Agent", "PulseVPN-Android/1.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val ms = (System.currentTimeMillis() - start).toInt()
                val j = JSONObject(resp.body?.string().orEmpty())
                val ip = j.optString("ip").ifEmpty { null }
                SiteCheckItem(
                    site = "ip.sb",
                    kind = "geoip",
                    ok = ip != null,
                    ip = ip,
                    country = j.optString("country").ifEmpty { null },
                    countryCode = j.optString("country_code").ifEmpty { null },
                    city = j.optString("city").ifEmpty { null },
                    isp = j.optString("organization").ifEmpty { j.optString("isp").ifEmpty { null } },
                    latencyMs = ms
                )
            }
        }.getOrElse { SiteCheckItem("ip.sb", "geoip", false, error = it.message) }
    }

    private fun probePing(client: OkHttpClient, label: String, url: String): SiteCheckItem {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "PulseVPN-Android/1.1")
                .header("Connection", "keep-alive")
                .build()
            // 1st request warms up keep-alive TCP/tunnel connection & DNS cache
            val t0 = System.currentTimeMillis()
            val firstMs = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 204) error("HTTP ${resp.code}")
                resp.body?.bytes()
                (System.currentTimeMillis() - t0).toInt()
            }
            // 2nd request over warm keep-alive measures true 1x RTT
            val t1 = System.currentTimeMillis()
            val warmMs = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 204) error("HTTP ${resp.code}")
                    resp.body?.bytes()
                    (System.currentTimeMillis() - t1).toInt()
                }
            }.getOrNull()
            val ms = if (warmMs != null) minOf(firstMs, warmMs) else firstMs
            SiteCheckItem(label, "ping", true, latencyMs = ms)
        }.getOrElse { SiteCheckItem(label, "ping", false, error = it.message) }
    }

    private fun probeDnsLeak(client: OkHttpClient): DnsLeakInfo {
        return runCatching {
            val token = UUID.randomUUID().toString().replace("-", "")
            val req = Request.Builder()
                .url("http://$token.edns.ip-api.com/json")
                .header("User-Agent", "PulseVPN-Android/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val dns = JSONObject(resp.body?.string().orEmpty()).optJSONObject("dns")
                val ip = dns?.optString("ip")?.ifEmpty { null }
                val geo = dns?.optString("geo")?.ifEmpty { null }
                DnsLeakInfo(ok = ip != null, resolverIp = ip, resolverGeo = geo)
            }
        }.getOrElse { DnsLeakInfo(ok = false, error = it.message) }
    }
}
