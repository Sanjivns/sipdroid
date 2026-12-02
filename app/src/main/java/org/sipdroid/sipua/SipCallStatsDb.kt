package org.sipdroid.sipua

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import java.io.File

/**
 * Local SQLite store for call duration statistics and recording metadata.
 */
class SipCallStatsDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    data class StatsSummary(
        val totalDurationSec: Long,
        val totalCalls: Int,
        val outgoingCalls: Int,
        val incomingCalls: Int,
        val missedCalls: Int,
        val recordedCalls: Int,
        val answeredCalls: Int,
    )

    data class NumberStat(
        val number: String,
        val displayName: String,
        val totalDurationSec: Long,
        val callCount: Int,
        val lastCallAt: Long,
        val recordingCount: Int,
    )

    data class CallRecording(
        val id: Long,
        val number: String,
        val displayName: String,
        val direction: Int,
        val startedAt: Long,
        val durationSec: Long,
        val path: String,
    )

    companion object {
        const val DIR_OUTGOING = 0
        const val DIR_INCOMING = 1
        const val DIR_MISSED = 2

        private const val DB_NAME = "sipdroid_stats.db"
        private const val DB_VERSION = 1
        private const val TABLE = "call_history"

        @Volatile
        private var instance: SipCallStatsDb? = null

        fun get(context: Context): SipCallStatsDb =
            instance ?: synchronized(this) {
                instance ?: SipCallStatsDb(context.applicationContext).also { instance = it }
            }

        /** Extracts user/phone part from a SIP URI or plain address. */
        fun cleanSipNumber(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val withoutScheme = when {
                trimmed.startsWith("sips:", ignoreCase = true) -> trimmed.substring(5)
                trimmed.startsWith("sip:", ignoreCase = true) -> trimmed.substring(4)
                else -> trimmed
            }
            val beforeParams = withoutScheme.substringBefore(';').substringBefore('?')
            val user = beforeParams.substringBefore('@').trim()
            return user.ifEmpty { trimmed }
        }

        /** Best-effort contact name lookup for a phone/SIP number. */
        fun resolveContactName(context: Context, number: String): String {
            if (number.isBlank()) return ""
            val fromContacts = try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(number),
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0).orEmpty().trim() else ""
                }.orEmpty()
            } catch (_: SecurityException) {
                ""
            } catch (_: Exception) {
                ""
            }
            if (fromContacts.isNotEmpty()) return fromContacts
            return resolveCachedCallLogName(context, number)
        }

        private fun resolveCachedCallLogName(context: Context, number: String): String {
            val targetDigits = number.replace(Regex("[^0-9]"), "")
            val targetTail = if (targetDigits.length >= 7) targetDigits.takeLast(10) else targetDigits
            return try {
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME),
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC",
                )?.use { cursor ->
                    var checked = 0
                    while (cursor.moveToNext() && checked < 200) {
                        checked++
                        val cachedName = cursor.getString(1).orEmpty().trim()
                        if (cachedName.isEmpty()) continue
                        val rowNumber = cursor.getString(0).orEmpty().trim()
                        if (rowNumber.equals(number.trim(), ignoreCase = true)) {
                            return@use cachedName
                        }
                        if (targetDigits.isNotEmpty()) {
                            val rowDigits = rowNumber.replace(Regex("[^0-9]"), "")
                            if (rowDigits == targetDigits) return@use cachedName
                            if (targetTail.length >= 7 &&
                                rowDigits.length >= 7 &&
                                rowDigits.takeLast(10) == targetTail
                            ) {
                                return@use cachedName
                            }
                        }
                    }
                    ""
                }.orEmpty()
            } catch (_: SecurityException) {
                ""
            } catch (_: Exception) {
                ""
            }
        }

        fun formatDuration(totalSec: Long): String {
            val sec = totalSec.coerceAtLeast(0L)
            val hours = sec / 3600L
            val minutes = (sec % 3600L) / 60L
            val seconds = sec % 60L
            return when {
                hours > 0L -> if (minutes > 0L) "${hours}h ${minutes}m" else "${hours}h"
                minutes > 0L -> "${minutes}m ${seconds}s"
                else -> "${seconds}s"
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                number TEXT NOT NULL,
                display_name TEXT NOT NULL DEFAULT '',
                direction INTEGER NOT NULL,
                started_at INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL,
                recording_path TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_call_history_started ON $TABLE(started_at)")
        db.execSQL("CREATE INDEX idx_call_history_number ON $TABLE(number)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial schema v1.
    }

    fun insertCall(
        number: String,
        displayName: String,
        direction: Int,
        startedAt: Long,
        durationSec: Long,
        recordingPath: String?,
    ) {
        val values = ContentValues().apply {
            put("number", number)
            put("display_name", displayName)
            put("direction", direction)
            put("started_at", startedAt)
            put("duration_sec", durationSec.coerceAtLeast(0L))
            if (!recordingPath.isNullOrBlank()) {
                put("recording_path", recordingPath)
            } else {
                putNull("recording_path")
            }
        }
        writableDatabase.insert(TABLE, null, values)
    }

    fun getSummary(sinceEpochMs: Long = 0L): StatsSummary {
        val sql = """
            SELECT
                COALESCE(SUM(duration_sec), 0),
                COUNT(*),
                COALESCE(SUM(CASE WHEN direction = $DIR_OUTGOING THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN direction = $DIR_INCOMING THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN direction = $DIR_MISSED THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN recording_path IS NOT NULL AND recording_path != '' THEN 1 ELSE 0 END), 0),
                COALESCE(SUM(CASE WHEN duration_sec > 0 THEN 1 ELSE 0 END), 0)
            FROM $TABLE
            WHERE direction = $DIR_OUTGOING AND started_at >= ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(sinceEpochMs.toString())).use { cursor ->
            if (cursor.moveToFirst()) {
                return StatsSummary(
                    totalDurationSec = cursor.getLong(0),
                    totalCalls = cursor.getInt(1),
                    outgoingCalls = cursor.getInt(2),
                    incomingCalls = cursor.getInt(3),
                    missedCalls = cursor.getInt(4),
                    recordedCalls = cursor.getInt(5),
                    answeredCalls = cursor.getInt(6),
                )
            }
        }
        return StatsSummary(0L, 0, 0, 0, 0, 0, 0)
    }

    fun getPerNumberStats(sinceEpochMs: Long = 0L, limit: Int = 50): List<NumberStat> {
        val result = ArrayList<NumberStat>()
        val sql = """
            SELECT
                number,
                MAX(CASE WHEN display_name != '' AND display_name != number THEN display_name ELSE '' END) AS resolved_name,
                COALESCE(SUM(duration_sec), 0) AS total_sec,
                COUNT(*) AS call_count,
                MAX(started_at) AS last_at,
                COALESCE(SUM(CASE WHEN recording_path IS NOT NULL AND recording_path != '' THEN 1 ELSE 0 END), 0) AS rec_count
            FROM $TABLE
            WHERE direction = $DIR_OUTGOING AND started_at >= ?
            GROUP BY number
            ORDER BY total_sec DESC, last_at DESC
            LIMIT ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(sinceEpochMs.toString(), limit.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    NumberStat(
                        number = cursor.getString(0),
                        displayName = cursor.getString(1).orEmpty(),
                        totalDurationSec = cursor.getLong(2),
                        callCount = cursor.getInt(3),
                        lastCallAt = cursor.getLong(4),
                        recordingCount = cursor.getInt(5),
                    ),
                )
            }
        }
        return result
    }

    fun getRecentCalls(limit: Int = 60): List<RecentCall> {
        val result = ArrayList<RecentCall>()
        val sql = """
            SELECT number, display_name, direction, started_at
            FROM $TABLE
            ORDER BY started_at DESC
            LIMIT ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(limit.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                val number = cursor.getString(0).orEmpty()
                if (number.isBlank()) continue
                val name = cursor.getString(1).orEmpty().takeIf { it.isNotBlank() && it != number }
                val type = when (cursor.getInt(2)) {
                    DIR_INCOMING -> CallLog.Calls.INCOMING_TYPE
                    DIR_MISSED -> CallLog.Calls.MISSED_TYPE
                    else -> CallLog.Calls.OUTGOING_TYPE
                }
                result.add(RecentCall(number, name, 1, type, cursor.getLong(3)))
            }
        }
        return result
    }

    fun getRecordings(limit: Int = 100): List<CallRecording> {
        val result = ArrayList<CallRecording>()
        val sql = """
            SELECT id, number, display_name, direction, started_at, duration_sec, recording_path
            FROM $TABLE
            WHERE recording_path IS NOT NULL AND recording_path != ''
            ORDER BY started_at DESC
            LIMIT ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(limit.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                val path = cursor.getString(6).orEmpty()
                val file = File(path)
                if (!file.exists() || file.length() <= 44L) continue
                val dbDuration = cursor.getLong(5)
                val duration = if (dbDuration > 0L) {
                    dbDuration
                } else {
                    ((file.length() - 44L) / 16000L).coerceAtLeast(1L)
                }
                result.add(
                    CallRecording(
                        id = cursor.getLong(0),
                        number = cursor.getString(1),
                        displayName = cursor.getString(2).orEmpty(),
                        direction = cursor.getInt(3),
                        startedAt = cursor.getLong(4),
                        durationSec = duration,
                        path = path,
                    ),
                )
            }
        }
        return result
    }

    fun deleteRecording(id: Long): Boolean {
        var path: String? = null
        readableDatabase.rawQuery(
            "SELECT recording_path FROM $TABLE WHERE id = ?",
            arrayOf(id.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) path = cursor.getString(0)
        }
        if (!path.isNullOrBlank()) {
            runCatching { File(path!!).delete() }
        }
        val values = ContentValues().apply { putNull("recording_path") }
        val updated = writableDatabase.update(TABLE, values, "id = ?", arrayOf(id.toString()))
        return updated > 0
    }
}
