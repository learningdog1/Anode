package com.nodeseek.app.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.nodeseek.app.domain.backup.BlockedUserBackupDto
import com.nodeseek.app.domain.backup.toBlockedUserBackupDto
import com.nodeseek.app.domain.model.FloorAuthor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

val Context.nodePulseBlockedUsersDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nodepulse_blocked_users_cache",
)

/**
 * Persistent local cache of blocked users used as an offline fallback for backup export
 * and updated whenever [com.nodeseek.app.domain.repository.UserRepository] fetches or mutates blocks.
 */
interface BlockedUsersCache {
    fun currentSlotUid(): Long = 0L
    suspend fun getBlockedUsers(): List<FloorAuthor>
    suspend fun getBlockedUsersForUid(uid: Long): List<FloorAuthor> = getBlockedUsers()
    fun observeBlockedUsers(): Flow<List<FloorAuthor>> = flowOf(emptyList())
    fun observeBlockedUsersForUid(uid: Long): Flow<List<FloorAuthor>> = observeBlockedUsers()
    fun peekBlockedUsersForUid(uid: Long): List<FloorAuthor> = emptyList()
    suspend fun replaceAll(users: List<FloorAuthor>)
    suspend fun replaceAllForUid(uid: Long, users: List<FloorAuthor>) = replaceAll(users)
    suspend fun mergeAll(users: List<FloorAuthor>)
    suspend fun mergeAllForUid(uid: Long, users: List<FloorAuthor>) = mergeAll(users)
    suspend fun recordBlockedByName(username: String)
    suspend fun removeByUid(uid: Long)
    suspend fun clear() {}
    suspend fun clearForUid(uid: Long) {
        clear()
    }
}

object NoOpBlockedUsersCache : BlockedUsersCache {
    override suspend fun getBlockedUsers(): List<FloorAuthor> = emptyList()
    override suspend fun replaceAll(users: List<FloorAuthor>) = Unit
    override suspend fun mergeAll(users: List<FloorAuthor>) = Unit
    override suspend fun recordBlockedByName(username: String) = Unit
    override suspend fun removeByUid(uid: Long) = Unit
}

class DataStoreBlockedUsersCache(
    private val dataStore: DataStore<Preferences>,
    private val accountUidProvider: () -> Long = { 0L },
) : BlockedUsersCache {

    constructor(
        context: Context,
        accountUidProvider: () -> Long = { 0L },
    ) : this(context.applicationContext.nodePulseBlockedUsersDataStore, accountUidProvider)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val memoryCache = ConcurrentHashMap<Long, List<FloorAuthor>>()

    private val safePreferencesFlow: Flow<Preferences> = dataStore.data.catch { exception ->
        if (exception is IOException) {
            emit(emptyPreferences())
        } else {
            throw exception
        }
    }

    private fun currentUid(): Long = accountUidProvider().coerceAtLeast(0L)

    override fun currentSlotUid(): Long = currentUid()

    private fun keyForUid(uid: Long): Preferences.Key<String> =
        stringPreferencesKey("${KEY_BLOCKED_USERS_PREFIX}$uid")

    private fun readScopedUsers(prefs: Preferences, uid: Long): List<FloorAuthor> {
        val scopedRaw = prefs[keyForUid(uid)]
        val resolved = if (scopedRaw != null) {
            decodeUsers(scopedRaw)
        } else if (uid == 0L) {
            // Only fall back to legacy global key for guest/unscoped mode so account B never inherits account A.
            decodeUsers(prefs[KEY_LEGACY_BLOCKED_USERS_JSON])
        } else {
            emptyList()
        }
        memoryCache[uid] = resolved
        return resolved
    }

    override fun peekBlockedUsersForUid(uid: Long): List<FloorAuthor> =
        memoryCache[uid.coerceAtLeast(0L)].orEmpty()

    override suspend fun getBlockedUsers(): List<FloorAuthor> =
        getBlockedUsersForUid(currentUid())

    override suspend fun getBlockedUsersForUid(uid: Long): List<FloorAuthor> {
        val targetUid = uid.coerceAtLeast(0L)
        return readScopedUsers(safePreferencesFlow.first(), targetUid)
    }

    override fun observeBlockedUsers(): Flow<List<FloorAuthor>> =
        safePreferencesFlow
            .map { prefs -> readScopedUsers(prefs, currentUid()) }
            .distinctUntilChanged()

    override fun observeBlockedUsersForUid(uid: Long): Flow<List<FloorAuthor>> {
        val targetUid = uid.coerceAtLeast(0L)
        return safePreferencesFlow
            .map { prefs -> readScopedUsers(prefs, targetUid) }
            .distinctUntilChanged()
    }

    override suspend fun replaceAll(users: List<FloorAuthor>) {
        replaceAllForUid(currentUid(), users)
    }

    override suspend fun replaceAllForUid(uid: Long, users: List<FloorAuthor>) {
        val targetUid = uid.coerceAtLeast(0L)
        val normalized = normalizeBlockedUserList(users)
        dataStore.edit { prefs ->
            prefs[keyForUid(targetUid)] = encodeUsers(normalized)
            if (targetUid == 0L) {
                prefs.remove(KEY_LEGACY_BLOCKED_USERS_JSON)
            }
        }
        memoryCache[targetUid] = normalized
    }

    override suspend fun mergeAll(users: List<FloorAuthor>) {
        mergeAllForUid(currentUid(), users)
    }

    override suspend fun mergeAllForUid(uid: Long, users: List<FloorAuthor>) {
        val incoming = normalizeBlockedUserList(users)
        if (incoming.isEmpty()) return
        val targetUid = uid.coerceAtLeast(0L)
        var mergedResult: List<FloorAuthor>? = null
        dataStore.edit { prefs ->
            val current = readScopedUsers(prefs, targetUid)
            val merged = mergeBlockedUserLists(existing = current, incoming = incoming)
            mergedResult = merged
            prefs[keyForUid(targetUid)] = encodeUsers(merged)
            if (targetUid == 0L) {
                prefs.remove(KEY_LEGACY_BLOCKED_USERS_JSON)
            }
        }
        mergedResult?.let { memoryCache[targetUid] = it }
    }

    override suspend fun recordBlockedByName(username: String) {
        val clean = username.trim().removePrefix("@").trim()
        if (clean.isEmpty()) return
        val uid = currentUid()
        var mergedResult: List<FloorAuthor>? = null
        dataStore.edit { prefs ->
            val current = readScopedUsers(prefs, uid)
            val merged = mergeBlockedUserLists(
                existing = current,
                incoming = listOf(FloorAuthor(uid = 0L, username = clean)),
            )
            mergedResult = merged
            prefs[keyForUid(uid)] = encodeUsers(merged)
            if (uid == 0L) {
                prefs.remove(KEY_LEGACY_BLOCKED_USERS_JSON)
            }
        }
        mergedResult?.let { memoryCache[uid] = it }
    }

    override suspend fun removeByUid(uid: Long) {
        if (uid <= 0L) return
        val accountUid = currentUid()
        var filteredResult: List<FloorAuthor>? = null
        dataStore.edit { prefs ->
            val current = readScopedUsers(prefs, accountUid)
            val filtered = current.filterNot { it.uid == uid }
            filteredResult = filtered
            prefs[keyForUid(accountUid)] = encodeUsers(filtered)
        }
        filteredResult?.let { memoryCache[accountUid] = it }
    }

    override suspend fun clear() {
        clearForUid(currentUid())
    }

    override suspend fun clearForUid(uid: Long) {
        val targetUid = uid.coerceAtLeast(0L)
        dataStore.edit { prefs ->
            prefs.remove(keyForUid(targetUid))
            if (targetUid == 0L) {
                prefs.remove(KEY_LEGACY_BLOCKED_USERS_JSON)
            }
        }
        memoryCache.remove(targetUid)
    }

    private fun encodeUsers(users: List<FloorAuthor>): String =
        json.encodeToString(users.map { it.toBlockedUserBackupDto() })

    private fun decodeUsers(raw: String?): List<FloorAuthor> {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = runCatching {
            json.decodeFromString<List<BlockedUserBackupDto>>(raw)
        }.getOrNull().orEmpty()
        return normalizeBlockedUserList(parsed.map { it.toDomain() })
    }

    companion object {
        private const val KEY_BLOCKED_USERS_PREFIX = "blocked_users_json_u"
        private val KEY_LEGACY_BLOCKED_USERS_JSON = stringPreferencesKey("blocked_users_json")
    }
}

class InMemoryBlockedUsersCache(
    initial: List<FloorAuthor> = emptyList(),
) : BlockedUsersCache {
    private val state = MutableStateFlow(normalizeBlockedUserList(initial))

    override suspend fun getBlockedUsers(): List<FloorAuthor> = state.value

    override fun observeBlockedUsers(): Flow<List<FloorAuthor>> = state.asStateFlow()

    override fun observeBlockedUsersForUid(uid: Long): Flow<List<FloorAuthor>> = state.asStateFlow()

    override fun peekBlockedUsersForUid(uid: Long): List<FloorAuthor> = state.value

    override suspend fun replaceAll(users: List<FloorAuthor>) {
        state.value = normalizeBlockedUserList(users)
    }

    override suspend fun mergeAll(users: List<FloorAuthor>) {
        val incoming = normalizeBlockedUserList(users)
        if (incoming.isEmpty()) return
        state.update { current ->
            mergeBlockedUserLists(existing = current, incoming = incoming)
        }
    }

    override suspend fun recordBlockedByName(username: String) {
        val clean = username.trim().removePrefix("@").trim()
        if (clean.isEmpty()) return
        mergeAll(listOf(FloorAuthor(uid = 0L, username = clean)))
    }

    override suspend fun removeByUid(uid: Long) {
        if (uid <= 0L) return
        state.update { current -> current.filterNot { it.uid == uid } }
    }

    override suspend fun clear() {
        state.value = emptyList()
    }
}

internal fun normalizeBlockedUserList(users: List<FloorAuthor>): List<FloorAuthor> {
    val result = ArrayList<FloorAuthor>(users.size)
    for (raw in users) {
        val cleanName = raw.username.trim()
        if (cleanName.isEmpty()) continue
        val clean = FloorAuthor(
            uid = raw.uid.coerceAtLeast(0L),
            username = cleanName,
            avatarUrl = raw.avatarUrl.trim(),
        )
        val existingIdx = result.indexOfFirst { existing ->
            (clean.uid > 0L && existing.uid == clean.uid) ||
                existing.username.equals(clean.username, ignoreCase = true)
        }
        if (existingIdx >= 0) {
            val prev = result[existingIdx]
            result[existingIdx] = FloorAuthor(
                uid = if (clean.uid > 0L) clean.uid else prev.uid,
                username = clean.username,
                avatarUrl = clean.avatarUrl.ifBlank { prev.avatarUrl },
            )
        } else {
            result += clean
        }
    }
    return result
}

internal fun mergeBlockedUserLists(
    existing: List<FloorAuthor>,
    incoming: List<FloorAuthor>,
): List<FloorAuthor> {
    val combined = ArrayList<FloorAuthor>(existing.size + incoming.size)
    combined.addAll(normalizeBlockedUserList(existing))
    for (user in normalizeBlockedUserList(incoming)) {
        val idx = combined.indexOfFirst { cur ->
            (user.uid > 0L && cur.uid == user.uid) ||
                cur.username.equals(user.username, ignoreCase = true)
        }
        if (idx >= 0) {
            val prev = combined[idx]
            combined[idx] = FloorAuthor(
                uid = if (prev.uid > 0L) prev.uid else user.uid,
                username = prev.username.ifBlank { user.username },
                avatarUrl = user.avatarUrl.ifBlank { prev.avatarUrl },
            )
        } else {
            combined += user
        }
    }
    return combined
}
