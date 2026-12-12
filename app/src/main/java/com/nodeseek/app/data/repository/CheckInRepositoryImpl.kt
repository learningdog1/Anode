package com.nodeseek.app.data.repository

import com.nodeseek.app.data.local.CheckInStatusStore
import com.nodeseek.app.data.local.PersistedCheckInRecord
import com.nodeseek.app.data.network.AttendanceBoardResponseDto
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.NodeSeekApiException
import com.nodeseek.app.domain.model.CheckInMember
import com.nodeseek.app.domain.model.CheckInStatus
import com.nodeseek.app.domain.model.DailyQuotaProgress
import com.nodeseek.app.domain.repository.CheckInRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate

/**
 * Concrete [CheckInRepository] managing NodeSeek daily drumstick check-ins (fixed +5 vs random),
 * 50-per-page attendance leaderboards, and daily bonus quota progress.
 */
class CheckInRepositoryImpl(
    private val apiClientProvider: () -> NodeSeekApiClient,
    private val sessionRepository: SessionRepositoryImpl,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val statusStore: CheckInStatusStore? = null,
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : CheckInRepository {

    private data class CachedPageOne(
        val uid: Long,
        val beijingDate: LocalDate,
        val fetchedAtMillis: Long,
        val status: CheckInStatus,
    )

    private data class InFlightPageOne(
        val uid: Long,
        val generation: Long,
        val execution: SingleFlightExecution<CheckInStatus>,
    )

    private val checkInMutex = Mutex()
    private val cacheLock = Any()
    private var cacheGeneration: Long = 0L
    private var cachedPageOne: CachedPageOne? = null
    private var inFlightPageOne: InFlightPageOne? = null

    private val _checkInStatus = MutableStateFlow<CheckInStatus?>(null)
    override val checkInStatus: StateFlow<CheckInStatus?> = _checkInStatus.asStateFlow()

    override fun clearCachedStatus() {
        synchronized(cacheLock) {
            cacheGeneration += 1L
            cachedPageOne = null
            inFlightPageOne = null
            _checkInStatus.value = null
        }
    }

    override fun clearPersistedStatusForUid(uid: Long) {
        if (uid <= 0L) return
        statusStore?.clearForUid(uid)
        synchronized(cacheLock) {
            if (cachedPageOne?.uid == uid) {
                cachedPageOne = null
                _checkInStatus.value = null
            }
        }
    }

    override fun resolvePersistedStatusForDate(uid: Long, todayBeijingIso: String): CheckInStatus? {
        if (uid <= 0L || todayBeijingIso.isBlank()) return null
        val inMemory = synchronized(cacheLock) {
            val cached = cachedPageOne
            if (cached != null && cached.uid == uid) {
                if (cached.beijingDate.toString() == todayBeijingIso) {
                    cached.status
                } else {
                    // Beijing midnight rolled over: evict stale yesterday snapshot immediately.
                    cachedPageOne = null
                    if ((sessionRepository.sessionState.value?.uid ?: 0L) == uid) {
                        _checkInStatus.value = null
                    }
                    null
                }
            } else {
                null
            }
        }
        if (inMemory != null) return inMemory

        val persisted = statusStore?.readForUid(uid) ?: return null
        if (persisted.beijingDateIso == todayBeijingIso) {
            val restored = CheckInStatus(
                hasCheckedInToday = true,
                todayGain = persisted.gain,
                todayOrder = persisted.order,
            )
            synchronized(cacheLock) {
                if ((sessionRepository.sessionState.value?.uid ?: 0L) == uid && _checkInStatus.value == null) {
                    _checkInStatus.value = restored
                }
            }
            return restored
        }

        // Persisted snapshot belongs to an earlier Beijing date -> clear so widget resets to pending.
        statusStore.clearForUid(uid)
        synchronized(cacheLock) {
            if ((sessionRepository.sessionState.value?.uid ?: 0L) == uid) {
                cachedPageOne = null
                _checkInStatus.value = null
            }
        }
        return null
    }

    private fun persistCheckInOutcome(uid: Long, beijingDate: LocalDate, status: CheckInStatus) {
        val store = statusStore ?: return
        if (uid <= 0L) return
        if (status.hasCheckedInToday) {
            store.write(
                PersistedCheckInRecord(
                    uid = uid,
                    beijingDateIso = beijingDate.toString(),
                    gain = status.todayGain,
                    order = status.todayOrder,
                ),
            )
        } else {
            store.clearForUid(uid)
        }
    }

    private fun currentBeijingDate(nowMillis: Long = clockMillis()): LocalDate =
        Instant.ofEpochMilli(nowMillis)
            .atZone(AttendanceBoardResponseDto.BEIJING_ZONE)
            .toLocalDate()

    override suspend fun getCheckInBoard(page: Int, forceRefresh: Boolean): Result<CheckInStatus> {
        val safePage = page.coerceAtLeast(1)
        val uid = sessionRepository.sessionState.value?.uid ?: 0L
        val now = clockMillis()
        val todayBeijing = currentBeijingDate(now)

        if (safePage != 1) {
            return runDomainCatching(onChallengeDetected = sessionRepository::reportChallengeRequired) {
                val board = apiClientProvider().getAttendanceBoard(safePage)
                board.toDomainStatus(
                    page = safePage,
                    currentUid = uid,
                    todayBeijing = todayBeijing,
                    actionMessage = null,
                )
            }
        }

        val execution: SingleFlightExecution<CheckInStatus> = synchronized(cacheLock) {
            val existingCache = cachedPageOne
            if (existingCache != null &&
                (existingCache.uid != uid || existingCache.beijingDate != todayBeijing)
            ) {
                cachedPageOne = null
                _checkInStatus.value = null
            }
            if (uid <= 0L) {
                _checkInStatus.value = null
            }
            val validCache = cachedPageOne
            val startGeneration = cacheGeneration

            if (!forceRefresh &&
                validCache != null &&
                validCache.uid == uid &&
                validCache.beijingDate == todayBeijing &&
                (now - validCache.fetchedAtMillis) in 0L until PAGE_ONE_CACHE_TTL_MS
            ) {
                if (uid > 0L && (sessionRepository.sessionState.value?.uid ?: 0L) == uid) {
                    _checkInStatus.value = validCache.status
                }
                return Result.success(validCache.status)
            }

            val existingInFlight = inFlightPageOne
            if (existingInFlight != null &&
                existingInFlight.uid == uid &&
                existingInFlight.generation == startGeneration &&
                existingInFlight.execution.tryAddWaiter()
            ) {
                existingInFlight.execution
            } else {
                lateinit var entry: InFlightPageOne
                val created = SingleFlightExecution(
                    scope = backgroundScope,
                    onFinished = {
                        synchronized(cacheLock) {
                            if (inFlightPageOne === entry) {
                                inFlightPageOne = null
                            }
                        }
                    },
                ) {
                    runDomainCatching(onChallengeDetected = sessionRepository::reportChallengeRequired) {
                        val board = apiClientProvider().getAttendanceBoard(1)
                        val fetchedAt = clockMillis()
                        val liveUid = sessionRepository.sessionState.value?.uid ?: 0L
                        val parseUid = if (uid > 0L) uid else liveUid
                        val resolvedDate = currentBeijingDate(fetchedAt)
                        board.toDomainStatus(
                            page = 1,
                            currentUid = parseUid,
                            todayBeijing = resolvedDate,
                            actionMessage = null,
                        ).also { status ->
                            var persistedUid: Long? = null
                            synchronized(cacheLock) {
                                val currentLiveUid = sessionRepository.sessionState.value?.uid ?: 0L
                                val sessionStillMatches = cacheGeneration == startGeneration &&
                                    currentLiveUid == parseUid &&
                                    (uid <= 0L || currentLiveUid == uid)
                                if (sessionStillMatches) {
                                    cachedPageOne = CachedPageOne(
                                        uid = currentLiveUid,
                                        beijingDate = resolvedDate,
                                        fetchedAtMillis = fetchedAt,
                                        status = status,
                                    )
                                    _checkInStatus.value = if (currentLiveUid > 0L) status else null
                                    if (currentLiveUid > 0L) {
                                        persistedUid = currentLiveUid
                                    }
                                }
                            }
                            persistedUid?.let { persistCheckInOutcome(it, resolvedDate, status) }
                        }
                    }
                }
                entry = InFlightPageOne(
                    uid = uid,
                    generation = startGeneration,
                    execution = created,
                )
                inFlightPageOne = entry
                created
            }
        }

        return execution.awaitResult()
    }

    override suspend fun checkIn(randomReward: Boolean): Result<CheckInStatus> =
        checkInMutex.withLock {
            runDomainCatching(onChallengeDetected = sessionRepository::reportChallengeRequired) {
                val startGeneration = synchronized(cacheLock) {
                    cacheGeneration += 1L
                    cachedPageOne = null
                    inFlightPageOne = null
                    cacheGeneration
                }
                val uid = sessionRepository.sessionState.value?.uid ?: 0L

                val actionResp = try {
                    apiClientProvider().checkIn(random = randomReward)
                } catch (apiErr: NodeSeekApiException) {
                    if (isAlreadyCheckedInMessage(apiErr.serverMessage) ||
                        isAlreadyCheckedInMessage(apiErr.message)
                    ) {
                        val syncedBoard = runSuspendCatching {
                            apiClientProvider().getAttendanceBoard(page = 1)
                        }.getOrNull()
                        val fetchedAt = clockMillis()
                        val resolvedDate = currentBeijingDate(fetchedAt)
                        val liveUid = sessionRepository.sessionState.value?.uid ?: 0L
                        val parseUid = if (uid > 0L) uid else liveUid
                        val actionMsg = apiErr.serverMessage ?: apiErr.message
                        val fallbackGain = extractGainFromMessage(actionMsg)
                        val syncedStatus = if (syncedBoard != null) {
                            syncedBoard.toDomainStatus(
                                page = 1,
                                currentUid = parseUid,
                                todayBeijing = resolvedDate,
                                actionMessage = actionMsg,
                                fallbackGain = fallbackGain,
                                assumeCheckedIn = parseUid > 0L || uid <= 0L,
                            )
                        } else {
                            CheckInStatus(
                                hasCheckedInToday = true,
                                todayGain = fallbackGain,
                                todayOrder = null,
                                totalCheckedInUsers = 0,
                                leaderboard = emptyList(),
                                hasNextPage = false,
                                message = actionMsg?.takeIf { it.isNotBlank() } ?: "今日已完成签到",
                            )
                        }
                        var persistedUid: Long? = null
                        synchronized(cacheLock) {
                            val currentLiveUid = sessionRepository.sessionState.value?.uid ?: 0L
                            val sessionStillMatches = cacheGeneration == startGeneration &&
                                (uid <= 0L || currentLiveUid == uid)
                            if (sessionStillMatches && (currentLiveUid > 0L || (uid <= 0L && syncedStatus.hasCheckedInToday))) {
                                cachedPageOne = CachedPageOne(
                                    uid = currentLiveUid,
                                    beijingDate = resolvedDate,
                                    fetchedAtMillis = fetchedAt,
                                    status = syncedStatus,
                                )
                                _checkInStatus.value = syncedStatus
                                if (currentLiveUid > 0L) {
                                    persistedUid = currentLiveUid
                                }
                            }
                        }
                        persistedUid?.let { persistCheckInOutcome(it, resolvedDate, syncedStatus) }
                        return@runDomainCatching syncedStatus
                    }
                    throw apiErr
                }

                actionResp.current?.let { updatedBalance ->
                    val canUpdateBalance = synchronized(cacheLock) {
                        val currentLiveUid = sessionRepository.sessionState.value?.uid ?: 0L
                        cacheGeneration == startGeneration &&
                            currentLiveUid > 0L &&
                            (uid <= 0L || currentLiveUid == uid)
                    }
                    if (canUpdateBalance) {
                        sessionRepository.updateCoinBalance(updatedBalance)
                    }
                }
                val refreshedBoard = runSuspendCatching {
                    apiClientProvider().getAttendanceBoard(page = 1)
                }.getOrNull()

                val fallbackGain = actionResp.gain ?: extractGainFromMessage(actionResp.message)
                val fetchedAt = clockMillis()
                val resolvedDate = currentBeijingDate(fetchedAt)
                val liveUid = sessionRepository.sessionState.value?.uid ?: 0L
                val parseUid = if (uid > 0L) uid else liveUid

                val resultStatus = if (refreshedBoard != null) {
                    refreshedBoard.toDomainStatus(
                        page = 1,
                        currentUid = parseUid,
                        todayBeijing = resolvedDate,
                        actionMessage = actionResp.message,
                        fallbackGain = fallbackGain,
                        assumeCheckedIn = parseUid > 0L || uid <= 0L,
                    )
                } else {
                    CheckInStatus(
                        hasCheckedInToday = true,
                        todayGain = fallbackGain,
                        todayOrder = null,
                        totalCheckedInUsers = 0,
                        leaderboard = emptyList(),
                        hasNextPage = false,
                        message = actionResp.message,
                    )
                }
                var persistedUid: Long? = null
                synchronized(cacheLock) {
                    val currentLiveUid = sessionRepository.sessionState.value?.uid ?: 0L
                    val sessionStillMatches = cacheGeneration == startGeneration &&
                        (uid <= 0L || currentLiveUid == uid)
                    if (sessionStillMatches && (currentLiveUid > 0L || (uid <= 0L && resultStatus.hasCheckedInToday))) {
                        cachedPageOne = CachedPageOne(
                            uid = currentLiveUid,
                            beijingDate = resolvedDate,
                            fetchedAtMillis = fetchedAt,
                            status = resultStatus,
                        )
                        _checkInStatus.value = resultStatus
                        if (currentLiveUid > 0L) {
                            persistedUid = currentLiveUid
                        }
                    }
                }
                persistedUid?.let { persistCheckInOutcome(it, resolvedDate, resultStatus) }
                resultStatus
            }
        }

    override suspend fun getDailyProgress(): Result<DailyQuotaProgress> =
        runDomainCatching(onChallengeDetected = sessionRepository::reportChallengeRequired) {
            val dto = apiClientProvider().getDailyProgress()
            DailyQuotaProgress(
                postBonusEarned = dto.postBonusCount,
                maxPostBonus = dto.maxPostBonusCount,
                replyBonusEarned = dto.commentBonusCount,
                maxReplyBonus = dto.maxCommentBonusCount,
                freeDrumsticksUsed = dto.freeLikeUsed,
                maxFreeDrumsticks = dto.maxFreeLike,
            )
        }

    private fun AttendanceBoardResponseDto.toDomainStatus(
        page: Int,
        currentUid: Long,
        todayBeijing: LocalDate,
        actionMessage: String?,
        fallbackGain: Int? = null,
        assumeCheckedIn: Boolean = false,
    ): CheckInStatus {
        val baseRank = (page - 1) * PAGE_SIZE
        val members = list.mapIndexed { index, item ->
            CheckInMember(
                rank = baseRank + index + 1,
                uid = item.memberId,
                username = item.memberName,
                gain = item.gain,
                avatarUrl = avatarUrlForUid(item.memberId),
            )
        }

        if (currentUid <= 0L && !assumeCheckedIn) {
            return CheckInStatus(
                hasCheckedInToday = false,
                todayGain = null,
                todayOrder = null,
                totalCheckedInUsers = total,
                leaderboard = members,
                hasNextPage = page * PAGE_SIZE < total,
                message = actionMessage ?: message,
            )
        }

        val memberMatches = record?.memberId == null ||
            record.memberId <= 0L ||
            currentUid <= 0L ||
            record.memberId == currentUid
        val recordDate = AttendanceBoardResponseDto.parseBeijingLocalDate(record?.createdAt)
        val dateMatches = recordDate == null || recordDate == todayBeijing
        val validBoardRecord = hasCheckedInToday && memberMatches && dateMatches

        val selfInFirstPage = if (page == 1 && currentUid > 0L) {
            members.firstOrNull { it.uid == currentUid }
        } else {
            null
        }

        val resolvedCheckedIn = assumeCheckedIn || validBoardRecord || (selfInFirstPage != null)
        val resolvedGain = if (resolvedCheckedIn) {
            (if (validBoardRecord) record?.gain else null)
                ?: selfInFirstPage?.gain
                ?: fallbackGain
        } else {
            null
        }
        val resolvedOrder = if (resolvedCheckedIn) {
            (if (validBoardRecord) order else null)
                ?: selfInFirstPage?.rank
                ?: (if (assumeCheckedIn) order else null)
        } else {
            null
        }

        return CheckInStatus(
            hasCheckedInToday = resolvedCheckedIn,
            todayGain = resolvedGain,
            todayOrder = resolvedOrder,
            totalCheckedInUsers = total,
            leaderboard = members,
            hasNextPage = page * PAGE_SIZE < total,
            message = actionMessage ?: message,
        )
    }

    companion object {
        private const val PAGE_SIZE = 50
        private const val PAGE_ONE_CACHE_TTL_MS = 15_000L
        private val GAIN_MESSAGE_REGEX = Regex("""(?:获得|\+)\s*(\d+)\s*个?鸡腿""")

        internal fun isAlreadyCheckedInMessage(msg: String?): Boolean {
            if (msg.isNullOrBlank()) return false
            val lower = msg.lowercase()
            return msg.contains("已完成签到") ||
                msg.contains("已签到") ||
                msg.contains("已经签到") ||
                msg.contains("今天已签") ||
                msg.contains("今日已签") ||
                msg.contains("重复签到") ||
                (msg.contains("签到") && (msg.contains("重复") || msg.contains("已经"))) ||
                (lower.contains("already") &&
                    (lower.contains("check") || lower.contains("sign") || lower.contains("attend")))
        }

        internal fun extractGainFromMessage(msg: String?): Int? {
            if (msg.isNullOrBlank()) return null
            return GAIN_MESSAGE_REGEX.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
    }
}
