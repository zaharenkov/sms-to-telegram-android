package ru.smsforward.telegram

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.CopyOnWriteArraySet

internal data class LinkChallenge(val nonce: String, val createdAt: Long) {
    val expiresAt: Long get() = createdAt + 5 * 60_000
    fun isValid(now: Long) = now in createdAt until expiresAt
    fun url(bot: Bot) = "https://t.me/${bot.username}?start=$nonce"
}

internal data class Config(
    val version: Long = 0,
    val token: String = "",
    val bot: Bot? = null,
    val recipient: Recipient? = null,
    val confirmed: Boolean = false,
    val enabled: Boolean = false,
    val all: Boolean = false,
    val allowed: Set<String> = emptySet(),
    val enabledAt: Long = 0,
    val link: LinkChallenge? = null,
    val verificationPhrase: String? = null,
    val webProxy: WebProxy? = null,
    val useWebProxy: Boolean = false,
    val smsContent: SmsContent = SmsContent.ORDINARY,
    val excluded: Set<String> = emptySet(),
    val autoDelete: Boolean = false
) {
    fun changesDestination(other: Config): Boolean = token != other.token || recipient?.id != other.recipient?.id
}

internal data class QueuedSms(
    val id: Long,
    val received: Long,
    val sender: String,
    val body: String,
    val header: String,
    val part: Int,
    val attempts: Int,
    val due: Long,
    val uncertain: Boolean,
    val footer: Boolean = false
)

internal data class RecentSender(val name: String, val received: Long)

internal data class QueueStatus(
    val pending: Long,
    val lastSuccess: Long?,
    val lastError: Failure?,
    val losses: Map<Failure, Long>
)

internal class KeyUnavailable : Exception()

internal class ForwardStore(context: Context, databaseName: String = "forward.db") :
    SQLiteOpenHelper(context, databaseName, null, 2) {
    private val keys = DeviceKeys(databaseName)
    val observers = CopyOnWriteArraySet<() -> Unit>()

    override fun onConfigure(db: SQLiteDatabase) {
        db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE configuration (id INTEGER PRIMARY KEY CHECK(id=1), payload BLOB NOT NULL)")
        db.execSQL(
            """CREATE TABLE pending (
                id INTEGER PRIMARY KEY AUTOINCREMENT, received INTEGER NOT NULL,
                payload BLOB NOT NULL, part INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0, due INTEGER NOT NULL DEFAULT 0,
                uncertain INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL("CREATE TABLE fingerprints (value TEXT PRIMARY KEY, created INTEGER NOT NULL)")
        db.execSQL(
            """CREATE TABLE journal (
                id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL,
                result TEXT NOT NULL, category TEXT)"""
        )
        db.execSQL("CREATE TABLE losses (category TEXT PRIMARY KEY, count INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE last_state (name TEXT PRIMARY KEY, value TEXT NOT NULL)")
        createHistoryTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        createHistoryTables(db)
    }

    private fun createHistoryTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE recent_senders (identity TEXT PRIMARY KEY, received INTEGER NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE TABLE sent_messages (id INTEGER PRIMARY KEY, sent INTEGER NOT NULL, due INTEGER NOT NULL, manual INTEGER NOT NULL DEFAULT 0)")
    }

    private inline fun <T> transaction(action: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        var committed = false
        try {
            return action(db).also {
                db.setTransactionSuccessful()
                committed = true
            }
        } finally {
            db.endTransaction()
            if (committed) observers.forEach { it() }
        }
    }

    private inline fun <T> crypto(action: () -> T): T {
        try {
            return action()
        } catch (_: GeneralSecurityException) {
            throw KeyUnavailable()
        } catch (_: ProviderException) {
            throw KeyUnavailable()
        } catch (_: IllegalStateException) {
            throw KeyUnavailable()
        } catch (_: java.io.IOException) {
            throw KeyUnavailable()
        }
    }

    fun config(): Config = readConfig(readableDatabase)

    private fun readConfig(db: SQLiteDatabase): Config {
        val blob = db.rawQuery("SELECT payload FROM configuration WHERE id=1", null).use {
            if (it.moveToFirst()) it.getBlob(0) else return Config()
        }
        val json = JSONObject(crypto { keys.decrypt(blob, "configuration") })
        val allowed = json.getJSONArray("allowed")
        val id = json.optLong("chat", 0L)
        val username = json.optString("username")
        val link = json.optJSONObject("link")?.let {
            LinkChallenge(it.getString("nonce"), it.getLong("createdAt"))
        }
        return Config(
            json.getLong("version"), json.optString("token"),
            username.takeIf { it.isNotEmpty() }?.let { Bot(it, json.optString("bot")) },
            id.takeIf { it != 0L }?.let { Recipient(it, json.optString("recipient")) },
            json.optBoolean("confirmed"), json.optBoolean("enabled"), json.optBoolean("all"),
            (0 until allowed.length()).map(allowed::getString).toSet(), json.optLong("enabledAt"),
            link, json.optString("verificationPhrase").takeIf { it.isNotEmpty() },
            json.optJSONObject("webProxy")?.let(WebProxy::fromJson), json.optBoolean("useWebProxy"),
            SmsContent.entries.firstOrNull { it.name == json.optString("smsContent") } ?: SmsContent.ORDINARY,
            json.optJSONArray("excluded")?.let { entries ->
                (0 until entries.length()).map(entries::getString).toSet()
            }.orEmpty(),
            json.optBoolean("autoDelete")
        )
    }

    private fun writeConfig(db: SQLiteDatabase, config: Config) {
        val json = JSONObject().put("version", config.version).put("token", config.token)
            .put("username", config.bot?.username.orEmpty()).put("bot", config.bot?.name.orEmpty())
            .put("chat", config.recipient?.id ?: 0L).put("recipient", config.recipient?.name.orEmpty())
            .put("confirmed", config.confirmed).put("enabled", config.enabled).put("all", config.all)
            .put("allowed", JSONArray(config.allowed.toList())).put("enabledAt", config.enabledAt)
            .put("verificationPhrase", config.verificationPhrase)
            .put("webProxy", config.webProxy?.json()).put("useWebProxy", config.useWebProxy)
            .put("smsContent", config.smsContent.name)
            .put("excluded", JSONArray(config.excluded.toList())).put("autoDelete", config.autoDelete)
        config.link?.let { json.put("link", JSONObject().put("nonce", it.nonce).put("createdAt", it.createdAt)) }
        val encrypted = crypto { keys.encrypt(json.toString(), "configuration") }
        val values = ContentValues().apply {
            put("id", 1)
            put("payload", encrypted)
        }
        db.replaceOrThrow("configuration", null, values)
    }

    fun update(next: Config, clear: Boolean = false, filter: Boolean = false) = transaction { db ->
        val current = readConfig(db)
        if (current.version == 0L) crypto { keys.initialize() }
        val version = (state(db, "version")?.toLongOrNull() ?: current.version) + 1
        val destinationChanged = current.changesDestination(next)
        val config = if (destinationChanged) {
            next.copy(
                confirmed = false, enabled = false, enabledAt = 0, verificationPhrase = null,
                link = next.link.takeIf { current.token == next.token && next.recipient == null },
                webProxy = null, useWebProxy = false
            )
        } else next
        state(db, "version", version.toString())
        writeConfig(db, config.copy(version = version))
        if (clear || destinationChanged) clear(db)
        if (destinationChanged) db.delete("sent_messages", null, null)
        if (current.autoDelete && !config.autoDelete) db.execSQL("UPDATE sent_messages SET due=0 WHERE manual=0")
        if (destinationChanged || current.webProxy != config.webProxy || current.useWebProxy != config.useWebProxy ||
            !config.confirmed
        ) {
            clearWebProxyDraft(db)
        }
        if (current.token != next.token) {
            db.delete("last_state", "name IN ('rate_until','cleanup_pause_until')", null)
        }
        if (filter) {
            val rejected = mutableListOf<Long>()
            db.rawQuery("SELECT id, payload FROM pending", null).use {
                while (it.moveToNext()) {
                    val content = readPayload(it.getBlob(1))
                    if (!SmsRules.permits(
                            content.getString("sender"), content.getString("body"), next.all, next.allowed, next.smsContent,
                            next.excluded
                        )) {
                        rejected += it.getLong(0)
                    }
                }
            }
            for (id in rejected) db.delete("pending", "id=?", arrayOf(id.toString()))
        }
    }

    fun webProxyDraft(): WebProxyDraft? = state(readableDatabase, "web_proxy_draft")?.let {
        val json = JSONObject(crypto { keys.decrypt(Base64.decode(it, Base64.NO_WRAP), "web_proxy_draft") })
        WebProxyDraft.fromJson(json, if (json.has("secret")) config().webProxy else null)
    }

    fun saveWebProxyDraft(expected: Config, draft: WebProxyDraft) = transaction { db ->
        val current = readConfig(db)
        if (current.confirmed && expected.useWebProxy == current.useWebProxy &&
            !expected.changesDestination(current) && expected.webProxy == current.webProxy
        ) {
            val encrypted = crypto { keys.encrypt(draft.json().toString(), "web_proxy_draft") }
            state(db, "web_proxy_draft", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
    }

    fun clearWebProxyDraft() = transaction { clearWebProxyDraft(it) }

    private fun clearWebProxyDraft(db: SQLiteDatabase) {
        db.delete("last_state", "name='web_proxy_draft'", null)
    }

    fun reset() {
        transaction { db ->
            clear(db)
            for (table in listOf("configuration", "fingerprints", "journal", "losses", "recent_senders", "sent_messages")) {
                db.delete(table, null, null)
            }
            db.delete("last_state", "name!='version'", null)
        }
        crypto { keys.reset() }
    }

    fun clear() = transaction { clear(it) }

    fun rememberSender(sender: String, received: Long) = transaction { db ->
        val identity = Base64.encodeToString(
            crypto { keys.fingerprint(SmsRules.normalizedSender(sender).toByteArray(Charsets.UTF_8)) }, Base64.NO_WRAP
        )
        db.replaceOrThrow("recent_senders", null, ContentValues().apply {
            put("identity", identity)
            put("received", received)
            put("payload", crypto { keys.encrypt(sender, "recent_sender") })
        })
        db.execSQL("DELETE FROM recent_senders WHERE identity IN (SELECT identity FROM recent_senders ORDER BY received DESC, rowid DESC LIMIT -1 OFFSET 10)")
    }

    fun recentSenders(): List<RecentSender> = readableDatabase.rawQuery(
        "SELECT payload, received FROM recent_senders ORDER BY received DESC, rowid DESC", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(RecentSender(crypto { keys.decrypt(cursor.getBlob(0), "recent_sender") }, cursor.getLong(1)))
            }
        }
    }

    fun recordSent(receipt: SentReceipt, autoDelete: Boolean) = transaction { recordSent(it, receipt, autoDelete) }

    private fun recordSent(db: SQLiteDatabase, receipt: SentReceipt, autoDelete: Boolean) {
        trimSent(db, System.currentTimeMillis())
        db.insertWithOnConflict("sent_messages", null, ContentValues().apply {
            put("id", receipt.id)
            put("sent", receipt.sentAt)
            put("due", if (autoDelete) receipt.sentAt + SmsRules.RETENTION else 0L)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun requestCleanup(now: Long): Int = transaction { db ->
        trimSent(db, now)
        db.compileStatement(
            "UPDATE sent_messages SET due=CASE WHEN due>sent+? THEN due ELSE ? END, manual=1 WHERE manual=0"
        ).use {
            it.bindLong(1, SmsRules.RETENTION)
            it.bindLong(2, now)
            it.executeUpdateDelete()
        }
    }

    fun trimSent(now: Long) = transaction { trimSent(it, now) }

    private fun trimSent(db: SQLiteDatabase, now: Long) {
        val cutoff = arrayOf((now - 2 * SmsRules.RETENTION).toString())
        val missed = db.delete("sent_messages", "sent<=? AND due>0", cutoff)
        db.delete("sent_messages", "sent<=?", cutoff)
        if (missed > 0) event(db, "error", Failure.DELETE_EXPIRED)
    }

    private fun cleanupPause(db: SQLiteDatabase): Long = maxOf(
        state(db, "cleanup_pause_until")?.toLongOrNull() ?: 0L,
        state(db, "rate_until")?.toLongOrNull() ?: 0L
    )

    fun nextCleanup(): Long? {
        val db = readableDatabase
        return db.rawQuery("SELECT MIN(due), MIN(sent) FROM sent_messages WHERE due>0", null).use {
            if (it.moveToFirst() && !it.isNull(0)) {
                minOf(maxOf(it.getLong(0), cleanupPause(db)), it.getLong(1) + 2 * SmsRules.RETENTION)
            } else null
        }
    }

    fun dueCleanup(now: Long): List<Long> {
        val db = readableDatabase
        if (now < cleanupPause(db)) return emptyList()
        return db.rawQuery(
            "SELECT id FROM sent_messages WHERE due>0 AND due<=? AND sent>? ORDER BY sent LIMIT 100",
            arrayOf(now.toString(), (now - 2 * SmsRules.RETENTION).toString())
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
    }

    fun reserveCleanup(now: Long): Boolean = transaction { db ->
        if (now < cleanupPause(db)) return@transaction false
        state(db, "cleanup_pause_until", (now + 2000).toString())
        true
    }

    fun finishCleanup(ids: List<Long>, retryAt: Long? = null, failure: Failure? = null) = transaction { db ->
        for (id in ids) {
            val args = arrayOf(id.toString())
            if (retryAt == null) db.delete("sent_messages", "id=?", args)
            else db.update("sent_messages", ContentValues().apply { put("due", retryAt) }, "id=? AND due>0", args)
        }
        if (retryAt != null && retryAt > cleanupPause(db)) {
            state(db, "cleanup_pause_until", retryAt.toString())
        }
        event(db, if (retryAt == null) "deleted" else "error", failure)
    }

    private fun clear(db: SQLiteDatabase) {
        db.delete("pending", null, null)
    }

    fun enqueue(sms: IncomingSms, received: Long, slot: Int?, fingerprintInput: ByteArray): Boolean =
        transaction { db ->
            trimExpired(db, System.currentTimeMillis())
            val fingerprint = android.util.Base64.encodeToString(
                crypto { keys.fingerprint(fingerprintInput) }, android.util.Base64.NO_WRAP
            )
            val seen = ContentValues().apply {
                put("value", fingerprint)
                put("created", received)
            }
            if (db.insertWithOnConflict("fingerprints", null, seen, SQLiteDatabase.CONFLICT_IGNORE) == -1L) {
                return@transaction false
            }
            val content = JSONObject().put("sender", sms.sender).put("body", sms.body)
                .put("footer", SmsRules.footer(sms.sender, received, slot))
            val encrypted = crypto { keys.encrypt(content.toString(), "pending") }
            db.insertOrThrow("pending", null, ContentValues().apply {
                put("received", received)
                put("payload", encrypted)
            })
            val removed = db.delete(
                "pending", "id IN (SELECT id FROM pending ORDER BY id DESC LIMIT -1 OFFSET ${SmsRules.CAPACITY})", null
            )
            loss(db, Failure.CAPACITY, removed)
            true
        }

    private fun readPayload(payload: ByteArray): JSONObject =
        JSONObject(crypto { keys.decrypt(payload, "pending") })

    fun trimExpired(now: Long) = transaction { trimExpired(it, now) }

    private fun trimExpired(db: SQLiteDatabase, now: Long) {
        val deadline = arrayOf((now - SmsRules.RETENTION).toString())
        val removed = db.delete("pending", "received<=?", deadline)
        db.delete("fingerprints", "created<=?", deadline)
        loss(db, Failure.EXPIRED, removed)
    }

    fun first(): QueuedSms? = readableDatabase.rawQuery(
        "SELECT id, received, payload, part, attempts, due, uncertain FROM pending ORDER BY id LIMIT 1", null
    ).use {
        if (!it.moveToFirst()) return null
        val content = readPayload(it.getBlob(2))
        QueuedSms(
            it.getLong(0), it.getLong(1), content.getString("sender"), content.getString("body"),
            if (content.has("footer")) content.getString("footer") else content.getString("header"),
            it.getInt(3), it.getInt(4), it.getLong(5), it.getInt(6) != 0, content.has("footer")
        )
    }

    fun markStarted(sms: QueuedSms) = transaction { db ->
        db.update("pending", ContentValues().apply { put("uncertain", 1) }, "id=?", arrayOf(sms.id.toString()))
    }

    fun delivered(sms: QueuedSms, complete: Boolean, receipt: SentReceipt? = null, autoDelete: Boolean = false) = transaction { db ->
        receipt?.let { recordSent(db, it, autoDelete) }
        val id = arrayOf(sms.id.toString())
        if (complete) {
            if (db.delete("pending", "id=?", id) > 0) event(db, "success")
        } else {
            db.update("pending", ContentValues().apply {
                put("part", sms.part + 1)
                put("attempts", 0)
                put("due", 0)
                put("uncertain", 0)
            }, "id=?", id)
        }
    }

    fun defer(sms: QueuedSms, due: Long, failure: Failure) = transaction { db ->
        db.update("pending", ContentValues().apply {
            put("attempts", sms.attempts + 1)
            put("due", due)
            put("uncertain", 0)
        }, "id=?", arrayOf(sms.id.toString()))
        if (failure == Failure.RATE) state(db, "rate_until", due.toString())
        event(db, "error", failure)
    }

    fun drop(sms: QueuedSms, failure: Failure) = transaction { db ->
        loss(db, failure, db.delete("pending", "id=?", arrayOf(sms.id.toString())))
    }

    fun malformed() = transaction { loss(it, Failure.MALFORMED, 1) }

    fun rateUntil(): Long = state(readableDatabase, "rate_until")?.toLongOrNull() ?: 0L

    fun earliestExpiry(): Long? = readableDatabase.rawQuery("SELECT MIN(received) FROM pending", null).use {
        if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) + SmsRules.RETENTION else null
    }

    fun retry() = transaction { db ->
        db.execSQL("UPDATE pending SET due=0 WHERE due>0")
    }

    fun error(failure: Failure) = transaction { event(it, "error", failure) }

    fun status(): QueueStatus {
        val db = readableDatabase
        val count = db.rawQuery("SELECT count(*) FROM pending", null).use { it.moveToFirst(); it.getLong(0) }
        val lastSuccess = state(db, "last_success")?.toLongOrNull()
        val lastError = state(db, "last_error")?.let(Failure::valueOf)
        val losses = db.rawQuery("SELECT category, count FROM losses", null).use {
            buildMap { while (it.moveToNext()) put(Failure.valueOf(it.getString(0)), it.getLong(1)) }
        }
        return QueueStatus(count, lastSuccess, lastError, losses)
    }

    private fun loss(db: SQLiteDatabase, failure: Failure, count: Int) {
        if (count == 0) return
        db.execSQL("INSERT OR IGNORE INTO losses VALUES (?, 0)", arrayOf(failure.name))
        db.execSQL("UPDATE losses SET count=count+? WHERE category=?", arrayOf<Any>(count, failure.name))
        event(db, "loss", failure)
    }

    private fun event(db: SQLiteDatabase, result: String, failure: Failure? = null) {
        val time = System.currentTimeMillis()
        db.insertOrThrow("journal", null, ContentValues().apply {
            put("time", time)
            put("result", result)
            put("category", failure?.name)
        })
        db.execSQL("DELETE FROM journal WHERE id IN (SELECT id FROM journal ORDER BY id DESC LIMIT -1 OFFSET 100)")
        if (result == "success") state(db, "last_success", time.toString())
        if (failure != null) state(db, "last_error", failure.name)
    }

    private fun state(db: SQLiteDatabase, name: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO last_state VALUES (?, ?)", arrayOf(name, value))
    }

    private fun state(db: SQLiteDatabase, name: String): String? =
        db.rawQuery("SELECT value FROM last_state WHERE name=?", arrayOf(name)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
}
