package com.nodeseek.app.data.repository

import android.content.Context
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.NodeSeekApiException
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.parser.CategoryDto
import com.nodeseek.app.data.parser.ConfigPayloadDto
import com.nodeseek.app.domain.model.AccountSession
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SignInStepResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong

interface SessionSnapshotStore {
    fun load(): AccountSession?
    fun save(session: AccountSession)
    fun clear()
}

class SharedPreferencesSessionSnapshotStore(
    context: Context,
) : SessionSnapshotStore {
    private val appContext: Context = context.applicationContext ?: context
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun load(): AccountSession? = runCatching {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_SESSION_JSON, null)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        json.decodeFromString(AccountSession.serializer(), raw)
            .takeIf { it.uid > 0L && it.username.isNotBlank() }
    }.getOrNull()

    override fun save(session: AccountSession) {
        if (session.uid <= 0L) return
        runCatching {
            val raw = json.encodeToString(AccountSession.serializer(), session)
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_SESSION_JSON, raw)
                .apply()
        }
    }

    override fun clear() {
        runCatching {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACTIVE_SESSION_JSON)
                .apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "nodepulse_session_snapshot"
        private const val KEY_ACTIVE_SESSION_JSON = "active_account_session_json"
    }
}

/**
 * Concrete [SessionRepository] synchronizing authentication state from embedded HTML `__config__.user`,
 * native Turnstile/2FA sign-in, and interactive WebView cookie sessions, with optional disk snapshot
 * persistence so cold-started WorkManager background polls retain authenticated `uid` context.
 */
class SessionRepositoryImpl(
    private val apiClientProvider: () -> NodeSeekApiClient,
    private val cookieBridge: WebViewCookieBridge,
    private val sessionSnapshotStore: SessionSnapshotStore? = null,
) : SessionRepository {

    private val _sessionState = MutableStateFlow<AccountSession?>(
        sessionSnapshotStore?.load()?.takeIf { it.uid > 0L },
    )
    override val sessionState: StateFlow<AccountSession?> = _sessionState.asStateFlow()

    private val _challengeRequired = MutableStateFlow(false)
    override val challengeRequired: StateFlow<Boolean> = _challengeRequired.asStateFlow()

    private val _authVerifiedEpoch = MutableStateFlow(0L)
    override val authVerifiedEpoch: StateFlow<Long> = _authVerifiedEpoch.asStateFlow()

    private val sessionGenerationCounter = AtomicLong(0L)
    private val sessionUpdateLock = Any()
    private var lastNotifiedActiveUid: Long = (_sessionState.value?.uid ?: 0L).coerceAtLeast(0L)

    var unreadCountListener: ((Int) -> Unit)? = null
    var embeddedCategoriesListener: ((List<CategoryDto>, Long) -> Unit)? = null
    var activeUidChangedListener: ((Long) -> Unit)? = null
    var onVerifiedCallback: (() -> Unit)? = null
    var onAuthVerifiedListener: ((Long) -> Unit)? = null
    var onChallengeClearedOrAuthenticated: (() -> Unit)? = null
    var onSignedOutCallback: (() -> Unit)? = null
    var onSignedOutWithUidCallback: ((Long) -> Unit)? = null

    fun currentSessionGeneration(): Long = sessionGenerationCounter.get()

    fun bumpSessionGeneration(): Long = sessionGenerationCounter.incrementAndGet()

    internal fun hasStoredSessionCookie(): Boolean =
        cookieBridge.hasSessionCookie() || cookieBridge.hasAnyAuthCookie()

    private fun bumpAuthVerifiedEpoch() {
        _authVerifiedEpoch.update { prev -> maxOf(prev + 1L, System.currentTimeMillis()) }
        onAuthVerifiedListener?.invoke((_sessionState.value?.uid ?: 0L).coerceAtLeast(0L))
    }

    internal fun notifyAuthContextChanged() {
        bumpAuthVerifiedEpoch()
    }

    private fun updateSessionAndNotifyUid(session: AccountSession?) {
        synchronized(sessionUpdateLock) {
            _sessionState.value = session
            if (session != null && session.uid > 0L) {
                sessionSnapshotStore?.save(session)
            } else {
                sessionSnapshotStore?.clear()
            }
            val newUid = (session?.uid ?: 0L).coerceAtLeast(0L)
            if (newUid != lastNotifiedActiveUid) {
                lastNotifiedActiveUid = newUid
                activeUidChangedListener?.invoke(newUid)
            }
        }
    }

    internal fun applyOptimisticSwitchedSession(session: AccountSession) {
        bumpSessionGeneration()
        _challengeRequired.value = false
        updateSessionAndNotifyUid(session)
        unreadCountListener?.invoke(session.unreadNotificationCount)
    }

    internal fun enterGuestForAccountAddition() {
        bumpSessionGeneration()
        _challengeRequired.value = false
        updateSessionAndNotifyUid(null)
        unreadCountListener?.invoke(0)
    }

    fun onConfigPayloadObserved(
        config: ConfigPayloadDto,
        expectedGeneration: Long? = null,
    ) {
        if (expectedGeneration != null && expectedGeneration != sessionGenerationCounter.get()) {
            return
        }
        val wasChallengeActive = _challengeRequired.value
        _challengeRequired.value = false
        val session = config.user?.toDomainSession(config.enableCustomedStyle)
        updateSessionAndNotifyUid(session)
        if (wasChallengeActive || session != null) {
            onChallengeClearedOrAuthenticated?.invoke()
        }
        unreadCountListener?.invoke(session?.unreadNotificationCount ?: 0)
        val categories = config.allCategory
        if (!categories.isNullOrEmpty()) {
            embeddedCategoriesListener?.invoke(categories, session?.uid ?: 0L)
        }
    }

    fun reportChallengeRequired() {
        _challengeRequired.value = true
    }

    fun clearChallengeRequired() {
        _challengeRequired.value = false
    }

    fun updateCoinBalance(updatedCoins: Int) {
        _sessionState.update { current ->
            current?.copy(drumsticks = updatedCoins)?.also { updated ->
                sessionSnapshotStore?.save(updated)
            }
        }
    }

    override suspend fun refreshSession(): Result<AccountSession?> =
        runDomainCatching(onChallengeDetected = ::reportChallengeRequired) {
            val expectedGeneration = currentSessionGeneration()
            val config = apiClientProvider().fetchSessionConfig(notifyObserver = false)
            onConfigPayloadObserved(config, expectedGeneration = expectedGeneration)
            _sessionState.value
        }

    override suspend fun signIn(
        username: String,
        password: String,
        turnstileToken: String,
    ): Result<SignInStepResult> =
        runDomainCatching(onChallengeDetected = ::reportChallengeRequired) {
            val response = apiClientProvider().signIn(
                username = username.trim(),
                password = password,
                turnstileToken = turnstileToken.trim(),
            )
            val otpSession = response.resolvedOtpSession
            if (response.resolvedNeed2FA == true && !otpSession.isNullOrBlank()) {
                return@runDomainCatching SignInStepResult.TwoFactorRequired(otpSession)
            }
            if (!response.success) {
                throw NodeSeekApiException(response.message ?: "登录失败，请检查用户名、密码或人机验证。")
            }
            cookieBridge.flush()
            onVerifiedCallback?.invoke()
            _challengeRequired.value = false
            val gen = bumpSessionGeneration()
            val config = apiClientProvider().fetchSessionConfig(notifyObserver = false)
            onConfigPayloadObserved(config, expectedGeneration = gen)
            if (config.user == null) {
                throw NodeSeekApiException("登录状态未能同步生效，请重试或改用 WebView 官方网页登录。")
            }
            bumpAuthVerifiedEpoch()
            SignInStepResult.Authenticated
        }

    override suspend fun verifyTwoFactor(
        otpCode: String,
        otpSession: String,
    ): Result<Unit> =
        runDomainCatching(onChallengeDetected = ::reportChallengeRequired) {
            val response = apiClientProvider().verifyTwoFactor(
                otpCode = otpCode.trim(),
                otpSession = otpSession,
            )
            if (!response.success) {
                if (response.isOtpExpired) {
                    throw NodeSeekApiException(
                        message = "两步验证会话已过期，请返回重新登录。",
                        serverMessage = response.message ?: "OTP_EXPIRED_OR_NOT_EXIST",
                    )
                }
                throw NodeSeekApiException(response.message ?: "双因素验证码错误，请重试。")
            }
            cookieBridge.flush()
            onVerifiedCallback?.invoke()
            _challengeRequired.value = false
            val gen = bumpSessionGeneration()
            val config = apiClientProvider().fetchSessionConfig(notifyObserver = false)
            onConfigPayloadObserved(config, expectedGeneration = gen)
            if (config.user == null) {
                throw NodeSeekApiException("两步验证通过但登录状态未能同步生效，请重试或改用 WebView 官方网页登录。")
            }
            bumpAuthVerifiedEpoch()
        }

    override suspend fun onWebViewAuthCompleted(): Result<AccountSession?> {
        bumpSessionGeneration()
        cookieBridge.flush()
        onVerifiedCallback?.invoke()
        _challengeRequired.value = false
        onChallengeClearedOrAuthenticated?.invoke()
        val refreshed = refreshSession()
        bumpAuthVerifiedEpoch()
        return refreshed
    }

    override suspend fun onWebViewDismissed(): Result<AccountSession?> {
        val wasChallenged = _challengeRequired.value
        cookieBridge.flush()
        if (cookieBridge.hasSessionOrClearanceCookie()) {
            onVerifiedCallback?.invoke()
        }
        val refreshed = refreshSession()
        if (refreshed.isSuccess) {
            _challengeRequired.value = false
            onChallengeClearedOrAuthenticated?.invoke()
            if (wasChallenged || _sessionState.value != null) {
                bumpAuthVerifiedEpoch()
            }
        }
        return refreshed
    }

    override suspend fun signOut(): Result<Unit> {
        val remoteSignOutResult = try {
            apiClientProvider().signOut()
            Result.success(Unit)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Result.failure(t)
        }

        // Always clear local session cookies and state so HTTP 403 / Cloudflare challenge on
        // /api/account/signOut can never trap the user in a logged-in state on this device.
        cookieBridge.clearSessionCookies(includeClearance = false)
        apiClientProvider().clearTransportSessionContext()

        if (remoteSignOutResult.isSuccess) {
            val verifiedConfig = runSuspendCatching {
                apiClientProvider().fetchSessionConfig(notifyObserver = false)
            }.getOrNull()
            if (verifiedConfig?.user != null) {
                cookieBridge.clearSessionCookies(includeClearance = true)
            }
        }

        clearLocalSessionState()
        return Result.success(Unit)
    }

    override suspend fun signOutLocalOnly(): Result<Unit> {
        cookieBridge.clearSessionCookies(includeClearance = false)
        apiClientProvider().clearTransportSessionContext()
        clearLocalSessionState()
        return Result.success(Unit)
    }

    private fun clearLocalSessionState() {
        val signedOutUid = _sessionState.value?.uid ?: 0L
        bumpSessionGeneration()
        _challengeRequired.value = false
        updateSessionAndNotifyUid(null)
        unreadCountListener?.invoke(0)
        if (signedOutUid > 0L) {
            onSignedOutWithUidCallback?.invoke(signedOutUid)
        }
        onSignedOutCallback?.invoke()
    }
}
