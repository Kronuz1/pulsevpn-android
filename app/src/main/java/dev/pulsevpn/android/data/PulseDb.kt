package dev.pulsevpn.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.pulsevpn.android.model.AppSettings
import dev.pulsevpn.android.model.Protocol
import dev.pulsevpn.android.model.ProxyNode
import dev.pulsevpn.android.model.Subscription
import dev.pulsevpn.android.util.SecurityUtils
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.util.UUID

class PulseDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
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
        createNodesTableV3(db, "nodes")
        createNodesIndexes(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            migrateV1ToV2(db)
        }
        if (oldVersion < 3) {
            migrateV2ToV3(db)
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Keep data intact if possible; do not silently crash on minor schema downgrades.
    }

    private fun createNodesTableV2(db: SQLiteDatabase, tableName: String) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $tableName (
                id TEXT NOT NULL,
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
                PRIMARY KEY (id, subscription_id),
                FOREIGN KEY(subscription_id) REFERENCES subscriptions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createNodesTableV3(db: SQLiteDatabase, tableName: String) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $tableName (
                id TEXT NOT NULL,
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
                p50_ms INTEGER,
                p90_ms INTEGER,
                loss_rate REAL NOT NULL DEFAULT 0.0,
                success_rate REAL NOT NULL DEFAULT 0.0,
                score REAL NOT NULL DEFAULT 99999.0,
                fail_streak INTEGER NOT NULL DEFAULT 0,
                cooldown_until INTEGER,
                last_tested INTEGER,
                last_probe_at INTEGER,
                PRIMARY KEY (id, subscription_id),
                FOREIGN KEY(subscription_id) REFERENCES subscriptions(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createNodesIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nodes_sub ON nodes(subscription_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nodes_id ON nodes(id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_nodes_score ON nodes(alive, excluded, score)")
    }

    private fun migrateV1ToV2(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            db.execSQL("DROP TABLE IF EXISTS nodes_v2")
            createNodesTableV2(db, "nodes_v2")
            db.execSQL(
                """
                INSERT OR REPLACE INTO nodes_v2 (
                    id, subscription_id, name, protocol, server, port, country_code,
                    singbox_outbound, pinned, excluded, alive, latency_ms, jitter_ms,
                    success_rate, score, fail_streak, cooldown_until, last_tested
                )
                SELECT
                    id, subscription_id, name, protocol, server, port, country_code,
                    singbox_outbound, pinned, excluded, alive, latency_ms, jitter_ms,
                    success_rate, score, fail_streak, cooldown_until, last_tested
                FROM nodes
                """.trimIndent()
            )
            db.execSQL("DROP TABLE nodes")
            db.execSQL("ALTER TABLE nodes_v2 RENAME TO nodes")
            createNodesIndexes(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV2ToV3(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            val cols = HashSet<String>()
            db.rawQuery("PRAGMA table_info(nodes)", null).use { c ->
                while (c.moveToNext()) cols.add(c.getString(1).lowercase())
            }
            if ("p50_ms" !in cols) db.execSQL("ALTER TABLE nodes ADD COLUMN p50_ms INTEGER")
            if ("p90_ms" !in cols) db.execSQL("ALTER TABLE nodes ADD COLUMN p90_ms INTEGER")
            if ("loss_rate" !in cols) db.execSQL("ALTER TABLE nodes ADD COLUMN loss_rate REAL NOT NULL DEFAULT 0.0")
            if ("last_probe_at" !in cols) db.execSQL("ALTER TABLE nodes ADD COLUMN last_probe_at INTEGER")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun ensureStrongSecrets(settings: AppSettings): Pair<AppSettings, Boolean> {
        var updated = settings
        var changed = false
        if (updated.clashApiSecret.length < 16 || updated.clashApiSecret == DEFAULT_CLASH_SECRET) {
            updated = updated.copy(clashApiSecret = SecurityUtils.secureRandomHex(24))
            changed = true
        }
        if (updated.localProxyPassword.length < 16) {
            updated = updated.copy(localProxyPassword = SecurityUtils.secureRandomHex(24))
            changed = true
        }
        return updated to changed
    }

    @Synchronized
    fun loadSettings(): AppSettings {
        readableDatabase.rawQuery(
            "SELECT value FROM settings WHERE key = 'app_settings'",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                runCatching { json.decodeFromString<AppSettings>(raw) }.getOrNull()?.let { loaded ->
                    val (hardened, changed) = ensureStrongSecrets(loaded)
                    if (changed) saveSettings(hardened)
                    return hardened
                }
            }
        }
        val (defaults, _) = ensureStrongSecrets(AppSettings())
        saveSettings(defaults)
        return defaults
    }

    @Synchronized
    fun saveSettings(settings: AppSettings) {
        val (hardened, _) = ensureStrongSecrets(settings)
        val cv = ContentValues().apply {
            put("key", "app_settings")
            put("value", json.encodeToString(hardened))
        }
        writableDatabase.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getAutoState(key: String): String? {
        readableDatabase.rawQuery(
            "SELECT value FROM settings WHERE key = ?",
            arrayOf("auto_state:$key")
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun setAutoState(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", "auto_state:$key")
            put("value", value)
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

    /**
     * Places a problematic node (e.g. EOF storm or 0/N bank relay) into temporary cooldown
     * so instant connect, pool building, and Wave 1 failover avoid returning to it in a loop.
     */
    @Synchronized
    fun penalizeNodeCooldown(nodeId: String, cooldownUntilSec: Long) {
        writableDatabase.execSQL(
            """
            UPDATE nodes
            SET cooldown_until = MAX(COALESCE(cooldown_until, 0), ?),
                fail_streak = MAX(fail_streak, 2)
            WHERE id = ?
            """.trimIndent(),
            arrayOf(cooldownUntilSec, nodeId)
        )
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
        val p50Ms: Int?,
        val p90Ms: Int?,
        val lossRate: Double,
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
            val preservedById = HashMap<String, PreservedMetrics>()
            val preservedByEndpoint = HashMap<String, PreservedMetrics>()
            db.rawQuery(
                """
                SELECT id, protocol, server, port, name, pinned, excluded, alive, latency_ms,
                       jitter_ms, p50_ms, p90_ms, loss_rate, success_rate, score, fail_streak,
                       cooldown_until, last_tested
                FROM nodes WHERE subscription_id = ?
                """.trimIndent(),
                arrayOf(subscriptionId)
            ).use { c ->
                while (c.moveToNext()) {
                    val m = PreservedMetrics(
                        pinned = c.getInt(5),
                        excluded = c.getInt(6),
                        alive = c.getInt(7),
                        latencyMs = if (c.isNull(8)) null else c.getInt(8),
                        jitterMs = if (c.isNull(9)) null else c.getInt(9),
                        p50Ms = if (c.isNull(10)) null else c.getInt(10),
                        p90Ms = if (c.isNull(11)) null else c.getInt(11),
                        lossRate = c.getDouble(12),
                        successRate = c.getDouble(13),
                        score = c.getDouble(14),
                        failStreak = c.getInt(15),
                        cooldownUntil = if (c.isNull(16)) null else c.getLong(16),
                        lastTested = if (c.isNull(17)) null else c.getLong(17)
                    )
                    preservedById[c.getString(0)] = m
                    val epKey = "${c.getString(1)}|${c.getString(2).lowercase()}|${c.getInt(3)}|${c.getString(4)}"
                    preservedByEndpoint.putIfAbsent(epKey, m)
                }
            }

            db.delete("nodes", "subscription_id = ?", arrayOf(subscriptionId))

            for (node in newNodes) {
                val epKey = "${node.protocol.wire}|${node.server.lowercase()}|${node.port}|${node.name}"
                val prev = preservedById[node.id] ?: preservedByEndpoint[epKey]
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
                    val p50 = prev?.p50Ms ?: node.p50Ms
                    if (p50 != null) put("p50_ms", p50) else putNull("p50_ms")
                    val p90 = prev?.p90Ms ?: node.p90Ms
                    if (p90 != null) put("p90_ms", p90) else putNull("p90_ms")
                    put("loss_rate", prev?.lossRate ?: node.lossRate.toDouble())
                    put("success_rate", prev?.successRate ?: node.successRate.toDouble())
                    put("score", prev?.score ?: node.score.toDouble())
                    put("fail_streak", prev?.failStreak ?: node.failStreak)
                    val cd = prev?.cooldownUntil ?: node.cooldownUntil
                    if (cd != null) put("cooldown_until", cd) else putNull("cooldown_until")
                    val lt = prev?.lastTested ?: node.lastTested
                    if (lt != null) {
                        put("last_tested", lt)
                        put("last_probe_at", lt)
                    } else {
                        putNull("last_tested")
                        putNull("last_probe_at")
                    }
                }
                db.insertWithOnConflict("nodes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun countEnabledNodes(): Int {
        val sql = """
            SELECT COUNT(*) FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE s.enabled = 1
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun countFreshAliveNodes(minLastTestedSec: Long): Int {
        val sql = """
            SELECT COUNT(*) FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE s.enabled = 1 AND n.alive = 1 AND n.excluded = 0 AND n.last_tested >= ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(minLastTestedSec.toString())).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun countFreshAliveOutsidePool(poolIds: Collection<String>, minLastTestedSec: Long): Int {
        val base = StringBuilder(
            """
            SELECT COUNT(*) FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE s.enabled = 1 AND n.alive = 1 AND n.excluded = 0 AND n.last_tested >= ?
            """.trimIndent()
        )
        val args = mutableListOf(minLastTestedSec.toString())
        if (poolIds.isNotEmpty()) {
            val placeholders = poolIds.joinToString(",") { "?" }
            base.append(" AND n.id NOT IN ($placeholders)")
            args.addAll(poolIds)
        }
        readableDatabase.rawQuery(base.toString(), args.toTypedArray()).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private val nodeSelectCols = """
        n.id, n.subscription_id, s.name, n.name, n.protocol, n.server, n.port,
        n.country_code, n.singbox_outbound, n.pinned, n.excluded, n.alive,
        n.latency_ms, n.jitter_ms, n.p50_ms, n.p90_ms, n.loss_rate,
        n.success_rate, n.score, n.fail_streak, n.cooldown_until, n.last_tested
    """.trimIndent()

    @Synchronized
    fun listPoolCandidates(nowSec: Long, selectedNodeId: String?, limit: Int): List<ProxyNode> {
        val out = mutableListOf<ProxyNode>()
        val sql = """
            SELECT $nodeSelectCols
            FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE s.enabled = 1
              AND (
                n.id = ?
                OR (n.excluded = 0 AND (n.pinned = 1 OR n.cooldown_until IS NULL OR n.cooldown_until <= ?))
              )
            ORDER BY (n.id = ?) DESC, n.pinned DESC, n.alive DESC, n.score ASC, n.name COLLATE NOCASE ASC
            LIMIT ?
        """.trimIndent()
        val sel = selectedNodeId.orEmpty()
        readableDatabase.rawQuery(
            sql,
            arrayOf(sel, nowSec.toString(), sel, limit.coerceAtLeast(10).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(cursorToNode(c))
            }
        }
        return out
    }

    @Synchronized
    fun listNodes(onlyEnabledSubs: Boolean = true): List<ProxyNode> {
        val out = mutableListOf<ProxyNode>()
        val where = if (onlyEnabledSubs) "WHERE s.enabled = 1" else ""
        val sql = """
            SELECT $nodeSelectCols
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
    fun getNodesByIds(ids: Collection<String>): List<ProxyNode> {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) return emptyList()
        val out = mutableListOf<ProxyNode>()
        // Chunk by 400 to stay comfortably below SQLite's bind parameter limit (999)
        for (chunk in uniqueIds.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = """
                SELECT $nodeSelectCols
                FROM nodes n
                JOIN subscriptions s ON s.id = n.subscription_id
                WHERE n.id IN ($placeholders)
            """.trimIndent()
            readableDatabase.rawQuery(sql, chunk.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    out.add(cursorToNode(c))
                }
            }
        }
        return out
    }

    @Synchronized
    fun getNode(id: String): ProxyNode? {
        val sql = """
            SELECT $nodeSelectCols
            FROM nodes n
            JOIN subscriptions s ON s.id = n.subscription_id
            WHERE n.id = ?
            LIMIT 1
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(id)).use { c ->
            return if (c.moveToFirst()) cursorToNode(c) else null
        }
    }

    @Synchronized
    fun setNodeFlags(id: String, pinned: Boolean? = null, excluded: Boolean? = null, subscriptionId: String? = null) {
        val cv = ContentValues()
        pinned?.let { cv.put("pinned", if (it) 1 else 0) }
        excluded?.let { cv.put("excluded", if (it) 1 else 0) }
        if (cv.size() > 0) {
            if (subscriptionId != null) {
                writableDatabase.update("nodes", cv, "id = ? AND subscription_id = ?", arrayOf(id, subscriptionId))
            } else {
                writableDatabase.update("nodes", cv, "id = ?", arrayOf(id))
            }
        }
    }

    data class NodeStatsUpdate(
        val nodeId: String,
        val alive: Boolean,
        val latencyMs: Int?,
        val jitterMs: Int?,
        val p50Ms: Int?,
        val p90Ms: Int?,
        val lossRate: Float,
        val successRate: Float,
        val score: Float,
        val failStreak: Int,
        val cooldownUntil: Long?,
        val timestamp: Long
    )

    /** Unified single metric write path used by scanning, pool probes, and L0 keep-alive. */
    @Synchronized
    fun saveNodeStats(update: NodeStatsUpdate) {
        batchSaveNodeStats(listOf(update))
    }

    @Synchronized
    fun batchSaveNodeStats(updates: List<NodeStatsUpdate>) {
        if (updates.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stmt = db.compileStatement(
                """
                UPDATE nodes
                SET alive = ?,
                    latency_ms = ?,
                    jitter_ms = ?,
                    p50_ms = ?,
                    p90_ms = ?,
                    loss_rate = ?,
                    success_rate = ?,
                    score = ?,
                    fail_streak = ?,
                    cooldown_until = ?,
                    last_tested = ?,
                    last_probe_at = ?
                WHERE id = ?
                """.trimIndent()
            )
            for (u in updates) {
                stmt.clearBindings()
                stmt.bindLong(1, if (u.alive) 1L else 0L)
                if (u.latencyMs != null) stmt.bindLong(2, u.latencyMs.toLong()) else stmt.bindNull(2)
                if (u.jitterMs != null) stmt.bindLong(3, u.jitterMs.toLong()) else stmt.bindNull(3)
                if (u.p50Ms != null) stmt.bindLong(4, u.p50Ms.toLong()) else stmt.bindNull(4)
                if (u.p90Ms != null) stmt.bindLong(5, u.p90Ms.toLong()) else stmt.bindNull(5)
                stmt.bindDouble(6, u.lossRate.toDouble())
                stmt.bindDouble(7, u.successRate.toDouble())
                stmt.bindDouble(8, u.score.toDouble())
                stmt.bindLong(9, u.failStreak.toLong())
                if (u.cooldownUntil != null) stmt.bindLong(10, u.cooldownUntil) else stmt.bindNull(10)
                stmt.bindLong(11, u.timestamp)
                stmt.bindLong(12, u.timestamp)
                stmt.bindString(13, u.nodeId)
                stmt.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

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
        p50Ms = if (c.isNull(14)) null else c.getInt(14),
        p90Ms = if (c.isNull(15)) null else c.getInt(15),
        lossRate = c.getFloat(16),
        successRate = c.getFloat(17),
        score = c.getFloat(18),
        failStreak = c.getInt(19),
        cooldownUntil = if (c.isNull(20)) null else c.getLong(20),
        lastTested = if (c.isNull(21)) null else c.getLong(21)
    )

    companion object {
        private const val DB_NAME = "pulsevpn.db"
        private const val DB_VERSION = 3
        private const val DEFAULT_CLASH_SECRET = "pulse-android-secret"
        const val KEY_LAST_GOOD_NODE = "last_good_node"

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
