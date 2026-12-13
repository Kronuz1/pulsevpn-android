package dev.pulsevpn.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.Subscription
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.util.UUID

class PulseDb(context: Context) : SQLiteOpenHelper(context, "pulsevpn.db", null, 1) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS subscriptions (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                auto_update INTEGER NOT NULL DEFAULT 1,
                last_updated INTEGER,
                upload_bytes INTEGER,
                download_bytes INTEGER,
                total_bytes INTEGER,
                expire_at INTEGER,
                last_error TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS nodes (
                id TEXT PRIMARY KEY,
                subscription_id TEXT NOT NULL,
                name TEXT NOT NULL,
                protocol TEXT NOT NULL,
                server TEXT NOT NULL,
                port INTEGER NOT NULL,
                country_code TEXT,
                singbox_outbound TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                excluded INTEGER NOT NULL DEFAULT 0,
                alive INTEGER NOT NULL DEFAULT 0,
                latency_ms INTEGER,
                jitter_ms INTEGER,
                success_rate REAL NOT NULL DEFAULT 0.0,
                score REAL NOT NULL DEFAULT 99999.0,
                fail_streak INTEGER NOT NULL DEFAULT 0,
                cooldown_until INTEGER,
                last_tested INTEGER,
                FOREIGN KEY(subscription_id) REFERENCES subscriptions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nodes_sub ON nodes(subscription_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nodes_score ON nodes(alive, excluded, score)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized
    fun loadSettings(): AppSettings {
        readableDatabase.rawQuery(
            "SELECT value FROM settings WHERE key = 'app_settings'",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                runCatching { json.decodeFromString<AppSettings>(raw) }.getOrNull()?.let { return it }
            }
        }
        val defaults = AppSettings(clashApiSecret = UUID.randomUUID().toString().replace("-", ""))
        saveSettings(defaults)
        return defaults
    }

    @Synchronized
    fun saveSettings(settings: AppSettings) {
        val cv = ContentValues().apply {
            put("key", "app_settings")
            put("value", json.encodeToString(settings))
        }
        writableDatabase.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun listSubscriptions(): List<Subscription> {
        val out = mutableListOf<Subscription>()
        val sql = """
            SELECT
                s.id, s.name, s.url, s.enabled, s.auto_update, s.last_updated,
                s.upload_bytes, s.download_bytes, s.total_bytes, s.expire_at, s.last_error,
                (SELECT COUNT(*) FROM nodes n WHERE n.subscription_id = s.id) as node_count,
                (SELECT COUNT(*) FROM nodes n WHERE n.subscription_id = s.id AND n.alive = 1) as alive_count
            FROM subscriptions s
            ORDER BY s.name COLLATE NOCASE ASC
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Subscription(
                        id = c.getString(0),
                        name = c.getString(1),
                        url = c.getString(2),
                        enabled = c.getInt(3) != 0,
                        autoUpdate = c.getInt(4) != 0,
                        lastUpdated = if (c.isNull(5)) null else c.getLong(5),
                        uploadBytes = if (c.isNull(6)) null else c.getLong(6),
                        downloadBytes = if (c.isNull(7)) null else c.getLong(7),
                        totalBytes = if (c.isNull(8)) null else c.getLong(8),
                        expireAt = if (c.isNull(9)) null else c.getLong(9),
                        lastError = if (c.isNull(10)) null else c.getString(10),
                        nodeCount = c.getInt(11),
                        aliveCount = c.getInt(12)
                    )
                )
            }
        }
        return out
    }

    @Synchronized
    fun findSubscriptionByUrl(rawUrl: String): Subscription? {
        val norm = normalizeSubUrl(rawUrl)
        return listSubscriptions().firstOrNull { normalizeSubUrl(it.url) == norm }
    }

    @Synchronized
    fun addSubscription(name: String, url: String, enabled: Boolean = true, autoUpdate: Boolean = true): Subscription {
        val id = UUID.randomUUID().toString()
        val cv = ContentValues().apply {
            put("id", id)
            put("name", name)
            put("url", url.trim())
            put("enabled", if (enabled) 1 else 0)
            put("auto_update", if (autoUpdate) 1 else 0)
        }
        writableDatabase.insertOrThrow("subscriptions", null, cv)
        return Subscription(id = id, name = name, url = url.trim(), enabled = enabled, autoUpdate = autoUpdate)
    }

    @Synchronized
    fun updateSubscriptionMeta(
        id: String,
        name: String? = null,
        enabled: Boolean? = null,
        autoUpdate: Boolean? = null
    ) {
        val cv = ContentValues()
        name?.let { cv.put("name", it) }
        enabled?.let { cv.put("enabled", if (it) 1 else 0) }
        autoUpdate?.let { cv.put("auto_update", if (it) 1 else 0) }
        if (cv.size() > 0) {
            writableDatabase.update("subscriptions", cv, "id = ?", arrayOf(id))
        }
    }

    @Synchronized
    fun updateSubscriptionFetchInfo(
        id: String,
        lastUpdated: Long,
        upload: Long?,
        download: Long?,
        total: Long?,
        expire: Long?,
        lastError: String?
    ) {
        val cv = ContentValues().apply {
            put("last_updated", lastUpdated)
            if (upload != null) put("upload_bytes", upload) else putNull("upload_bytes")
            if (download != null) put("download_bytes", download) else putNull("download_bytes")
            if (total != null) put("total_bytes", total) else putNull("total_bytes")
            if (expire != null) put("expire_at", expire) else putNull("expire_at")
            if (lastError != null) put("last_error", lastError) else putNull("last_error")
        }
        writableDatabase.update("subscriptions", cv, "id = ?", arrayOf(id))
    }

    @Synchronized
    fun deleteSubscription(id: String) {
        writableDatabase.delete("subscriptions", "id = ?", arrayOf(id))
    }

    @Synchronized
    fun clearAllCooldowns(): Int {
        val cv = ContentValues().apply {
            putNull("cooldown_until")
            put("fail_streak", 0)
        }
        return writableDatabase.update("nodes", cv, "cooldown_until IS NOT NULL OR fail_streak > 0", null)
    }

    @Synchronized
    fun deleteDeadNodes(): Int {
        return writableDatabase.delete("nodes", "alive = 0 AND last_tested IS NOT NULL AND pinned = 0", null)
    }

    private data class PreservedMetrics(
        val pinned: Int,
        val excluded: Int,
        val alive: Int,
        val latencyMs: Int?,
        val jitterMs: Int?,
        val successRate: Double,
        val score: Double,
        val failStreak: Int,
        val cooldownUntil: Long?,
        val lastTested: Long?
    )

    @Synchronized
    fun replaceSubscriptionNodes(subscriptionId: String, newNodes: List<ProxyNode>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val preserved = HashMap<String, PreservedMetrics>()
            db.rawQuery(
                "SELECT id, pinned, excluded, alive, latency_ms, jitter_ms, success_rate, score, fail_streak, cooldown_until, last_tested FROM nodes WHERE subscription_id = ?",
                arrayOf(subscriptionId)
            ).use { c ->
                while (c.moveToNext()) {
                    preserved[c.getString(0)] = PreservedMetrics(
                        pinned = c.getInt(1),
                        excluded = c.getInt(2),
                        alive = c.getInt(3),
                        latencyMs = if (c.isNull(4)) null else c.getInt(4),
                        jitterMs = if (c.isNull(5)) null else c.getInt(5),
                        successRate = c.getDouble(6),
                        score = c.getDouble(7),
                        failStreak = c.getInt(8),
                        cooldownUntil = if (c.isNull(9)) null else c.getLong(9),
                        lastTested = if (c.isNull(10)) null else c.getLong(10)
                    )
                }
            }

            db.delete("nodes", "subscription_id = ?", arrayOf(subscriptionId))

            for (node in newNodes) {
                val prev = preserved[node.id]
                val cv = ContentValues().apply {
                    put("id", node.id)
                    put("subscription_id", subscriptionId)
                    put("name", node.name)
                    put("protocol", node.protocol.wire)
                    put("server", node.server)
                    put("port", node.port)
                    if (node.countryCode != null) put("country_code", node.countryCode) else putNull("country_code")
                    put("singbox_outbound", node.singboxOutboundJson)
                    put("pinned", prev?.pinned ?: if (node.pinned) 1 else 0)
                    put("excluded", prev?.excluded ?: if (node.excluded) 1 else 0)
                    put("alive", prev?.alive ?: if (node.alive) 1 else 0)
                    val lat = prev?.latencyMs ?: node.latencyMs
                    if (lat != null) put("latency_ms", lat) else putNull("latency_ms")
                    val jit = prev?.jitterMs ?: node.jitterMs
                    if (jit != null) put("jitter_ms", jit) else putNull("jitter_ms")
                    put("success_rate", prev?.successRate ?: node.successRate.toDouble())
                    put("score", prev?.score ?: node.score.toDouble())
                    put("fail_streak", prev?.failStreak ?: node.failStreak)
                    val cd = prev?.cooldownUntil ?: node.cooldownUntil
                    if (cd != null) put("cooldown_until", cd) else putNull("cooldown_until")
                    val lt = prev?.lastTested ?: node.lastTested
                    if (lt != null) put("last_tested", lt) else putNull("last_tested")
                }
                db.insertWithOnConflict("nodes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun listNodes(onlyEnabledSubs: Boolean = true): List<ProxyNode> {
        val out = mutableListOf<ProxyNode>()
        val where = if (onlyEnabledSubs) "WHERE s.enabled = 1" else ""
        val sql = """
            SELECT
                n.id, n.subscription_id, s.name, n.name, n.protocol, n.server, n.port,
                n.country_code, n.singbox_outbound, n.pinned, n.excluded, n.alive,
                n.latency_ms, n.jitter_ms, n.success_rate, n.score, n.fail_streak,
                n.cooldown_until, n.last_tested
            FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            $where
            ORDER BY n.pinned DESC, n.alive DESC, n.score ASC, n.name COLLATE NOCASE ASC
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                out.add(cursorToNode(c))
            }
        }
        return out
    }

    @Synchronized
    fun getNode(id: String): ProxyNode? {
        val sql = """
            SELECT
                n.id, n.subscription_id, s.name, n.name, n.protocol, n.server, n.port,
                n.country_code, n.singbox_outbound, n.pinned, n.excluded, n.alive,
                n.latency_ms, n.jitter_ms, n.success_rate, n.score, n.fail_streak,
                n.cooldown_until, n.last_tested
            FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE n.id = ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            return if (c.moveToFirst()) cursorToNode(c) else null
        }
    }

    @Synchronized
    fun setNodeFlags(id: String, pinned: Boolean? = null, excluded: Boolean? = null) {
        val cv = ContentValues()
        pinned?.let { cv.put("pinned", if (it) 1 else 0) }
        excluded?.let { cv.put("excluded", if (it) 1 else 0) }
        if (cv.size() > 0) {
            writableDatabase.update("nodes", cv, "id = ?", arrayOf(id))
        }
    }

    @Synchronized
    fun updateNodeMetrics(
        id: String,
        alive: Boolean,
        latencyMs: Int?,
        jitterMs: Int?,
        successRate: Float,
        score: Float,
        failStreak: Int,
        cooldownUntil: Long?,
        lastTested: Long
    ) {
        val cv = ContentValues().apply {
            put("alive", if (alive) 1 else 0)
            if (latencyMs != null) put("latency_ms", latencyMs) else putNull("latency_ms")
            if (jitterMs != null) put("jitter_ms", jitterMs) else putNull("jitter_ms")
            put("success_rate", successRate.toDouble())
            put("score", score.toDouble())
            put("fail_streak", failStreak)
            if (cooldownUntil != null) put("cooldown_until", cooldownUntil) else putNull("cooldown_until")
            put("last_tested", lastTested)
        }
        writableDatabase.update("nodes", cv, "id = ?", arrayOf(id))
    }

    @Synchronized
    fun batchUpdateScanResults(results: List<ScanUpdate>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement(
                """
                UPDATE nodes
                SET alive = ?,
                    latency_ms = ?,
                    score = ?,
                    success_rate = CASE WHEN ? = 1 THEN MIN(1.0, success_rate * 0.6 + 0.4) ELSE MAX(0.0, success_rate * 0.5) END,
                    fail_streak = CASE WHEN ? = 1 THEN 0 ELSE fail_streak + 1 END,
                    last_tested = ?
                WHERE id = ?
                """.trimIndent()
            )
            for (r in results) {
                stmt.clearBindings()
                val a = if (r.alive) 1L else 0L
                stmt.bindLong(1, a)
                if (r.latencyMs != null) stmt.bindLong(2, r.latencyMs.toLong()) else stmt.bindNull(2)
                stmt.bindDouble(3, r.score.toDouble())
                stmt.bindLong(4, a)
                stmt.bindLong(5, a)
                stmt.bindLong(6, r.timestamp)
                stmt.bindString(7, r.nodeId)
                stmt.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    data class ScanUpdate(
        val nodeId: String,
        val alive: Boolean,
        val latencyMs: Int?,
        val score: Float,
        val timestamp: Long
    )

    private fun cursorToNode(c: android.database.Cursor): ProxyNode = ProxyNode(
        id = c.getString(0),
        subscriptionId = c.getString(1),
        subscriptionName = c.getString(2),
        name = c.getString(3),
        protocol = Protocol.fromWire(c.getString(4)),
        server = c.getString(5),
        port = c.getInt(6),
        countryCode = if (c.isNull(7)) null else c.getString(7),
        singboxOutboundJson = c.getString(8),
        pinned = c.getInt(9) != 0,
        excluded = c.getInt(10) != 0,
        alive = c.getInt(11) != 0,
        latencyMs = if (c.isNull(12)) null else c.getInt(12),
        jitterMs = if (c.isNull(13)) null else c.getInt(13),
        successRate = c.getFloat(14),
        score = c.getFloat(15),
        failStreak = c.getInt(16),
        cooldownUntil = if (c.isNull(17)) null else c.getLong(17),
        lastTested = if (c.isNull(18)) null else c.getLong(18)
    )

    companion object {
        fun normalizeSubUrl(raw: String): String {
            val trimmed = raw.trim()
            return runCatching {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return trimmed
                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase() ?: return trimmed
                    val port = if (uri.port != -1) ":${uri.port}" else ""
                    val path = uri.rawPath ?: ""
                    val query = uri.rawQuery?.let { "?$it" } ?: ""
                    val cleanPath = if (path == "/" && query.isEmpty()) "" else path
                    "$scheme://$host$port$cleanPath$query"
                } else trimmed
            }.getOrDefault(trimmed)
        }
    }
}
