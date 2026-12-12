package com.nodeseek.app.data.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Logger
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import com.nodeseek.app.domain.ssh.HostKeyInfo
import com.nodeseek.app.domain.ssh.HostKeyTrustPolicy
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshJumpConnectionStage
import com.nodeseek.app.domain.ssh.SshJumpHop
import com.nodeseek.app.domain.ssh.SshJumpHostConnectionException
import com.nodeseek.app.domain.ssh.SshJumpHostResolver
import com.nodeseek.app.domain.ssh.SshMultiplexedSession
import com.nodeseek.app.domain.ssh.SshMultiplexedSessionTransport
import com.nodeseek.app.domain.ssh.SshPtyResizeCallbackContext
import com.nodeseek.app.domain.ssh.SshPtyResizer
import com.nodeseek.app.domain.ssh.SshPtySize
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.SshVaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Parameters for establishing a single SSH session (either a jump host or the final target).
 *
 * [logicalHost] and [logicalPort] identify the true remote machine for TOFU host key verification,
 * while [connectHost] and [connectPort] specify the TCP socket endpoint (`127.0.0.1:<forwardedPort>`
 * when tunneling through a preceding jump session).
 */
internal data class SshHopEndpointSpec(
    val serverId: String? = null,
    val displayLabel: String,
    val logicalHost: String,
    val logicalPort: Int,
    val connectHost: String,
    val connectPort: Int,
    val username: String,
    val authMethod: SshAuthMethod,
    val secret: String,
    val passphrase: String? = null,
    val expectedHostKeyFingerprint: String? = null,
    val allowHostKeyMismatchOverride: Boolean = false,
)

internal interface ManagedExecChannel {
    val inputStream: InputStream
    val outputStream: OutputStream
        get() = ByteArrayOutputStream()
    val isClosed: Boolean
    val exitStatus: Int
    fun setCommand(command: String) = Unit
    fun setInputStream(inputStream: InputStream?) = Unit
    fun setPty(enable: Boolean) = Unit
    fun setPtyType(ptyType: String, col: Int, row: Int, wp: Int, hp: Int) = Unit
    fun setPtySize(col: Int, row: Int, wp: Int, hp: Int) = Unit
    fun connect(connectTimeoutMillis: Int)
    fun disconnect()
}

internal interface ManagedSshSession {
    val lastTunnelError: String?
    fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult?
    fun setPortForwardingL(
        bindAddress: String,
        localPort: Int,
        targetHost: String,
        targetPort: Int,
        connectTimeoutMillis: Int,
    ): Int
    fun delPortForwardingL(bindAddress: String, localPort: Int)
    fun openExecChannel(): ManagedExecChannel
    fun openShellChannel(): ManagedExecChannel = openExecChannel()
    fun openSftpChannel(): ManagedSftpChannel =
        error("SFTP channel not supported by this session")
    fun disconnect()
}

internal fun interface SshSessionConnector {
    fun createSession(spec: SshHopEndpointSpec): ManagedSshSession
}

/**
 * Pure-Java [SshTransport] implementation powered by `com.github.mwiede:jsch`.
 *
 * Key design guarantees:
 * - Supports optional single-hop and multi-hop SSH jump hosts (`ProxyJump` via JSch local loopback
 *   port forwarding `setPortForwardingL("127.0.0.1", 0, ...)`), authenticating each hop
 *   independently with either password or PEM/OpenSSH private key (+ optional passphrase).
 * - Enforces Trust-On-First-Use (TOFU) host key verification inside [HostKeyRepository.check]
 *   on *every* hop against its logical `host:port` *before* sending credentials, aborting with
 *   [SshHostKeyMismatchException] if a known host's SHA-256 fingerprint changes.
 * - Distinguishes jump-host connection failures ("跳板机连接失败") from tunneled target connection
 *   failures ("目标经跳板连接失败") via [SshJumpHostConnectionException].
 * - Tears down resources strictly in reverse establishment order (`execChannel` -> `targetSession`
 *   -> `delPortForwardingL` -> `jumpSession`) upon completion, failure, or cancellation.
 */
class JSchSshTransport internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val vaultRepository: SshVaultRepository?,
    private val sessionConnector: SshSessionConnector,
) : SshTransport, SshSftpTransport, SshMultiplexedSessionTransport {

    constructor(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        vaultRepository: SshVaultRepository? = null,
    ) : this(
        ioDispatcher = ioDispatcher,
        vaultRepository = vaultRepository,
        sessionConnector = DefaultJschSessionConnector,
    )

    private class OpenedHopEntry(
        val session: ManagedSshSession,
        val forwardedLocalPort: AtomicInteger = AtomicInteger(-1),
    )

    private inner class TunnelConnection(
        val targetSession: ManagedSshSession,
        private val closeLock: Any,
        private val openedHops: MutableList<OpenedHopEntry>,
        private val closedFlag: AtomicBoolean,
    ) {
        fun close(async: Boolean = false): CountDownLatch? =
            closeOpenedHops(closeLock, openedHops, closedFlag, async = async)
    }

    private fun closeOpenedHops(
        closeLock: Any,
        openedHops: MutableList<OpenedHopEntry>,
        closedFlag: AtomicBoolean,
        async: Boolean = false,
        teardownLatchRef: AtomicReference<CountDownLatch?>? = null,
    ): CountDownLatch? {
        val snapshot = synchronized(closeLock) {
            closedFlag.set(true)
            openedHops.toList().also { openedHops.clear() }
        }
        if (snapshot.isEmpty()) return null
        val disconnectTask = {
            for (index in snapshot.indices.reversed()) {
                val entry = snapshot[index]
                val forwardedPort = entry.forwardedLocalPort.getAndSet(-1)
                if (forwardedPort > 0) {
                    runCatching { entry.session.delPortForwardingL(LOOPBACK_BIND_ADDRESS, forwardedPort) }
                }
                runCatching { entry.session.disconnect() }
            }
        }
        return if (async) {
            val doneLatch = CountDownLatch(1)
            teardownLatchRef?.set(doneLatch)
            dispatchDisconnectAsync {
                try {
                    disconnectTask()
                } finally {
                    doneLatch.countDown()
                }
            }
            doneLatch
        } else {
            disconnectTask()
            null
        }
    }

    override suspend fun openSftpSession(
        request: SshConnectionRequest,
        onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
    ): SshSftpClient = withContext(ioDispatcher) {
        coroutineScope {
            val closeLock = Any()
            val openedHops = ArrayList<OpenedHopEntry>(2)
            val closedFlag = AtomicBoolean(false)
            val sftpChannelRef = AtomicReference<ManagedSftpChannel?>(null)
            val activeTeardownLatch = AtomicReference<CountDownLatch?>(null)
            val handoffCompleted = AtomicBoolean(false)

            fun closeAllQuietly(async: Boolean = false) {
                val chToDisconnect = sftpChannelRef.getAndSet(null)
                val snapshotHops = synchronized(closeLock) {
                    closedFlag.set(true)
                    openedHops.toList().also { openedHops.clear() }
                }
                if (chToDisconnect == null && snapshotHops.isEmpty()) return
                val disconnectTask = {
                    if (chToDisconnect != null) {
                        runCatching { chToDisconnect.disconnect() }
                    }
                    for (index in snapshotHops.indices.reversed()) {
                        val entry = snapshotHops[index]
                        val forwardedPort = entry.forwardedLocalPort.getAndSet(-1)
                        if (forwardedPort > 0) {
                            runCatching { entry.session.delPortForwardingL(LOOPBACK_BIND_ADDRESS, forwardedPort) }
                        }
                        runCatching { entry.session.disconnect() }
                    }
                }
                if (async) {
                    val doneLatch = CountDownLatch(1)
                    activeTeardownLatch.set(doneLatch)
                    dispatchDisconnectAsync {
                        try {
                            disconnectTask()
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                } else {
                    disconnectTask()
                }
            }

            val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!handoffCompleted.get()) {
                        closeAllQuietly(async = true)
                    }
                }
            }
            try {
                val openedTunnel = openTunnelConnection(
                    request = request,
                    closeLock = closeLock,
                    openedHops = openedHops,
                    closedFlag = closedFlag,
                    onHostKeyObserved = onHostKeyObserved,
                )
                val ch = openedTunnel.targetSession.openSftpChannel()
                sftpChannelRef.set(ch)
                if (closedFlag.get()) {
                    runCatching { sftpChannelRef.getAndSet(null)?.disconnect() }
                    throw CancellationException("SFTP 会话已取消")
                }
                ch.connect(request.connectTimeoutMillis)
                if (closedFlag.get()) {
                    throw CancellationException("SFTP 会话已取消")
                }
                val home = runCatching { ch.getHome() }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: runCatching { ch.pwd() }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "/"
                if (closedFlag.get()) {
                    throw CancellationException("SFTP 会话已取消")
                }
                val client = JschSftpClient(
                    channel = ch,
                    homeDirectory = home,
                    onCloseResources = { openedTunnel.close() },
                    ioDispatcher = ioDispatcher,
                )
                handoffCompleted.set(true)
                cancelWatcher.cancel()
                if (closedFlag.get()) {
                    awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                    throw CancellationException("SFTP 会话已取消")
                }
                client
            } catch (t: Throwable) {
                handoffCompleted.set(true)
                cancelWatcher.cancel()
                closeAllQuietly(async = false)
                awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                throw t
            }
        }
    }

    suspend fun openSftpSession(
        profile: SshServerProfile,
        allowHostKeyMismatchOverride: Boolean = false,
        mismatchOverrideServerId: String? = null,
        onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit = { _, _ -> },
    ): SshSftpClient {
        val vault = vaultRepository
            ?: throw IllegalStateException("SshVaultRepository 未配置，无法从主机配置构建 SFTP 连接")
        val request = SshJumpHostResolver.buildConnectionRequest(
            vaultRepository = vault,
            server = profile,
            allowHostKeyMismatchOverride = allowHostKeyMismatchOverride,
            mismatchOverrideServerId = mismatchOverrideServerId,
            connectionModeOverride = SshConnectionMode.DIRECT_SSH,
        )
        return openSftpSession(request = request, onHostKeyObserved = onHostKeyObserved)
    }

    override suspend fun openMultiplexedSession(
        request: SshConnectionRequest,
        onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
    ): SshMultiplexedSession {
        val createdSessionRef = AtomicReference<JschMultiplexedSession?>(null)
        return try {
            withContext(ioDispatcher) {
                coroutineScope {
                    val closeLock = Any()
                    val openedHops = ArrayList<OpenedHopEntry>(2)
                    val closedFlag = AtomicBoolean(false)
                    val activeTeardownLatch = AtomicReference<CountDownLatch?>(null)
                    val handoffCompleted = AtomicBoolean(false)

                    val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!handoffCompleted.get()) {
                                closeOpenedHops(
                                    closeLock = closeLock,
                                    openedHops = openedHops,
                                    closedFlag = closedFlag,
                                    async = true,
                                    teardownLatchRef = activeTeardownLatch,
                                )
                            }
                        }
                    }
                    try {
                        val openedTunnel = openTunnelConnection(
                            request = request,
                            closeLock = closeLock,
                            openedHops = openedHops,
                            closedFlag = closedFlag,
                            onHostKeyObserved = onHostKeyObserved,
                        )
                        if (closedFlag.get()) {
                            openedTunnel.close()
                            throw CancellationException("SSH 复用会话已取消")
                        }
                        val session = JschMultiplexedSession(
                            request = request,
                            tunnel = openedTunnel,
                        )
                        handoffCompleted.set(true)
                        cancelWatcher.cancel()
                        if (closedFlag.get()) {
                            awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                            throw CancellationException("SSH 复用会话已取消")
                        }
                        createdSessionRef.set(session)
                        session
                    } catch (t: Throwable) {
                        handoffCompleted.set(true)
                        cancelWatcher.cancel()
                        closeOpenedHops(closeLock, openedHops, closedFlag, async = false)
                        awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                        throw t
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { createdSessionRef.getAndSet(null)?.close() }
            throw t
        }
    }

    private inner class JschMultiplexedSession(
        private val request: SshConnectionRequest,
        private val tunnel: TunnelConnection,
    ) : SshMultiplexedSession {

        private val channelLock = Any()
        private val activeExecChannels = LinkedHashSet<ManagedExecChannel>()
        private val activeSftpChannels = LinkedHashSet<ManagedSftpChannel>()
        private val sessionClosed = AtomicBoolean(false)

        override fun executeCommand(command: String): Flow<SshStreamEvent> = callbackFlow {
            val channelRef = AtomicReference<ManagedExecChannel?>(null)
            val channelClosed = AtomicBoolean(false)
            val activeTeardownLatch = AtomicReference<CountDownLatch?>(null)

            fun disconnectChannelQuietly(async: Boolean = false) {
                val ch = synchronized(channelLock) {
                    channelClosed.set(true)
                    channelRef.getAndSet(null)?.also { activeExecChannels.remove(it) }
                }
                if (ch != null) {
                    if (async) {
                        val doneLatch = CountDownLatch(1)
                        activeTeardownLatch.set(doneLatch)
                        dispatchDisconnectAsync {
                            try {
                                runCatching { ch.disconnect() }
                            } finally {
                                doneLatch.countDown()
                            }
                        }
                    } else {
                        runCatching { ch.disconnect() }
                    }
                }
            }

            val workerJob = launch(ioDispatcher) {
                try {
                    if (sessionClosed.get()) {
                        throw IllegalStateException("SSH 复用会话已关闭")
                    }
                    val channel = tunnel.targetSession.openExecChannel()
                    val registered = synchronized(channelLock) {
                        if (sessionClosed.get() || channelClosed.get()) {
                            false
                        } else {
                            activeExecChannels.add(channel)
                            channelRef.set(channel)
                            true
                        }
                    }
                    if (!registered) {
                        runCatching { channel.disconnect() }
                        throw CancellationException("SSH 复用通道已取消")
                    }

                    val initialPtySize = SshPtySize(
                        cols = request.ptyCols,
                        rows = request.ptyRows,
                        widthPx = request.ptyWidthPx,
                        heightPx = request.ptyHeightPx,
                    ).normalized()
                    channel.setCommand(command)
                    channel.setInputStream(null)
                    channel.setPty(true)
                    channel.setPtyType(
                        request.ptyType,
                        initialPtySize.cols,
                        initialPtySize.rows,
                        initialPtySize.widthPx,
                        initialPtySize.heightPx,
                    )

                    val reader = InputStreamReader(channel.inputStream, StandardCharsets.UTF_8)
                    channel.connect(request.connectTimeoutMillis)
                    if (sessionClosed.get() && !channelClosed.get()) {
                        throw IllegalStateException("SSH 复用会话已关闭")
                    }
                    if (channelClosed.get()) {
                        throw CancellationException("SSH 复用通道已取消")
                    }
                    trySend(SshStreamEvent.Connected)

                    val buffer = CharArray(STREAM_READ_BUFFER_CHARS)
                    while (!channelClosed.get() && !sessionClosed.get()) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            send(SshStreamEvent.OutputChunk(String(buffer, 0, count)))
                        }
                    }

                    var waitAttempts = 0
                    while (!channel.isClosed &&
                        !channelClosed.get() &&
                        !sessionClosed.get() &&
                        waitAttempts < EXIT_STATUS_POLL_ATTEMPTS
                    ) {
                        Thread.sleep(EXIT_STATUS_POLL_MS)
                        waitAttempts++
                    }

                    if (sessionClosed.get() && !channelClosed.get()) {
                        close(IllegalStateException("SSH 复用会话已关闭"))
                    } else if (!channelClosed.get()) {
                        send(SshStreamEvent.Completed(exitCode = channel.exitStatus))
                        close()
                    } else {
                        close()
                    }
                } catch (ce: CancellationException) {
                    disconnectChannelQuietly()
                    throw ce
                } catch (t: Throwable) {
                    if (channelClosed.get()) {
                        close()
                    } else {
                        close(t)
                    }
                } finally {
                    disconnectChannelQuietly(async = false)
                    awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                }
            }

            awaitClose {
                disconnectChannelQuietly(async = true)
                workerJob.cancel()
            }
        }

        override suspend fun <T> withSftpClient(block: suspend (SshSftpClient) -> T): T = coroutineScope {
            val handoffLock = Any()
            var rawChannel: ManagedSftpChannel? = null
            var activeClient: JschSftpClient? = null
            var sftpAborted = false
            val activeTeardownLatch = AtomicReference<CountDownLatch?>(null)
            val finishedNormally = AtomicBoolean(false)

            fun closeSftpChannelOnly(async: Boolean = false) {
                val clientToClose: JschSftpClient?
                val channelToDisconnect: ManagedSftpChannel?
                synchronized(handoffLock) {
                    sftpAborted = true
                    clientToClose = activeClient
                    activeClient = null
                    channelToDisconnect = rawChannel
                    rawChannel = null
                }
                if (clientToClose == null && channelToDisconnect == null) return
                val disconnectTask: () -> Unit = {
                    if (clientToClose != null) {
                        runCatching { clientToClose.close() }
                    } else if (channelToDisconnect != null) {
                        synchronized(channelLock) {
                            activeSftpChannels.remove(channelToDisconnect)
                        }
                        runCatching { channelToDisconnect.disconnect() }
                    }
                }
                if (async) {
                    val doneLatch = CountDownLatch(1)
                    activeTeardownLatch.set(doneLatch)
                    dispatchDisconnectAsync {
                        try {
                            disconnectTask()
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                } else {
                    disconnectTask()
                }
            }

            val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finishedNormally.get()) {
                        closeSftpChannelOnly(async = true)
                    }
                }
            }
            try {
                val client = withContext(ioDispatcher) {
                    if (sessionClosed.get()) {
                        throw IllegalStateException("SSH 复用会话已关闭")
                    }
                    val ch = tunnel.targetSession.openSftpChannel()
                    val registered = synchronized(handoffLock) {
                        if (sftpAborted || sessionClosed.get()) {
                            false
                        } else {
                            synchronized(channelLock) {
                                if (sessionClosed.get()) {
                                    false
                                } else {
                                    activeSftpChannels.add(ch)
                                    rawChannel = ch
                                    true
                                }
                            }
                        }
                    }
                    if (!registered) {
                        runCatching { ch.disconnect() }
                        throw CancellationException("SSH 复用会话已关闭")
                    }
                    ch.connect(request.connectTimeoutMillis)
                    if (sessionClosed.get()) {
                        throw CancellationException("SSH 复用会话已关闭")
                    }
                    val home = runCatching { ch.getHome() }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: runCatching { ch.pwd() }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: "/"
                    val built = JschSftpClient(
                        channel = ch,
                        homeDirectory = home,
                        onCloseResources = {
                            synchronized(channelLock) {
                                activeSftpChannels.remove(ch)
                            }
                        },
                        ioDispatcher = ioDispatcher,
                    )
                    val promoted = synchronized(handoffLock) {
                        if (sftpAborted || sessionClosed.get()) {
                            false
                        } else {
                            rawChannel = null
                            activeClient = built
                            true
                        }
                    }
                    if (!promoted) {
                        throw CancellationException("SFTP 通道已取消")
                    }
                    built
                }
                block(client)
            } finally {
                finishedNormally.set(true)
                cancelWatcher.cancel()
                withContext(NonCancellable + ioDispatcher) {
                    closeSftpChannelOnly(async = false)
                    awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
                }
            }
        }

        override fun close() {
            if (!sessionClosed.compareAndSet(false, true)) return
            val execSnapshot: List<ManagedExecChannel>
            val sftpSnapshot: List<ManagedSftpChannel>
            synchronized(channelLock) {
                execSnapshot = activeExecChannels.toList()
                activeExecChannels.clear()
                sftpSnapshot = activeSftpChannels.toList()
                activeSftpChannels.clear()
            }
            execSnapshot.forEach { runCatching { it.disconnect() } }
            sftpSnapshot.forEach { runCatching { it.disconnect() } }
            tunnel.close()
        }
    }

    private suspend fun openTunnelConnection(
        request: SshConnectionRequest,
        closeLock: Any,
        openedHops: MutableList<OpenedHopEntry>,
        closedFlag: AtomicBoolean,
        onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
    ): TunnelConnection {
        fun registerHopSession(session: ManagedSshSession): OpenedHopEntry {
            val entry = OpenedHopEntry(session)
            val alreadyClosed = synchronized(closeLock) {
                if (closedFlag.get()) {
                    true
                } else {
                    openedHops.add(entry)
                    false
                }
            }
            if (alreadyClosed) {
                runCatching { session.disconnect() }
                throw CancellationException("SSH 会话已取消")
            }
            return entry
        }

        val jumpHops = resolveEffectiveJumpHops(request)
            val targetLabel = request.alias.trim().ifBlank {
                formatEndpoint(request.host, request.port)
            }

            var nextConnectHost = request.host
            var nextConnectPort = request.port
            var upstreamHopEntry: OpenedHopEntry? = null

            if (jumpHops.isNotEmpty()) {
                nextConnectHost = jumpHops.first().host
                nextConnectPort = jumpHops.first().port

                for (index in jumpHops.indices) {
                    val hop = jumpHops[index]
                    val downstreamHost = if (index + 1 < jumpHops.size) {
                        jumpHops[index + 1].host
                    } else {
                        request.host
                    }
                    val downstreamPort = if (index + 1 < jumpHops.size) {
                        jumpHops[index + 1].port
                    } else {
                        request.port
                    }

                    val hopSpec = SshHopEndpointSpec(
                        serverId = hop.serverId,
                        displayLabel = hop.displayLabel,
                        logicalHost = hop.host,
                        logicalPort = hop.port,
                        connectHost = nextConnectHost,
                        connectPort = nextConnectPort,
                        username = hop.username,
                        authMethod = hop.authMethod,
                        secret = hop.secret,
                        passphrase = hop.passphrase,
                        expectedHostKeyFingerprint = hop.expectedHostKeyFingerprint,
                        allowHostKeyMismatchOverride = hop.allowHostKeyMismatchOverride,
                    )

                    val hopEntry: OpenedHopEntry
                    val hopVerification: HostKeyVerificationResult?
                    try {
                        val hopSession = sessionConnector.createSession(hopSpec)
                        hopEntry = registerHopSession(hopSession)
                        hopVerification = hopSession.connect(request.connectTimeoutMillis)
                        val forwardedPort = hopSession.setPortForwardingL(
                            bindAddress = LOOPBACK_BIND_ADDRESS,
                            localPort = 0,
                            targetHost = downstreamHost,
                            targetPort = downstreamPort,
                            connectTimeoutMillis = request.connectTimeoutMillis,
                        )
                        hopEntry.forwardedLocalPort.set(forwardedPort)
                        if (closedFlag.get()) {
                            val portToDelete = hopEntry.forwardedLocalPort.getAndSet(-1)
                            if (portToDelete > 0) {
                                runCatching { hopSession.delPortForwardingL(LOOPBACK_BIND_ADDRESS, portToDelete) }
                            }
                            runCatching { hopSession.disconnect() }
                            throw CancellationException("SSH 会话已取消")
                        }
                        nextConnectHost = LOOPBACK_BIND_ADDRESS
                        nextConnectPort = forwardedPort
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (mismatch: SshHostKeyMismatchException) {
                        throw mismatch
                    } catch (jumpEx: SshJumpHostConnectionException) {
                        throw jumpEx
                    } catch (t: Throwable) {
                        val causeDetail = describeConnectionFailureCause(
                            throwable = t,
                            tunnelDiagnostic = upstreamHopEntry?.session?.lastTunnelError,
                            isViaJumpTunnel = index > 0,
                            targetEndpoint = formatEndpoint(hop.host, hop.port),
                        )
                        val hopEndpoint = formatEndpoint(hop.host, hop.port)
                        val prefix = if (index == 0) {
                            "跳板机连接失败（${hop.displayLabel} · $hopEndpoint）"
                        } else {
                            val prevLabel = jumpHops[index - 1].displayLabel
                            "跳板机连接失败（经 $prevLabel 连接跳板 ${hop.displayLabel} · $hopEndpoint）"
                        }
                        throw SshJumpHostConnectionException(
                            stage = SshJumpConnectionStage.JUMP_HOST,
                            hopServerId = hop.serverId,
                            hopDisplayName = hop.displayLabel,
                            hopEndpoint = hopEndpoint,
                            viaDisplayName = if (index > 0) jumpHops[index - 1].displayLabel else null,
                            message = "$prefix：$causeDetail",
                            cause = t,
                        )
                    }

                    if (hopVerification != null) {
                        onHostKeyObserved(hopVerification, hop.serverId)
                    }
                    upstreamHopEntry = hopEntry
                }
            }

            val targetSpec = SshHopEndpointSpec(
                serverId = request.serverId,
                displayLabel = targetLabel,
                logicalHost = request.host,
                logicalPort = request.port,
                connectHost = nextConnectHost,
                connectPort = nextConnectPort,
                username = request.username,
                authMethod = request.authMethod,
                secret = request.secret,
                passphrase = request.passphrase,
                expectedHostKeyFingerprint = request.expectedHostKeyFingerprint,
                allowHostKeyMismatchOverride = request.allowHostKeyMismatchOverride,
            )

            val targetEntry: OpenedHopEntry
            val targetVerification: HostKeyVerificationResult?
            try {
                val targetSession = sessionConnector.createSession(targetSpec)
                targetEntry = registerHopSession(targetSession)
                targetVerification = targetSession.connect(request.connectTimeoutMillis)
            } catch (ce: CancellationException) {
                throw ce
            } catch (mismatch: SshHostKeyMismatchException) {
                throw mismatch
            } catch (jumpEx: SshJumpHostConnectionException) {
                throw jumpEx
            } catch (t: Throwable) {
                if (jumpHops.isEmpty()) {
                    throw t
                }
                val jumpChainSummary = jumpHops.joinToString(" -> ") { it.displayLabel }
                val targetEndpoint = formatEndpoint(request.host, request.port)
                val causeDetail = describeConnectionFailureCause(
                    throwable = t,
                    tunnelDiagnostic = upstreamHopEntry?.session?.lastTunnelError,
                    isViaJumpTunnel = true,
                    targetEndpoint = targetEndpoint,
                )
                throw SshJumpHostConnectionException(
                    stage = SshJumpConnectionStage.TARGET_VIA_JUMP,
                    hopServerId = request.serverId,
                    hopDisplayName = targetLabel,
                    hopEndpoint = targetEndpoint,
                    viaDisplayName = jumpChainSummary,
                    message = "目标经跳板连接失败（经跳板「$jumpChainSummary」连接目标「$targetLabel」$targetEndpoint）：$causeDetail",
                    cause = t,
                )
            }

            if (targetVerification != null) {
                onHostKeyObserved(targetVerification, request.serverId)
            }
            if (closedFlag.get()) {
                throw CancellationException("SSH 会话已取消")
            }
            return TunnelConnection(
                targetSession = targetEntry.session,
                closeLock = closeLock,
                openedHops = openedHops,
                closedFlag = closedFlag,
            )
    }

    override fun execute(
        request: SshConnectionRequest,
        command: String,
    ): Flow<SshStreamEvent> = callbackFlow {
        val closeLock = Any()
        val openedHops = ArrayList<OpenedHopEntry>(2)
        val channelRef = AtomicReference<ManagedExecChannel?>(null)
        val closedFlag = AtomicBoolean(false)
        val activeTeardownLatch = AtomicReference<CountDownLatch?>(null)

        fun disconnectQuietly(async: Boolean = false) {
            if (!closedFlag.compareAndSet(false, true)) return
            val chToDisconnect = channelRef.getAndSet(null)
            val snapshot = synchronized(closeLock) {
                openedHops.toList().also { openedHops.clear() }
            }
            if (chToDisconnect == null && snapshot.isEmpty()) return
            val disconnectTask = {
                // 1. Close remote command channel on target first
                runCatching { chToDisconnect?.disconnect() }

                // 2. Close SSH sessions strictly in reverse order (target session first, then inner-to-outer jump hosts)
                for (index in snapshot.indices.reversed()) {
                    val entry = snapshot[index]
                    val forwardedPort = entry.forwardedLocalPort.getAndSet(-1)
                    if (forwardedPort > 0) {
                        runCatching { entry.session.delPortForwardingL(LOOPBACK_BIND_ADDRESS, forwardedPort) }
                    }
                    runCatching { entry.session.disconnect() }
                }
            }
            if (async) {
                val doneLatch = CountDownLatch(1)
                activeTeardownLatch.set(doneLatch)
                dispatchDisconnectAsync {
                    try {
                        disconnectTask()
                    } finally {
                        doneLatch.countDown()
                    }
                }
            } else {
                disconnectTask()
            }
        }

        val workerJob = launch(ioDispatcher) {
            try {
                val tunnel = openTunnelConnection(
                    request = request,
                    closeLock = closeLock,
                    openedHops = openedHops,
                    closedFlag = closedFlag,
                    onHostKeyObserved = { verification, serverId ->
                        trySend(
                            SshStreamEvent.HostKeyObserved(
                                verification = verification,
                                serverId = serverId,
                            ),
                        )
                    },
                )
                trySend(SshStreamEvent.Connected)

                if (closedFlag.get()) {
                    throw CancellationException("SSH 会话已取消")
                }

                val initialPtySize = SshPtySize(
                    cols = request.ptyCols,
                    rows = request.ptyRows,
                    widthPx = request.ptyWidthPx,
                    heightPx = request.ptyHeightPx,
                ).normalized()

                val isInteractiveShell = request.interactiveShell || command.isBlank()
                val channel = if (isInteractiveShell) {
                    tunnel.targetSession.openShellChannel()
                } else {
                    tunnel.targetSession.openExecChannel()
                }
                channelRef.set(channel)
                if (closedFlag.get()) {
                    runCatching { channelRef.getAndSet(null)?.disconnect() }
                    throw CancellationException("SSH 会话已取消")
                }
                if (!isInteractiveShell) {
                    channel.setCommand(command)
                }
                channel.setInputStream(null)
                channel.setPty(true)
                channel.setPtyType(
                    request.ptyType,
                    initialPtySize.cols,
                    initialPtySize.rows,
                    initialPtySize.widthPx,
                    initialPtySize.heightPx,
                )

                val remoteStdin = channel.outputStream
                val reader = InputStreamReader(channel.inputStream, StandardCharsets.UTF_8)
                channel.connect(request.connectTimeoutMillis)

                val ptyResizeQueue = Channel<SshPtySize>(Channel.CONFLATED)
                var lastAppliedPtySize = initialPtySize
                val ptyResizeJob = launch(ioDispatcher) {
                    for (requestedSize in ptyResizeQueue) {
                        if (closedFlag.get() || channel.isClosed) break
                        val normalized = requestedSize.normalized()
                        if (normalized != lastAppliedPtySize) {
                            runCatching {
                                channel.setPtySize(
                                    normalized.cols,
                                    normalized.rows,
                                    normalized.widthPx,
                                    normalized.heightPx,
                                )
                                lastAppliedPtySize = normalized
                            }
                        }
                    }
                }
                try {
                    coroutineContext[com.nodeseek.app.domain.ssh.SshStdinCallbackContext]?.onStdinReady?.invoke(
                        com.nodeseek.app.domain.ssh.SshStdinWriter { input ->
                            if (!closedFlag.get() && input.isNotEmpty()) {
                                runCatching {
                                    synchronized(remoteStdin) {
                                        remoteStdin.write(input.toByteArray(StandardCharsets.UTF_8))
                                        remoteStdin.flush()
                                    }
                                }
                            }
                        },
                    )
                    coroutineContext[SshPtyResizeCallbackContext]?.onPtyResizerReady?.invoke(
                        SshPtyResizer { nextSize ->
                            if (!closedFlag.get() && !channel.isClosed) {
                                ptyResizeQueue.trySend(nextSize.normalized())
                            }
                        },
                    )

                    val buffer = CharArray(STREAM_READ_BUFFER_CHARS)
                    while (!closedFlag.get()) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            val chunk = String(buffer, 0, count)
                            send(SshStreamEvent.OutputChunk(chunk))
                        }
                    }

                    // Wait briefly for remote exit status if the stream closed right before status packet
                    var waitAttempts = 0
                    while (!channel.isClosed && !closedFlag.get() && waitAttempts < EXIT_STATUS_POLL_ATTEMPTS) {
                        Thread.sleep(EXIT_STATUS_POLL_MS)
                        waitAttempts++
                    }

                    if (!closedFlag.get()) {
                        val exitCode = channel.exitStatus
                        send(SshStreamEvent.Completed(exitCode = exitCode))
                    }
                    close()
                } finally {
                    ptyResizeQueue.close()
                    ptyResizeJob.cancel()
                }
            } catch (ce: CancellationException) {
                disconnectQuietly()
                throw ce
            } catch (t: Throwable) {
                if (closedFlag.get()) {
                    close()
                } else {
                    close(t)
                }
            } finally {
                disconnectQuietly(async = false)
                awaitTeardownLatchQuietly(activeTeardownLatch.getAndSet(null))
            }
        }

        awaitClose {
            disconnectQuietly(async = true)
            workerJob.cancel()
        }
    }

    private fun normalizePrivateKey(rawKey: String): String = Companion.normalizePrivateKey(rawKey)

    private suspend fun resolveEffectiveJumpHops(request: SshConnectionRequest): List<SshJumpHop> {
        if (request.jumpHosts.isNotEmpty()) {
            return request.jumpHosts
        }
        val rawJumpId = SshJumpHostResolver.normalizeJumpHostId(request.jumpHostId) ?: return emptyList()
        val vault = vaultRepository ?: throw SshJumpHostConnectionException(
            stage = SshJumpConnectionStage.JUMP_HOST,
            hopServerId = rawJumpId,
            hopDisplayName = rawJumpId,
            hopEndpoint = rawJumpId,
            message = "跳板机连接失败：未提供跳板机解密凭据",
        )
        vault.ensureLoaded()
        val servers = vault.serversFlow.value
        val matchedTarget = request.serverId?.let { id -> servers.firstOrNull { it.id == id } }
        val targetProfile = (matchedTarget ?: SshServerProfile(
            id = request.serverId ?: "__transient_target__",
            alias = request.alias,
            host = request.host,
            port = request.port,
            username = request.username,
            authMethod = request.authMethod,
            jumpHostId = rawJumpId,
        )).copy(jumpHostId = rawJumpId)

        return SshJumpHostResolver.resolveAndDecryptJumpHops(
            vaultRepository = vault,
            target = targetProfile,
            allowHostKeyMismatchOverride = false,
            mismatchOverrideServerId = request.serverId,
        )
    }

    private object DefaultJschSessionConnector : SshSessionConnector {
        override fun createSession(spec: SshHopEndpointSpec): ManagedSshSession {
            val observedHostKeyRef = AtomicReference<HostKeyVerificationResult?>(null)
            val mismatchErrorRef = AtomicReference<SshHostKeyMismatchException?>(null)
            val tunnelDiagnosticRef = AtomicReference<String?>(null)

            val jsch = JSch()
            jsch.instanceLogger = HopDiagnosticLogger(tunnelDiagnosticRef)
            jsch.hostKeyRepository = TofuHostKeyRepository(
                spec = spec,
                observedRef = observedHostKeyRef,
                mismatchRef = mismatchErrorRef,
            )

            if (spec.authMethod == SshAuthMethod.PRIVATE_KEY) {
                val normalizedKey = normalizePrivateKey(spec.secret)
                require(normalizedKey.isNotEmpty()) { "私钥内容不能为空" }
                val keyBytes = normalizedKey.toByteArray(StandardCharsets.UTF_8)
                val passphraseBytes = spec.passphrase
                    ?.takeIf { it.isNotEmpty() }
                    ?.toByteArray(StandardCharsets.UTF_8)
                jsch.addIdentity(
                    "anode-${spec.username}-${spec.logicalHost}",
                    keyBytes,
                    null,
                    passphraseBytes,
                )
            }

            val session = jsch.getSession(spec.username, spec.connectHost, spec.connectPort)
            val config = Properties().apply {
                put("StrictHostKeyChecking", "yes")
                put(
                    "PreferredAuthentications",
                    when (spec.authMethod) {
                        SshAuthMethod.PRIVATE_KEY -> "publickey"
                        SshAuthMethod.PASSWORD -> "password,keyboard-interactive"
                    },
                )
            }
            session.setConfig(config)
            session.serverAliveInterval = SERVER_ALIVE_INTERVAL_MS
            session.serverAliveCountMax = SERVER_ALIVE_COUNT_MAX

            if (spec.authMethod == SshAuthMethod.PASSWORD) {
                session.setPassword(spec.secret)
                session.userInfo = PasswordAndInteractiveUserInfo(spec.secret)
            }

            return JschManagedSshSession(
                session = session,
                observedHostKeyRef = observedHostKeyRef,
                mismatchErrorRef = mismatchErrorRef,
                tunnelDiagnosticRef = tunnelDiagnosticRef,
            )
        }
    }

    private class JschManagedSshSession(
        private val session: Session,
        private val observedHostKeyRef: AtomicReference<HostKeyVerificationResult?>,
        private val mismatchErrorRef: AtomicReference<SshHostKeyMismatchException?>,
        private val tunnelDiagnosticRef: AtomicReference<String?>,
    ) : ManagedSshSession {

        override val lastTunnelError: String?
            get() = tunnelDiagnosticRef.get()

        override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult? {
            try {
                session.connect(connectTimeoutMillis)
            } catch (t: Throwable) {
                mismatchErrorRef.get()?.let { mismatch ->
                    throw mismatch
                }
                throw t
            }
            return observedHostKeyRef.get()
        }

        override fun setPortForwardingL(
            bindAddress: String,
            localPort: Int,
            targetHost: String,
            targetPort: Int,
            connectTimeoutMillis: Int,
        ): Int = session.setPortForwardingL(
            bindAddress,
            localPort,
            targetHost,
            targetPort,
            null,
            connectTimeoutMillis,
        )

        override fun delPortForwardingL(bindAddress: String, localPort: Int) {
            session.delPortForwardingL(bindAddress, localPort)
        }

        override fun openExecChannel(): ManagedExecChannel {
            val channel = session.openChannel("exec") as ChannelExec
            return JschManagedExecChannel(channel)
        }

        override fun openShellChannel(): ManagedExecChannel {
            val channel = session.openChannel("shell") as ChannelShell
            return JschManagedShellChannel(channel)
        }

        override fun openSftpChannel(): ManagedSftpChannel {
            val channel = session.openChannel("sftp") as ChannelSftp
            return JschManagedSftpChannel(channel)
        }

        override fun disconnect() {
            session.disconnect()
        }
    }

    private class JschManagedShellChannel(
        private val channel: ChannelShell,
    ) : ManagedExecChannel {
        override val inputStream: InputStream
            get() = channel.inputStream
        override val outputStream: OutputStream
            get() = channel.outputStream
        override val isClosed: Boolean
            get() = channel.isClosed
        override val exitStatus: Int
            get() = channel.exitStatus

        override fun setInputStream(inputStream: InputStream?) {
            channel.setInputStream(inputStream)
        }

        override fun setPty(enable: Boolean) {
            channel.setPty(enable)
        }

        override fun setPtyType(ptyType: String, col: Int, row: Int, wp: Int, hp: Int) {
            channel.setPtyType(ptyType, col, row, wp, hp)
        }

        override fun setPtySize(col: Int, row: Int, wp: Int, hp: Int) {
            channel.setPtySize(col, row, wp, hp)
        }

        override fun connect(connectTimeoutMillis: Int) {
            channel.connect(connectTimeoutMillis)
        }

        override fun disconnect() {
            channel.disconnect()
        }
    }

    private class JschManagedExecChannel(
        private val channel: ChannelExec,
    ) : ManagedExecChannel {
        override val inputStream: InputStream
            get() = channel.inputStream
        override val outputStream: OutputStream
            get() = channel.outputStream
        override val isClosed: Boolean
            get() = channel.isClosed
        override val exitStatus: Int
            get() = channel.exitStatus

        override fun setCommand(command: String) {
            channel.setCommand(command)
        }

        override fun setInputStream(inputStream: InputStream?) {
            channel.setInputStream(inputStream)
        }

        override fun setPty(enable: Boolean) {
            channel.setPty(enable)
        }

        override fun setPtyType(ptyType: String, col: Int, row: Int, wp: Int, hp: Int) {
            channel.setPtyType(ptyType, col, row, wp, hp)
        }

        override fun setPtySize(col: Int, row: Int, wp: Int, hp: Int) {
            channel.setPtySize(col, row, wp, hp)
        }

        override fun connect(connectTimeoutMillis: Int) {
            channel.connect(connectTimeoutMillis)
        }

        override fun disconnect() {
            channel.disconnect()
        }
    }

    private class HopDiagnosticLogger(
        private val diagnosticRef: AtomicReference<String?>,
    ) : Logger {
        override fun isEnabled(level: Int): Boolean = level >= Logger.WARN

        override fun log(level: Int, message: String?) {
            val clean = message?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (level >= Logger.WARN && (
                    clean.contains("DirectTCPIP", ignoreCase = true) ||
                        clean.contains("PortForwarding", ignoreCase = true) ||
                        clean.contains("connect failed", ignoreCase = true) ||
                        clean.contains("prohibited", ignoreCase = true) ||
                        clean.contains("refused", ignoreCase = true)
                    )
            ) {
                diagnosticRef.set(clean)
            }
        }
    }

    private class TofuHostKeyRepository(
        private val spec: SshHopEndpointSpec,
        private val observedRef: AtomicReference<HostKeyVerificationResult?>,
        private val mismatchRef: AtomicReference<SshHostKeyMismatchException?>,
    ) : HostKeyRepository {

        override fun check(host: String, key: ByteArray): Int {
            val fingerprint = HostKeyTrustPolicy.computeSha256Fingerprint(key)
            val algorithm = runCatching { HostKey(spec.logicalHost, key).type }.getOrDefault("unknown")
            val hostKeyInfo = HostKeyInfo(
                host = spec.logicalHost,
                port = spec.logicalPort,
                algorithm = algorithm,
                fingerprintSha256 = fingerprint,
            )
            val verification = HostKeyTrustPolicy.verify(
                expectedFingerprint = spec.expectedHostKeyFingerprint,
                actual = hostKeyInfo,
            )
            observedRef.set(verification)

            return when (verification) {
                is HostKeyVerificationResult.Trusted,
                is HostKeyVerificationResult.FirstUseTrust,
                -> HostKeyRepository.OK

                is HostKeyVerificationResult.KeyChangedWarning -> {
                    if (spec.allowHostKeyMismatchOverride) {
                        HostKeyRepository.OK
                    } else {
                        mismatchRef.set(
                            SshHostKeyMismatchException(
                                expectedFingerprint = verification.expectedFingerprint,
                                actualHostKey = verification.actualHostKey,
                                serverId = spec.serverId,
                                serverAlias = spec.displayLabel,
                            ),
                        )
                        HostKeyRepository.CHANGED
                    }
                }
            }
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "anode-tofu-memory-repo"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    internal class PasswordAndInteractiveUserInfo(
        private val password: String,
    ) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = password
        override fun promptPassword(message: String?): Boolean = true
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit

        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<out String>?,
            echo: BooleanArray?,
        ): Array<String>? {
            val prompts = prompt ?: return emptyArray()
            if (prompts.isEmpty()) return emptyArray()
            // Only answer a single hidden password challenge; refuse multi-prompt flows,
            // echoed inputs, or 2FA/OTP/verification challenges to prevent leaking the password.
            if (prompts.size != 1) return null
            if (echo?.getOrNull(0) == true) return null
            if (isNonPasswordInteractivePrompt(prompts[0])) return null
            return arrayOf(password)
        }

        private fun isNonPasswordInteractivePrompt(promptText: String): Boolean {
            val lower = promptText.lowercase()
            return NON_PASSWORD_PROMPT_KEYWORDS.any { keyword -> lower.contains(keyword) }
        }

        private companion object {
            val NON_PASSWORD_PROMPT_KEYWORDS: List<String> = listOf(
                "verification",
                "authenticator",
                "one-time",
                "otp",
                "totp",
                "2fa",
                "mfa",
                "token",
                "passcode",
                "duo",
                "验证码",
                "动态码",
                "二次验证",
                "口令码",
            )
        }
    }

    companion object {
        internal const val LOOPBACK_BIND_ADDRESS: String = "127.0.0.1"
        private const val STREAM_READ_BUFFER_CHARS: Int = 4096
        private const val SERVER_ALIVE_INTERVAL_MS: Int = 15_000
        private const val SERVER_ALIVE_COUNT_MAX: Int = 4
        private const val EXIT_STATUS_POLL_MS: Long = 50L
        private const val EXIT_STATUS_POLL_ATTEMPTS: Int = 40
        private const val ASYNC_TEARDOWN_AWAIT_SECONDS: Long = 5L
        private val asyncDisconnectThreadSeq = AtomicInteger(0)
        private val asyncDisconnectExecutor: ExecutorService by lazy {
            ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(),
            ) { runnable ->
                Thread(runnable, "JSchAsyncDisconnect-${asyncDisconnectThreadSeq.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }.apply {
                allowCoreThreadTimeOut(true)
            }
        }

        private fun dispatchDisconnectAsync(action: () -> Unit) {
            runCatching {
                asyncDisconnectExecutor.execute {
                    runCatching(action)
                }
            }.onFailure {
                runCatching(action)
            }
        }

        private fun awaitTeardownLatchQuietly(latch: CountDownLatch?) {
            if (latch == null) return
            runCatching {
                latch.await(ASYNC_TEARDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)
            }
        }

        internal fun normalizePrivateKey(rawKey: String): String {
            val cleaned = rawKey
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim()
            if (cleaned.isEmpty()) return ""
            return if (cleaned.endsWith('\n')) cleaned else "$cleaned\n"
        }

        private fun formatEndpoint(host: String, port: Int): String =
            if (port == SshServerProfile.DEFAULT_PORT) host.trim() else "${host.trim()}:$port"

        internal fun describeConnectionFailureCause(
            throwable: Throwable,
            tunnelDiagnostic: String? = null,
            isViaJumpTunnel: Boolean = false,
            targetEndpoint: String = "",
        ): String {
            val raw = throwable.message?.trim().orEmpty()
            val diag = tunnelDiagnostic?.trim().orEmpty()
            return when {
                raw.contains("Auth fail", ignoreCase = true) ||
                    raw.contains("Auth cancel", ignoreCase = true) ->
                    "SSH 认证失败，请检查用户名、密码或私钥（及私钥口令）"

                raw.contains("私钥内容不能为空") ->
                    "私钥内容不能为空"

                raw.contains("invalid privatekey", ignoreCase = true) ||
                    raw.contains("decrypt", ignoreCase = true) ->
                    "私钥格式无效或私钥口令错误"

                diag.contains("administratively prohibited", ignoreCase = true) ->
                    "跳板机拒绝 TCP 端口转发（请确认跳板机 sshd_config 已启用 AllowTcpForwarding yes）"

                raw.contains("Connection refused", ignoreCase = true) ||
                    diag.contains("Connection refused", ignoreCase = true) ->
                    "连接被拒绝，请确认 SSH 服务端口已开放"

                raw.contains("timeout", ignoreCase = true) ||
                    raw.contains("timed out", ignoreCase = true) ||
                    diag.contains("timeout", ignoreCase = true) ||
                    diag.contains("timed out", ignoreCase = true) ->
                    "连接超时，请检查主机地址、端口或防火墙策略"

                raw.contains("UnknownHostException", ignoreCase = true) ||
                    raw.contains("Unable to resolve host", ignoreCase = true) ->
                    "无法解析主机域名，请检查地址拼写或 DNS"

                isViaJumpTunnel && (
                    raw.contains("End of IO Stream Read", ignoreCase = true) ||
                        raw.contains("connection is closed by foreign host", ignoreCase = true) ||
                        diag.isNotEmpty()
                    ) -> {
                    if (diag.isNotEmpty()) {
                        "经跳板建立端口转发通道失败（$diag）"
                    } else {
                        val endpointHint = if (targetEndpoint.isNotEmpty()) " $targetEndpoint" else ""
                        "经跳板建立转发通道中断，请确认跳板机可访问目标主机$endpointHint 且允许 TCP 转发"
                    }
                }

                raw.isNotEmpty() -> raw
                else -> throwable.javaClass.simpleName
            }
        }
    }
}
