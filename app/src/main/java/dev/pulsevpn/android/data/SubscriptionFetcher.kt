package dev.pulsevpn.android.data

import dev.pulsevpn.android.BuildConfig
import dev.pulsevpn.android.model.LocalProxyConfig
import dev.pulsevpn.android.model.Subscription
import dev.pulsevpn.android.util.DeviceIdentity
import dev.pulsevpn.android.util.SecurityUtils
import dev.pulsevpn.android.util.SecurityUtils.applyLocalProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

data class SubRefreshSummary(
    val updated: Int,
    val failed: Int,
    val uniqueNodes: Int,
    val errors: List<String>
)

data class BulkAddSummary(
    val added: Int,
    val skippedDuplicates: Int,
    val failed: Int
)

class SubscriptionFetcher(private val db: PulseDb) {

    @Volatile
    var proxyProvider: (() -> LocalProxyConfig?)? = null

    @Volatile
    var deviceHeadersProvider: (() -> DeviceIdentity.DeviceHeaders?)? = null

    private val directClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * When VPN is connected, try the local VPN proxy FIRST (since many subscription hosts like
     * github/raw.githubusercontent are blocked directly in RU), falling back to direct if needed.
     */
    private fun buildClients(): List<OkHttpClient> {
        val proxy = proxyProvider?.invoke()
        return if (proxy != null) {
            listOf(
                OkHttpClient.Builder()
                    .applyLocalProxy(proxy)
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(12, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build(),
                directClient
            )
        } else {
            listOf(directClient)
        }
    }

    suspend fun refreshSubscriptions(
        targetIds: Set<String>? = null,
        maxConcurrency: Int = 3
    ): SubRefreshSummary = withContext(Dispatchers.IO) {
        val all = db.listSubscriptions()
        val targets = if (targetIds != null) {
            all.filter { it.id in targetIds }
        } else {
            all.filter { it.enabled }
        }

        val sem = Semaphore(maxConcurrency.coerceIn(1, 4))
        val results = coroutineScope {
            targets.map { sub ->
                async {
                    sem.withPermit {
                        sub to fetchSingle(sub)
                    }
                }
            }.awaitAll()
        }

        var updated = 0
        var failed = 0
        val errors = mutableListOf<String>()
        val now = System.currentTimeMillis() / 1000

        for ((sub, res) in results) {
            res.onSuccess { fetched ->
                if (fetched.detectedTitle != null && isPlaceholderName(sub.name, sub.url)) {
                    db.updateSubscriptionMeta(sub.id, name = fetched.detectedTitle)
                } else if (sub.name == "Автоопределение...") {
                    db.updateSubscriptionMeta(sub.id, name = fallbackHostName(sub.url))
                }
                db.replaceSubscriptionNodes(sub.id, fetched.nodes)
                db.updateSubscriptionFetchInfo(
                    id = sub.id,
                    lastUpdated = now,
                    upload = fetched.upload,
                    download = fetched.download,
                    total = fetched.total,
                    expire = fetched.expire,
                    lastError = null
                )
                updated++
            }.onFailure { err ->
                if (sub.name == "Автоопределение...") {
                    db.updateSubscriptionMeta(sub.id, name = fallbackHostName(sub.url))
                }
                val msg = SecurityUtils.redactText(err.message ?: "Ошибка сети")
                db.updateSubscriptionFetchInfo(
                    id = sub.id,
                    lastUpdated = now,
                    upload = sub.uploadBytes,
                    download = sub.downloadBytes,
                    total = sub.totalBytes,
                    expire = sub.expireAt,
                    lastError = msg
                )
                errors.add("${sub.name}: $msg")
                failed++
            }
        }

        val unique = db.countEnabledNodes()
        SubRefreshSummary(updated, failed, unique, errors)
    }

    suspend fun addSingle(name: String, url: String): Result<Subscription> = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return@withContext Result.failure(IllegalArgumentException("URL не может быть пустым"))
        val existing = db.findSubscriptionByUrl(cleanUrl)
        if (existing != null) {
            return@withContext Result.failure(IllegalStateException("Эта подписка уже добавлена («${existing.name}»)"))
        }
        val cleanName = name.trim().ifEmpty { "Автоопределение..." }
        val sub = db.addSubscription(cleanName, cleanUrl)
        refreshSubscriptions(setOf(sub.id))
        val updated = db.listSubscriptions().firstOrNull { it.id == sub.id } ?: sub
        Result.success(updated)
    }

    suspend fun addBulk(urls: List<String>): BulkAddSummary = withContext(Dispatchers.IO) {
        val existing = db.listSubscriptions()
            .mapTo(HashSet()) { PulseDb.normalizeSubUrl(it.url) }
        val addedIds = mutableSetOf<String>()
        var skipped = 0
        var failed = 0
        for (raw in urls) {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.startsWith("#")) continue
            val norm = PulseDb.normalizeSubUrl(clean)
            if (!existing.add(norm)) {
                skipped++
                continue
            }
            runCatching { db.addSubscription("Автоопределение...", clean) }
                .onSuccess { addedIds.add(it.id) }
                .onFailure { failed++ }
        }
        if (addedIds.isNotEmpty()) {
            val res = refreshSubscriptions(addedIds)
            failed += res.failed
        }
        BulkAddSummary(addedIds.size, skipped, failed)
    }

    private data class FetchedSub(
        val nodes: List<dev.pulsevpn.android.model.ProxyNode>,
        val upload: Long?,
        val download: Long?,
        val total: Long?,
        val expire: Long?,
        val detectedTitle: String?
    )

    private fun fetchSingle(sub: Subscription): Result<FetchedSub> = runCatching {
        val trimmed = sub.url.trim()
        if (trimmed.startsWith("vless://") || trimmed.startsWith("hy2://") ||
            trimmed.startsWith("hysteria2://") || trimmed.startsWith("vmess://") ||
            trimmed.startsWith("trojan://") || trimmed.startsWith("ss://") ||
            trimmed.startsWith("tuic://")
        ) {
            val nodes = Parsers.parseSubscriptionPayload(trimmed, sub.id, sub.name)
            return@runCatching FetchedSub(nodes, null, null, null, null, null)
        }

        val deviceHeaders = deviceHeadersProvider?.invoke()
        val reqBuilder = Request.Builder().url(trimmed)
        if (deviceHeaders != null) {
            reqBuilder
                .header("User-Agent", deviceHeaders.userAgent)
                .header("x-hwid", deviceHeaders.hwid)
                .header("x-device-os", deviceHeaders.deviceOs)
                .header("x-ver-os", deviceHeaders.osVersion)
                .header("x-device-model", deviceHeaders.deviceModel)
        } else {
            reqBuilder.header("User-Agent", "sing-box/1.14 PulseVPN-Android/${BuildConfig.VERSION_NAME}")
        }
        val req = reqBuilder.build()

        var lastErr: Throwable? = null
        for (client in buildClients()) {
            val attempt = runCatching {
                client.newCall(req).execute().use { resp ->
                    val maxDevicesReached = resp.header("x-hwid-max-devices-reached")
                        ?.equals("true", ignoreCase = true) == true
                    if (maxDevicesReached) {
                        throw HwidLimitException("Достигнут лимит устройств (HWID) по подписке")
                    }
                    if (!resp.isSuccessful) {
                        val errBody = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                        val lower = errBody.lowercase()
                        if (resp.code in setOf(400, 403, 422, 429) &&
                            (lower.contains("hwid") || lower.contains("device limit") || lower.contains("max devices") || lower.contains("лимит устройств"))
                        ) {
                            val msg = if (deviceHeaders == null) {
                                "Подписка требует HWID — включите «Передавать HWID» в Настройках"
                            } else {
                                "Достигнут лимит устройств (HWID) по подписке"
                            }
                            throw HwidLimitException(msg)
                        }
                        error("HTTP ${resp.code}")
                    }

                    var upload: Long? = null
                    var download: Long? = null
                    var total: Long? = null
                    var expire: Long? = null
                    resp.header("subscription-userinfo")?.split(';')?.forEach { part ->
                        val kv = part.trim().split('=', limit = 2)
                        if (kv.size == 2) {
                            val v = kv[1].trim().toLongOrNull()
                            when (kv[0].trim().lowercase()) {
                                "upload" -> upload = v
                                "download" -> download = v
                                "total" -> total = v
                                "expire" -> expire = v
                            }
                        }
                    }

                    val headerTitle = listOf("profile-title", "name-title", "profile-name", "subscription-name")
                        .firstNotNullOfOrNull { h -> resp.header(itOrNull(h))?.let { Parsers.decodeTitleValue(it) } }
                        ?: extractContentDispositionTitle(resp.header("content-disposition"))

                    val body = resp.body?.string().orEmpty()
                    val detectedTitle = headerTitle ?: Parsers.extractTitleFromBody(body)
                    val nodes = Parsers.parseSubscriptionPayload(body, sub.id, sub.name)
                    if (nodes.isEmpty()) error("Подписка не содержит поддерживаемых узлов")

                    FetchedSub(nodes, upload, download, total, expire, detectedTitle)
                }
            }
            if (attempt.isSuccess) return@runCatching attempt.getOrThrow()
            lastErr = attempt.exceptionOrNull()
            if (lastErr is HwidLimitException) throw lastErr
        }
        throw (lastErr ?: IllegalStateException("Не удалось загрузить подписку"))
    }

    private class HwidLimitException(message: String) : IllegalStateException(message)

    private fun itOrNull(s: String) = s

    private fun extractContentDispositionTitle(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        for (part in cd.split(';')) {
            val p = part.trim()
            val raw = when {
                p.startsWith("filename*=", ignoreCase = true) ->
                    p.substring(10).substringAfter("''").trim('"')
                p.startsWith("filename=", ignoreCase = true) ->
                    p.substring(9).trim('"')
                else -> null
            } ?: continue
            val decoded = Parsers.decodeTitleValue(raw)
                ?.removeSuffix(".yaml")?.removeSuffix(".yml")
                ?.removeSuffix(".json")?.removeSuffix(".txt")?.trim()
            if (!decoded.isNullOrEmpty()) return decoded
        }
        return null
    }

    private fun isPlaceholderName(name: String, url: String): Boolean {
        val t = name.trim()
        if (t.isEmpty() || t == "Новая подписка" || t == "Автоопределение..." || t.startsWith("Подписка #")) {
            return true
        }
        val host = runCatching { URI(url.trim()).host }.getOrNull()
        return host != null && t.equals(host, ignoreCase = true)
    }

    private fun fallbackHostName(url: String): String =
        runCatching { URI(url.trim()).host }.getOrNull()?.ifEmpty { null } ?: "Подписка"
}
