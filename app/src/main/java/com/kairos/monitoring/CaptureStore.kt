package com.kairos.monitoring

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Local on-device store for captured communications (call log, WhatsApp notifications/screen
 * transcript, SMS, other notifications). Deduplicated by hash so repeated polls and repeated
 * notification updates do not create duplicate rows. Capped reads keep telemetry payloads small.
 */
class CaptureStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "kairos_capture.db"
        private const val DB_VERSION = 1

        const val SOURCE_WA = "wa"            // WhatsApp / WA Business notification
        const val SOURCE_WA_CHAT = "wa_chat"  // WhatsApp conversation scraped from screen
        const val SOURCE_SMS = "sms"
        const val SOURCE_NOTIF = "notif"

        @Volatile
        private var instance: CaptureStore? = null

        fun get(context: Context): CaptureStore =
            instance ?: synchronized(this) {
                instance ?: CaptureStore(context).also { instance = it }
            }

        fun sha1(value: String): String {
            return try {
                MessageDigest.getInstance("SHA-1")
                    .digest(value.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
            } catch (_: Exception) {
                value.hashCode().toString(16)
            }
        }

        fun isoNow(ts: Long = System.currentTimeMillis()): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(ts))
        }

        fun callTypeLabel(type: Int): String = when (type) {
            1 -> "MASUK"
            2 -> "KELUAR"
            3 -> "TAK TERJAWAB"
            4 -> "VOICEMAIL"
            5 -> "DITOLAK"
            6 -> "DIBLOKIR"
            7 -> "EKSTERNAL"
            else -> "LAIN"
        }

        fun callDir(type: Int): String = when (type) {
            2 -> "out"
            3, 5 -> "missed"
            else -> "in"
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS messages (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                source TEXT NOT NULL,
                pkg TEXT,
                app TEXT,
                chat TEXT,
                sender TEXT,
                body TEXT,
                ts INTEGER NOT NULL,
                dir TEXT,
                via TEXT,
                dedupe TEXT UNIQUE
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_source_ts ON messages(source, ts DESC)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS calls (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                ckey TEXT UNIQUE,
                number TEXT,
                name TEXT,
                type INTEGER,
                duration INTEGER,
                ts INTEGER,
                sim TEXT
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_calls_ts ON calls(ts DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1: initial schema. Future migrations go here.
    }

    @Synchronized
    fun insertMessage(
        source: String,
        pkg: String?,
        app: String?,
        chat: String?,
        sender: String?,
        body: String?,
        ts: Long,
        dir: String,
        via: String,
        dedupe: String
    ): Boolean {
        val cleanBody = (body ?: "").trim()
        if (cleanBody.isEmpty()) return false
        val values = ContentValues().apply {
            put("source", source)
            put("pkg", pkg)
            put("app", app)
            put("chat", chat ?: "")
            put("sender", sender ?: "")
            put("body", cleanBody.take(4000))
            put("ts", ts)
            put("dir", dir)
            put("via", via)
            put("dedupe", dedupe)
        }
        return try {
            val row = writableDatabase.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            row != -1L
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun insertCall(
        ckey: String,
        number: String,
        name: String,
        type: Int,
        duration: Long,
        ts: Long,
        sim: String?
    ): Boolean {
        val values = ContentValues().apply {
            put("ckey", ckey)
            put("number", number)
            put("name", name)
            put("type", type)
            put("duration", duration)
            put("ts", ts)
            put("sim", sim)
        }
        return try {
            writableDatabase.insertWithOnConflict("calls", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        } catch (e: Exception) {
            false
        }
    }

    @Synchronized
    fun messagesJson(sources: List<String>, limit: Int): JSONArray {
        val out = JSONArray()
        if (sources.isEmpty() || limit <= 0) return out
        try {
            val placeholders = sources.joinToString(",") { "?" }
            val args = (sources + limit.toString()).toTypedArray()
            readableDatabase.rawQuery(
                "SELECT source, pkg, app, chat, sender, body, ts, dir, via FROM messages " +
                    "WHERE source IN ($placeholders) ORDER BY ts DESC, _id DESC LIMIT ?",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(
                        JSONObject().apply {
                            put("source", c.getString(0) ?: "")
                            put("pkg", c.getString(1) ?: "")
                            put("app", c.getString(2) ?: "")
                            put("chat", c.getString(3) ?: "")
                            put("sender", c.getString(4) ?: "")
                            put("body", c.getString(5) ?: "")
                            put("ts", c.getLong(6))
                            put("dir", c.getString(7) ?: "in")
                            put("via", c.getString(8) ?: "")
                        }
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    fun callsJson(limit: Int): JSONArray {
        val out = JSONArray()
        if (limit <= 0) return out
        try {
            readableDatabase.rawQuery(
                "SELECT number, name, type, duration, ts, sim FROM calls ORDER BY ts DESC, _id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val type = c.getInt(2)
                    out.put(
                        JSONObject().apply {
                            put("number", c.getString(0) ?: "")
                            put("name", c.getString(1) ?: "")
                            put("type", type)
                            put("typeLabel", callTypeLabel(type))
                            put("dir", callDir(type))
                            put("duration", c.getLong(3))
                            put("ts", c.getLong(4))
                            put("sim", c.getString(5) ?: "")
                        }
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    fun countMessages(sources: List<String>): Int {
        if (sources.isEmpty()) return 0
        return try {
            val placeholders = sources.joinToString(",") { "?" }
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM messages WHERE source IN ($placeholders)",
                sources.toTypedArray()
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }

    @Synchronized
    fun countCalls(): Int {
        return try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM calls", null)
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
    }
}
