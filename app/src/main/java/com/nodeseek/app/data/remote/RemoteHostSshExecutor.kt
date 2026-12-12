package com.nodeseek.app.data.remote

import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshJumpHostConnectionException
import com.nodeseek.app.domain.ssh.SshJumpHostCycleException
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshMultiplexedSession
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide per-VPS lock registry shared across cloud Restock and Telegram Cloud Monitor
 * gateways so concurrent operations targeting the same VPS never contend on Probe Panel
 * WebSocket terminals or trip `sshd` `MaxStartups` / OpenSSH `PerSourcePenalties`.
 */
object RemoteHostLockRegistry {
    private val serverMutexes = ConcurrentHashMap<String, Mutex>()

    fun mutexFor(serverId: String): Mutex =
        serverMutexes.computeIfAbsent(serverId.trim()) { Mutex() }
}

/**
 * Result of executing a remote command over Direct SSH (multiplexed or legacy) or Probe Panel
 * WebSocket Terminal. Always carries a non-null verified exit code; unexpected disconnects without
 * an exit status throw [IOException] rather than faking exit 0.
 */
data class RemoteExecOutcome(
    val output: String,
    val exitCode: Int,
) {
    val cleanTail: String
        get() = cleanTailRedacted()

    fun cleanTailRedacted(extraSecrets: Collection<String> = emptyList()): String =
        RemoteHostSshExecutor.redactSecrets(
            raw = RemotePosixShellSupport.stripAnsi(output)
                .replace("\r\n", "\n")
                .trim()
                .takeLast(280),
            extraSecrets = extraSecrets,
        ).ifBlank { "无输出" }
}

/**
 * Active remote host session (either single-handshake multiplexed SSH or legacy SSH/Panel Terminal)
 * passed to gateway workflow blocks.
 */
interface RemoteOperationSession {
    val supportsSftp: Boolean
    val transportLabel: String
    suspend fun exec(command: String, timeoutMillis: Long): RemoteExecOutcome
    suspend fun <T> withSftp(
        timeoutMillis: Long,
        block: suspend (SshSftpClient) -> T,
    ): T
}

/**
 * Shared remote SSH & Probe Panel Terminal execution engine for cloud daemons (`anode_restockd.py`
 * and `anode_tg_monitord.py`):
 * - Cross-module per-server serialization via [RemoteHostLockRegistry]
 * - Single-handshake SSH session multiplexing (`openMultiplexedSession`) with legacy fallback
 * - Bounded pre-auth transient handshake retry (never retrying host-key mismatch / auth failures)
 * - Automatic port-22-blocked fallback from `DIRECT_SSH` to `PANEL_TERMINAL`
 * - Strict exit status enforcement (`exitCode == null` -> [IOException], NEVER `?: 0`)
 * - Actionable localized Chinese SSH/terminal diagnostics & credential redaction
 */
class RemoteHostSshExecutor(
    private val vaultRepository: SshVaultRepository,
    private val sshTransport: SshTransport,
    private val sftpTransport: SshSftpTransport? = sshTransport as? SshSftpTransport,
    private val panelTerminalTransport: SshTransport? = null,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val commandTimeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MILLIS,
    private val multiplexedTransport: SshMultiplexedSessionTransport? =
        sshTransport as? SshMultiplexedSessionTransport,
    private val maxHandshakeRetries: Int = DEFAULT_MAX_HANDSHAKE_RETRIES,
    private val retryDelayMillis: Long = DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS,
    private val mutexProvider: (String) -> Mutex = RemoteHostLockRegistry::mutexFor,
) {

    private class AttemptHandshakeState {
        @Volatile
        var connectedOrExecuted: Boolean = false
    }

    private class AttemptExecutionException(
        val causeError: Throwable,
        val connectedOrExecuted: Boolean,
    ) : RuntimeException(causeError.message, causeError)

    suspend fun <T> withRemoteSession(
        serverId: String,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val mutex = mutexProvider(serverId.trim())
        return mutex.withLock {
            val (profile, primaryRequest) = resolveRemoteTarget(serverId)
            try {
                runWithHandshakeRetry(
                    profile = profile,
                    request = primaryRequest,
                    block = block,
                )
            } catch (attemptEx: AttemptExecutionException) {
                val primaryError = attemptEx.causeError
                val canFallbackToPanel = primaryRequest.connectionMode == SshConnectionMode.DIRECT_SSH &&
                    !attemptEx.connectedOrExecuted &&
                    profile.canDirectSsh &&
                    profile.supportsPanelTerminalProtocol &&
                    panelTerminalTransport != null &&
                    isDirectSshFallbackEligible(primaryError)

                if (canFallbackToPanel) {
                    val panelRequest = SshJumpHostResolver.buildConnectionRequest(
                        vaultRepository = vaultRepository,
                        server = profile,
                        connectionModeOverride = SshConnectionMode.PANEL_TERMINAL,
                    )
                    try {
                        return@withLock runWithHandshakeRetry(
                            profile = profile,
                            request = panelRequest,
                            block = block,
                        )
                    } catch (fallbackAttemptEx: AttemptExecutionException) {
                        val fallbackError = fallbackAttemptEx.causeError
                        if (fallbackError is CancellationException && fallbackError !is TimeoutCancellationException) {
                            throw fallbackError
                        }
                        if (fallbackError is TimeoutCancellationException) {
                            currentCoroutineContext().ensureActive()
                        }
                        val translatedDirect = translateFriendlySshError(
                            throwable = primaryError,
                            connectionMode = SshConnectionMode.DIRECT_SSH,
                        )
                        val translatedFallback = translateFriendlySshError(
                            throwable = fallbackError,
                            connectionMode = SshConnectionMode.PANEL_TERMINAL,
                        )
                        val directMsg = translatedDirect.message?.trim().orEmpty()
                        val fallbackMsg = translatedFallback.message?.trim().orEmpty()
                        throw IOException(
                            "$directMsg；自动切换「探针终端」回退仍失败：$fallbackMsg",
                            fallbackError,
                        )
                    }
                }
                throw translateFriendlySshError(
                    throwable = primaryError,
                    connectionMode = primaryRequest.connectionMode,
                )
            }
        }
    }

    suspend inline fun <T> runGatewayCall(crossinline block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (tce: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(translateFriendlySshError(tce))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun readOptionalRemoteText(
        client: SshSftpClient,
        remotePath: String,
        tailIfLarger: Boolean,
        maxBytes: Long = MAX_REMOTE_STATE_BYTES,
    ): String? {
        return try {
            client.readTextPreview(
                remotePath = remotePath,
                maxBytes = maxBytes,
                tailIfLarger = tailIfLarger,
            ).text
        } catch (sftpEx: SshSftpException) {
            if (sftpEx.code == SshSftpErrorCode.NOT_FOUND) {
                null
            } else {
                throw sftpEx
            }
        }
    }

    private suspend fun <T> runWithHandshakeRetry(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val retries = maxHandshakeRetries.coerceAtLeast(0)
        var attempt = 0
        while (true) {
            val handshakeState = AttemptHandshakeState()
            try {
                return executeSingleAttempt(
                    profile = profile,
                    request = request,
                    handshakeState = handshakeState,
                    block = block,
                )
            } catch (t: Throwable) {
                if (t is CancellationException && t !is TimeoutCancellationException) {
                    throw t
                }
                if (t is TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                val canRetry = !handshakeState.connectedOrExecuted &&
                    attempt < retries &&
                    isTransientHandshakeFailure(t)
                if (canRetry) {
                    attempt++
                    if (retryDelayMillis > 0L) {
                        delay(retryDelayMillis)
                    }
                    continue
                }
                throw AttemptExecutionException(
                    causeError = t,
                    connectedOrExecuted = handshakeState.connectedOrExecuted,
                )
            }
        }
    }

    private suspend fun <T> executeSingleAttempt(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        handshakeState: AttemptHandshakeState,
        block: suspend (RemoteOperationSession) -> T,
    ): T {
        val isPanelTerminal = request.connectionMode == SshConnectionMode.PANEL_TERMINAL
        if (isPanelTerminal && panelTerminalTransport == null) {
            throw IllegalStateException(
                "当前主机「${profile.displayName}」使用探针终端免密连接，但探针终端传输通道尚未就绪，请检查探针面板配置或为该主机补充直连 SSH 凭据",
            )
        }

        val muxTransport = if (!isPanelTerminal) multiplexedTransport else null
        if (muxTransport != null) {
            val observedKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
            val session = withTimeout(commandTimeoutMillis) {
                muxTransport.openMultiplexedSession(request = request) { verification, checkedServerId ->
                    observedKeys += verification to checkedServerId
                }
            }
            handshakeState.connectedOrExecuted = true
            try {
                for ((verification, checkedServerId) in observedKeys) {
                    persistObservedHostKey(
                        verification = verification,
                        serverId = checkedServerId ?: profile.id,
                    )
                }
                vaultRepository.markServerConnected(profile.id, clockMillis())
                return block(MultiplexedRemoteOperationSession(session))
            } finally {
                runCatching { session.close() }
            }
        }

        val legacySession = LegacyRemoteOperationSession(
            profile = profile,
            request = request,
            handshakeState = handshakeState,
        )
        return block(legacySession)
    }

    private inner class MultiplexedRemoteOperationSession(
        private val multiplexedSession: SshMultiplexedSession,
    ) : RemoteOperationSession {

        override val supportsSftp: Boolean = true
        override val transportLabel: String = SshConnectionMode.DIRECT_SSH.label

        override suspend fun exec(command: String, timeoutMillis: Long): RemoteExecOutcome =
            withTimeout(timeoutMillis) {
                val out = StringBuilder(2048)
                var exitCode: Int? = null
                multiplexedSession.executeCommand(command = command).collect { event ->
                    when (event) {
                        is SshStreamEvent.HostKeyObserved,
                        SshStreamEvent.Connected,
                        -> Unit
                        is SshStreamEvent.OutputChunk -> appendTailBounded(out, event.rawText)
                        is SshStreamEvent.Completed -> exitCode = event.exitCode
                    }
                }
                val resolvedExitCode = exitCode
                    ?: throw IOException("SSH 复用命令通道意外断开，未收到退出状态")
                RemoteExecOutcome(
                    output = out.toString(),
                    exitCode = resolvedExitCode,
                )
            }

        override suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T = withTimeout(timeoutMillis) {
            multiplexedSession.withSftpClient(block)
        }
    }

    private inner class LegacyRemoteOperationSession(
        private val profile: SshServerProfile,
        private val request: SshConnectionRequest,
        private val handshakeState: AttemptHandshakeState,
    ) : RemoteOperationSession {

        override val supportsSftp: Boolean =
            request.connectionMode == SshConnectionMode.DIRECT_SSH && sftpTransport != null

        override val transportLabel: String = request.connectionMode.label

        override suspend fun exec(command: String, timeoutMillis: Long): RemoteExecOutcome =
            execCommandLegacy(
                profile = profile,
                request = request,
                command = command,
                timeoutMillis = timeoutMillis,
                handshakeState = handshakeState,
            )

        override suspend fun <T> withSftp(
            timeoutMillis: Long,
            block: suspend (SshSftpClient) -> T,
        ): T = withSftpClientLegacy(
            profile = profile,
            request = request,
            timeoutMillis = timeoutMillis,
            handshakeState = handshakeState,
            block = block,
        )
    }

    private suspend fun resolveRemoteTarget(
        serverId: String,
    ): Pair<SshServerProfile, SshConnectionRequest> {
        val cleanId = serverId.trim()
        require(cleanId.isNotEmpty()) { "服务器 ID 不能为空" }
        vaultRepository.ensureLoaded()
        val profile = vaultRepository.serversFlow.value.firstOrNull { it.id == cleanId }
            ?: throw IllegalArgumentException("主机保险库中未找到指定的 VPS（ID: $cleanId）")
        if (!profile.canRemoteExecute) {
            val detail = if (profile.isProbeSynced) {
                "主机「${profile.displayName}」的探针协议不支持免密终端，且缺少直连 SSH 地址或密码/私钥凭据，请先在轻量 SSH 保险库中补全"
            } else {
                "主机「${profile.displayName}」缺少直连 SSH 地址或密码/私钥凭据，请先在轻量 SSH 保险库中补全"
            }
            throw IllegalStateException(detail)
        }
        val mode = profile.resolvedRemoteExecutionMode
        val request = SshJumpHostResolver.buildConnectionRequest(
            vaultRepository = vaultRepository,
            server = profile,
            connectionModeOverride = mode,
        )
        return profile to request
    }

    private suspend fun execCommandLegacy(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        command: String,
        timeoutMillis: Long,
        handshakeState: AttemptHandshakeState,
    ): RemoteExecOutcome {
        val isPanelTerminal = request.connectionMode == SshConnectionMode.PANEL_TERMINAL
        val transport = if (isPanelTerminal) {
            panelTerminalTransport
                ?: throw IllegalStateException(
                    "当前主机「${profile.displayName}」使用探针终端免密连接，但探针终端传输通道尚未就绪，请检查探针面板配置或为该主机补充直连 SSH 凭据",
                )
        } else {
            sshTransport
        }
        return withTimeout(timeoutMillis) {
            val out = StringBuilder(2048)
            var exitCode: Int? = null
            var connectedRecorded = false

            transport.execute(request = request, command = command).collect { event ->
                when (event) {
                    is SshStreamEvent.HostKeyObserved -> {
                        if (!isPanelTerminal) {
                            persistObservedHostKey(
                                verification = event.verification,
                                serverId = event.serverId ?: profile.id,
                            )
                        }
                    }
                    SshStreamEvent.Connected -> {
                        handshakeState.connectedOrExecuted = true
                        if (!connectedRecorded) {
                            connectedRecorded = true
                            vaultRepository.markServerConnected(profile.id, clockMillis())
                        }
                    }
                    is SshStreamEvent.OutputChunk -> {
                        handshakeState.connectedOrExecuted = true
                        appendTailBounded(out, event.rawText)
                    }
                    is SshStreamEvent.Completed -> {
                        handshakeState.connectedOrExecuted = true
                        exitCode = event.exitCode
                    }
                }
            }

            val resolvedExitCode = exitCode
                ?: throw IOException("远端命令通道意外断开，未收到退出状态")
            RemoteExecOutcome(
                output = out.toString(),
                exitCode = resolvedExitCode,
            )
        }
    }

    private suspend fun <T> withSftpClientLegacy(
        profile: SshServerProfile,
        request: SshConnectionRequest,
        timeoutMillis: Long,
        handshakeState: AttemptHandshakeState,
        block: suspend (SshSftpClient) -> T,
    ): T {
        val transport = sftpTransport
            ?: throw IllegalStateException("当前 SSH 传输层不支持 SFTP 文件同步")
        val observedKeys = ArrayList<Pair<HostKeyVerificationResult, String?>>()
        val client = withTimeout(timeoutMillis) {
            transport.openSftpSession(request = request) { verification, checkedServerId ->
                observedKeys += verification to checkedServerId
            }
        }
        handshakeState.connectedOrExecuted = true
        try {
            for ((verification, checkedServerId) in observedKeys) {
                persistObservedHostKey(
                    verification = verification,
                    serverId = checkedServerId ?: profile.id,
                )
            }
            vaultRepository.markServerConnected(profile.id, clockMillis())
            return withTimeout(timeoutMillis) {
                block(client)
            }
        } finally {
            runCatching { client.close() }
        }
    }

    private suspend fun persistObservedHostKey(
        verification: HostKeyVerificationResult,
        serverId: String,
    ) {
        when (verification) {
            is HostKeyVerificationResult.FirstUseTrust,
            is HostKeyVerificationResult.KeyChangedWarning,
            -> vaultRepository.updateHostKeyFingerprint(
                serverId = serverId,
                fingerprintSha256 = verification.hostKey.fingerprintSha256,
                algorithm = verification.hostKey.algorithm,
            )
            is HostKeyVerificationResult.Trusted -> Unit
        }
    }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS: Long = 35_000L
        const val DEFAULT_MAX_HANDSHAKE_RETRIES: Int = 1
        const val DEFAULT_HANDSHAKE_RETRY_DELAY_MILLIS: Long = 1_200L
        const val MAX_REMOTE_STATE_BYTES: Long = 1024L * 1024L
        const val MAX_CAPTURED_OUTPUT_CHARS: Int = 3 * 1024 * 1024

        private val CJK_CHAR_REGEX = Regex("""[\u4E00-\u9FFF]""")
        private val TG_BOT_TOKEN_URL_REGEX = Regex("""/bot\d+:[A-Za-z0-9_-]{8,}/""")
        private val TG_BOT_TOKEN_RAW_REGEX = Regex("""\b\d{6,12}:[A-Za-z0-9_-]{20,}\b""")
        private val PROXY_USERINFO_REGEX = Regex(""":[/]{2}[^/\s:@]+:[^/\s@]+@""")
        private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+\S+""")
        private val COOKIE_HEADER_REGEX = Regex("""(?i)\bCookie\s*:\s*[^\r\n]+""")

        fun redactSecrets(
            raw: String,
            extraSecrets: Collection<String> = emptyList(),
        ): String {
            if (raw.isEmpty()) return raw
            var sanitized = TG_BOT_TOKEN_URL_REGEX.replace(raw, "/bot[REDACTED]/")
            sanitized = TG_BOT_TOKEN_RAW_REGEX.replace(sanitized, "[REDACTED]")
            sanitized = PROXY_USERINFO_REGEX.replace(sanitized, "://[REDACTED]@")
            sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "Bearer [REDACTED]")
            sanitized = COOKIE_HEADER_REGEX.replace(sanitized, "Cookie: [REDACTED]")
            if (extraSecrets.isNotEmpty()) {
                val sorted = extraSecrets
                    .asSequence()
                    .map { it.trim() }
                    .filter { it.length >= 4 }
                    .distinct()
                    .sortedByDescending { it.length }
                    .toList()
                for (secret in sorted) {
                    if (sanitized.contains(secret)) {
                        sanitized = sanitized.replace(secret, "[REDACTED]")
                    }
                }
            }
            return sanitized
        }

        fun extractProxyCredentialTokens(proxyUrl: String?): List<String> {
            val clean = proxyUrl?.trim().orEmpty()
            if (clean.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>()
            runCatching {
                val userInfo = URI(clean).rawUserInfo ?: return@runCatching
                userInfo.split(':').forEach { part ->
                    val trimmed = part.trim()
                    if (trimmed.length >= 4) out.add(trimmed)
                    val decoded = runCatching {
                        URLDecoder.decode(trimmed, StandardCharsets.UTF_8.name())
                    }.getOrNull()?.trim()
                    if (!decoded.isNullOrEmpty() && decoded.length >= 4) out.add(decoded)
                }
            }
            return out.toList()
        }

        fun extractCookieValueTokens(cookieHeader: String?): List<String> {
            val clean = cookieHeader?.trim().orEmpty()
            if (clean.isEmpty()) return emptyList()
            val out = LinkedHashSet<String>()
            if (clean.length >= 4) out.add(clean)
            clean.split(';').forEach { seg ->
                val idx = seg.indexOf('=')
                if (idx > 0) {
                    val v = seg.substring(idx + 1).trim()
                    if (v.length >= 4) out.add(v)
                }
            }
            return out.toList()
        }

        private fun collectCauseChain(root: Throwable): List<Throwable> {
            val result = ArrayList<Throwable>(4)
            val seen = HashSet<Throwable>(4)
            var current: Throwable? = root
            var depth = 0
            while (current != null && depth < 8 && seen.add(current)) {
                result.add(current)
                current = current.cause
                depth++
            }
            return result
        }

        private fun isNonRetryableSecurityOrAuthError(throwable: Throwable): Boolean {
            val chain = collectCauseChain(throwable)
            if (chain.any {
                    it is SshHostKeyMismatchException ||
                        it is SshJumpHostCycleException ||
                        it is IllegalArgumentException ||
                        it is UnsupportedOperationException
                }
            ) {
                return true
            }
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Auth fail", ignoreCase = true) ||
                combined.contains("Auth cancel", ignoreCase = true) ||
                combined.contains("USERAUTH fail", ignoreCase = true) ||
                combined.contains("authentication fail", ignoreCase = true) ||
                combined.contains("invalid privatekey", ignoreCase = true) ||
                combined.contains("SSH 认证失败") ||
                combined.contains("SSH 登录认证失败")
        }

        fun isTransientHandshakeFailure(throwable: Throwable): Boolean {
            if (throwable is CancellationException) return false
            if (isNonRetryableSecurityOrAuthError(throwable)) return false
            val chain = collectCauseChain(throwable)
            if (chain.any { it is SocketTimeoutException || it is EOFException }) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Read timed out", ignoreCase = true) ||
                combined.contains("connect timed out", ignoreCase = true) ||
                combined.contains("connection is closed by foreign host", ignoreCase = true) ||
                combined.contains("Connection reset", ignoreCase = true) ||
                combined.contains("ECONNRESET", ignoreCase = true) ||
                combined.contains("Broken pipe", ignoreCase = true) ||
                combined.contains("connection abort", ignoreCase = true) ||
                combined.contains("ECONNABORTED", ignoreCase = true) ||
                combined.contains("EOFException", ignoreCase = true) ||
                combined.contains("End of IO Stream Read", ignoreCase = true) ||
                (combined.contains("Session.connect", ignoreCase = true) &&
                    (combined.contains("timed out", ignoreCase = true) ||
                        combined.contains("timeout", ignoreCase = true) ||
                        combined.contains("closed", ignoreCase = true) ||
                        combined.contains("reset", ignoreCase = true)))
        }

        fun isDirectSshFallbackEligible(throwable: Throwable): Boolean {
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return false
            }
            if (isNonRetryableSecurityOrAuthError(throwable)) return false
            if (throwable is TimeoutCancellationException) return true
            if (isTransientHandshakeFailure(throwable)) return true

            val chain = collectCauseChain(throwable)
            if (chain.any {
                    it is ConnectException ||
                        it is NoRouteToHostException ||
                        it is PortUnreachableException ||
                        it is SocketException
                }
            ) {
                return true
            }
            val combined = chain.mapNotNull { it.message }.joinToString(" | ")
            return combined.contains("Connection refused", ignoreCase = true) ||
                combined.contains("ECONNREFUSED", ignoreCase = true) ||
                combined.contains("No route to host", ignoreCase = true) ||
                combined.contains("Network is unreachable", ignoreCase = true) ||
                combined.contains("Host is unreachable", ignoreCase = true) ||
                combined.contains("ENETUNREACH", ignoreCase = true) ||
                combined.contains("EHOSTUNREACH", ignoreCase = true)
        }

        fun translateFriendlySshError(
            throwable: Throwable,
            connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
        ): Throwable {
            if (throwable is CancellationException && throwable !is TimeoutCancellationException) {
                return throwable
            }
            if (throwable is SshHostKeyMismatchException ||
                throwable is SshJumpHostConnectionException ||
                throwable is SshJumpHostCycleException ||
                throwable is SshSftpException ||
                throwable is IllegalArgumentException
            ) {
                return throwable
            }

            val topMessage = throwable.message?.trim().orEmpty()
            val chain = collectCauseChain(throwable)
            val combined = chain.mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString(" | ")
            val hasRawTransportPrefix = combined.contains("Session.connect", ignoreCase = true) ||
                combined.contains("JSchException", ignoreCase = true) ||
                combined.contains("SocketTimeoutException", ignoreCase = true) ||
                combined.contains("connection is closed by foreign host", ignoreCase = true)

            if (throwable is IllegalStateException &&
                CJK_CHAR_REGEX.containsMatchIn(topMessage) &&
                !hasRawTransportPrefix
            ) {
                return throwable
            }

            val briefRaw = redactSecrets(
                topMessage
                    .ifBlank { throwable.javaClass.simpleName }
                    .replace(Regex("""\s+"""), " ")
                    .take(120),
            )

            val isPanel = connectionMode == SshConnectionMode.PANEL_TERMINAL
            val friendlyPrefix = when {
                !isPanel && (
                    combined.contains("Auth fail", ignoreCase = true) ||
                        combined.contains("Auth cancel", ignoreCase = true) ||
                        combined.contains("USERAUTH fail", ignoreCase = true) ||
                        combined.contains("authentication fail", ignoreCase = true)
                    ) ->
                    "SSH 登录认证失败，请在轻量 SSH 保险库核对用户名、密码或私钥"

                !isPanel && (
                    combined.contains("invalid privatekey", ignoreCase = true) ||
                        combined.contains("failed to decrypt", ignoreCase = true)
                    ) ->
                    "SSH 私钥格式无效或私钥口令错误，请在轻量 SSH 保险库核对私钥配置"

                combined.contains("connection is closed by foreign host", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接被远端中断，请检查探针面板与节点在线状态后重试"
                    } else {
                        "SSH 握手被远端中断（可能触发了服务器 sshd 并发/防爆破限制，或手机 VPN 代理节点拦截了 22 端口；建议将 VPS IP 加入 VPN 直连规则或切换为「探针终端」）"
                    }

                chain.any { it is SocketTimeoutException } ||
                    throwable is TimeoutCancellationException ||
                    combined.contains("Read timed out", ignoreCase = true) ||
                    combined.contains("connect timed out", ignoreCase = true) ||
                    combined.contains("SocketTimeoutException", ignoreCase = true) ||
                    (combined.contains("Session.connect", ignoreCase = true) &&
                        (combined.contains("timed out", ignoreCase = true) ||
                            combined.contains("timeout", ignoreCase = true))) ->
                    if (isPanel) {
                        "探针终端连接超时，请检查探针面板与目标节点网络连通性后重试"
                    } else {
                        "SSH 连接握手超时（请检查服务器端口连通性；若开启了手机 VPN 建议将 VPS IP 设为直连，或切换为「探针终端」）"
                    }

                chain.any { it is ConnectException } ||
                    combined.contains("Connection refused", ignoreCase = true) ||
                    combined.contains("ECONNREFUSED", ignoreCase = true) ->
                    if (isPanel) {
                        "探针面板连接被拒绝，请确认面板服务在线"
                    } else {
                        "SSH 连接被拒绝，请确认服务器 SSH 端口是否正确且 sshd 服务在线"
                    }

                chain.any { it is EOFException } ||
                    combined.contains("Connection reset", ignoreCase = true) ||
                    combined.contains("ECONNRESET", ignoreCase = true) ||
                    combined.contains("Broken pipe", ignoreCase = true) ||
                    combined.contains("connection abort", ignoreCase = true) ||
                    combined.contains("ECONNABORTED", ignoreCase = true) ||
                    combined.contains("EOFException", ignoreCase = true) ||
                    combined.contains("End of IO Stream Read", ignoreCase = true) ->
                    if (isPanel) {
                        "探针终端连接被重置或中断，请稍后重试或检查探针面板状态"
                    } else {
                        "SSH 握手连接被重置或中断（可能受网络波动、服务器 sshd 并发限制或手机 VPN 22 端口代理影响；建议将 VPS IP 设为 VPN 直连或切换为「探针终端」）"
                    }

                chain.any { it is UnknownHostException } ||
                    combined.contains("UnknownHostException", ignoreCase = true) ||
                    combined.contains("Unable to resolve host", ignoreCase = true) ->
                    "无法解析服务器域名，请检查主机地址拼写或 DNS 设置"

                chain.any { it is NoRouteToHostException || it is PortUnreachableException } ||
                    combined.contains("No route to host", ignoreCase = true) ||
                    combined.contains("Network is unreachable", ignoreCase = true) ||
                    combined.contains("Host is unreachable", ignoreCase = true) ->
                    "无法连接至目标服务器网络，请检查网络状态或手机 VPN 分流规则"

                else -> null
            } ?: return throwable

            return IOException("$friendlyPrefix（原始错误：$briefRaw）", throwable)
        }

        fun appendTailBounded(
            buffer: StringBuilder,
            chunk: String,
            maxChars: Int = MAX_CAPTURED_OUTPUT_CHARS,
        ) {
            if (chunk.isEmpty() || maxChars <= 0) return
            if (chunk.length >= maxChars) {
                buffer.setLength(0)
                buffer.append(chunk, chunk.length - maxChars, chunk.length)
                return
            }
            val overflow = buffer.length + chunk.length - maxChars
            if (overflow > 0) {
                buffer.delete(0, overflow)
            }
            buffer.append(chunk)
        }

        fun resolveRemoteBaseDir(homeDirectory: String, baseDirRel: String): String {
            val cleanHome = homeDirectory.trim().trimEnd('/')
            return if (cleanHome.isEmpty()) {
                "/$baseDirRel"
            } else {
                "$cleanHome/$baseDirRel"
            }
        }
    }
}
