package com.nodeseek.app.data.local

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PersistedCheckInRecord(
    val uid: Long,
    val beijingDateIso: String,
    val gain: Int? = null,
    val order: Int? = null,
)

/**
 * Lightweight per-account check-in status store so cold-start home-screen widgets reflect
 * today's completed check-in immediately and reset cleanly once Beijing midnight rolls over.
 */
interface CheckInStatusStore {
    fun readForUid(uid: Long): PersistedCheckInRecord?
    fun write(record: PersistedCheckInRecord)
    fun clearForUid(uid: Long)
}

class SharedPreferencesCheckInStatusStore(
    private val prefs: SharedPreferences,
) : CheckInStatusStore {

    constructor(context: Context) : this(
        prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun keyForUid(uid: Long): String = "${KEY_PREFIX}$uid"

    override fun readForUid(uid: Long): PersistedCheckInRecord? {
        if (uid <= 0L) return null
        return synchronized(lock) {
            val raw = prefs.getString(keyForUid(uid), null)?.takeIf { it.isNotBlank() }
                ?: return null
            runCatching { json.decodeFromString<PersistedCheckInRecord>(raw) }
                .getOrNull()
                ?.takeIf { it.uid == uid && it.beijingDateIso.isNotBlank() }
        }
    }

    override fun write(record: PersistedCheckInRecord) {
        if (record.uid <= 0L || record.beijingDateIso.isBlank()) return
        synchronized(lock) {
            prefs.edit()
                .putString(keyForUid(record.uid), json.encodeToString(record))
                .apply()
        }
    }

    override fun clearForUid(uid: Long) {
        if (uid <= 0L) return
        synchronized(lock) {
            prefs.edit()
                .remove(keyForUid(uid))
                .apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "nodepulse_checkin_status_v1"
        private const val KEY_PREFIX = "checkin_record_u"
    }
}

class InMemoryCheckInStatusStore : CheckInStatusStore {
    private val lock = Any()
    private val records = HashMap<Long, PersistedCheckInRecord>()

    override fun readForUid(uid: Long): PersistedCheckInRecord? {
        if (uid <= 0L) return null
        return synchronized(lock) { records[uid] }
    }

    override fun write(record: PersistedCheckInRecord) {
        if (record.uid <= 0L || record.beijingDateIso.isBlank()) return
        synchronized(lock) {
            records[record.uid] = record
        }
    }

    override fun clearForUid(uid: Long) {
        if (uid <= 0L) return
        synchronized(lock) {
            records.remove(uid)
        }
    }
}
