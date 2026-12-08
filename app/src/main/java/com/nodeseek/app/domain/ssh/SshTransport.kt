package com.nodeseek.app.domain.ssh

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn

/**
 * Decrypted connection & TOFU parameters for a single bastion / ProxyJump hop
 * traversed in order before connecting to the target [SshConnectionRequest].
 */
data class SshJumpHop(
    val serverId: String? = null,
    val alias: String = "",
    val host: String,
    val port: Int = SshServerProfile.DEFAULT_PORT,
    val username: String = SshServerProfile.DEFAULT_USERNAME,
    val authMethod: SshAuthMethod = SshAuthMethod.PASSWORD,
    val secret: String = "",
    val passphrase: String? = null,
    val expectedHostKeyFingerprint: String? = null,
    val allowHostKeyMismatchOverride: Boolean = false,
) {
    val displayLabel: String
        get() = alias.trim().ifBlank {
            if (port == SshServerProfile.DEFAULT_PORT) host.trim() else "${host.trim()}:$port"
        }
}

/**
 * Immutable connection & PTY execution parameters passed to an [SshTransport].
 */
data class SshConnectionRequest(
    val host: String,
    val port: Int = SshServerProfile.DEFAULT_PORT,
    val username: String = SshServerProfile.DEFAULT_USERNAME,
    val authMethod: SshAuthMethod = SshAuthMethod.PASSWORD,
    val secret: String = "",
    val passphrase: String? = null,
    val expectedHostKeyFingerprint: String? = null,
    val allowHostKeyMismatchOverride: Boolean = false,
    val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    val ptyType: String = DEFAULT_PTY_TYPE,
    val ptyCols: Int = DEFAULT_PTY_COLS,
    val ptyRows: Int = DEFAULT_PTY_ROWS,
    val serverId: String? = null,
    val alias: String = "",
    val jumpHostId: String? = null,
    val jumpHosts: List<SshJumpHop> = emptyList(),
    val ptyWidthPx: Int = 0,
    val ptyHeightPx: Int = 0,
    val connectionMode: SshConnectionMode = SshConnectionMode.DIRECT_SSH,
    val interactiveShell: Boolean = false,
    val probePanelId: String? = null,
    val probeServerId: String? = null,
    val probePanelType: String? = null,
) {
    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS: Int = 15_000
        const val DEFAULT_PTY_TYPE: String = "xterm-256color"
        const val DEFAULT_PTY_COLS: Int = 100
        const val DEFAULT_PTY_ROWS: Int = 32
    }
}

/**
 * Low-level streaming events emitted by an [SshTransport] while running a remote command.
 */
sealed interface SshStreamEvent {
    data class HostKeyObserved(
        val verification: HostKeyVerificationResult,
        val serverId: String? = null,
    ) : SshStreamEvent
    data object Connected : SshStreamEvent
    data class OutputChunk(val rawText: String) : SshStreamEvent
    data class Completed(val exitCode: Int) : SshStreamEvent
}

/**
 * Thrown before authentication whenever the remote SSH server's SHA-256 host key differs from
 * the previously trusted TOFU fingerprint stored in the vault.
 */
class SshHostKeyMismatchException(
    val expectedFingerprint: String,
    val actualHostKey: HostKeyInfo,
    val serverId: String? = null,
    val serverAlias: String? = null,
) : RuntimeException(
    "SSH host key changed for ${actualHostKey.host}:${actualHostKey.port}. " +
        "Expected $expectedFingerprint, got ${actualHostKey.fingerprintSha256}",
)

/**
 * Sink for writing automated or interactive responses directly to the remote PTY stdin stream.
 */
fun interface SshStdinWriter {
    fun write(input: String)
}

/**
 * Coroutine context element propagating [onStdinReady] into 2-arg [SshTransport.execute] implementations.
 */
class SshStdinCallbackContext(
    val onStdinReady: (SshStdinWriter) -> Unit,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SshStdinCallbackContext>
}

/**
 * Target remote PTY dimensions delivered via initial `pty-req` and live SSH `window-change`.
 */
data class SshPtySize(
    val cols: Int,
    val rows: Int,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
) {
    fun normalized(): SshPtySize = copy(
        cols = cols.coerceIn(MIN_PTY_COLS, MAX_PTY_COLS),
        rows = rows.coerceIn(MIN_PTY_ROWS, MAX_PTY_ROWS),
        widthPx = widthPx.coerceAtLeast(0),
        heightPx = heightPx.coerceAtLeast(0),
    )

    companion object {
        const val MIN_PTY_COLS: Int = 20
        const val MAX_PTY_COLS: Int = 320
        const val MIN_PTY_ROWS: Int = 8
        const val MAX_PTY_ROWS: Int = 200
    }
}

/**
 * Sink for sending live SSH `window-change` (`setPtySize`) requests to an active PTY channel.
 */
fun interface SshPtyResizer {
    fun resize(size: SshPtySize)
}

/**
 * Coroutine context element propagating [onPtyResizerReady] into [SshTransport.execute] streams.
 */
class SshPtyResizeCallbackContext(
    val onPtyResizerReady: (SshPtyResizer) -> Unit,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SshPtyResizeCallbackContext>
}

/**
 * Pluggable SSH execution transport.
 *
 * Production uses `JSchSshTransport` (`ChannelExec` with `xterm-256color` PTY);
 * JVM unit tests provide deterministic mock implementations.
 */
interface SshTransport {
    fun execute(
        request: SshConnectionRequest,
        command: String,
    ): Flow<SshStreamEvent>

    fun execute(
        request: SshConnectionRequest,
        command: String,
        onStdinReady: (SshStdinWriter) -> Unit,
    ): Flow<SshStreamEvent> = execute(
        request = request,
        command = command,
    ).flowOn(SshStdinCallbackContext(onStdinReady))
}

/**
 * Reusable authenticated SSH session keeping the underlying TCP transport (and any ProxyJump
 * local port-forwarding tunnel hops) open across multiple sequential `exec` commands and `sftp`
 * operations so multi-step workflows use a single SSH handshake instead of triggering back-to-back
 * `sshd` `MaxStartups` / `PerSourcePenalties` / `ufw limit ssh` throttling.
 */
interface SshMultiplexedSession : AutoCloseable {
    /**
     * Opens an `exec` channel on the already-open target session, streams output and exit status,
     * and disconnects ONLY that `exec` channel on completion or cancellation.
     */
    fun executeCommand(command: String): Flow<SshStreamEvent>

    /**
     * Opens an `sftp` channel on the already-open target session, runs [block], and disconnects
     * ONLY the `sftp` channel when [block] finishes or fails.
     */
    suspend fun <T> withSftpClient(block: suspend (SshSftpClient) -> T): T

    /**
     * Tears down any active channels and closes the underlying SSH session(s) in strict reverse
     * ProxyJump hop order.
     */
    override fun close()
}

/**
 * Optional multiplexing capability interface implemented by SSH transports that support channel
 * multiplexing over a single authenticated session (kept separate from [SshTransport] so existing
 * test fakes remain 100% compatible).
 */
interface SshMultiplexedSessionTransport {
    suspend fun openMultiplexedSession(
        request: SshConnectionRequest,
        onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit = { _, _ -> },
    ): SshMultiplexedSession
}
