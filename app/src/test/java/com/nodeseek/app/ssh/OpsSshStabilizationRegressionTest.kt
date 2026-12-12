package com.nodeseek.app.ssh

import androidx.compose.ui.graphics.Color
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import com.nodeseek.app.data.ssh.JSchSshTransport
import com.nodeseek.app.data.ssh.JschSftpClient
import com.nodeseek.app.data.ssh.ManagedExecChannel
import com.nodeseek.app.data.ssh.ManagedSftpChannel
import com.nodeseek.app.data.ssh.ManagedSshSession
import com.nodeseek.app.data.ssh.SftpAttrs
import com.nodeseek.app.data.ssh.SftpLsEntry
import com.nodeseek.app.data.ssh.SshServerVault
import com.nodeseek.app.data.ssh.SshSessionConnector
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.InMemoryTestCipher
import com.nodeseek.app.domain.ssh.LiteSshExecutionEvent
import com.nodeseek.app.domain.ssh.LiteSshExecutor
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshAutoRespondConfig
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshStdinWriter
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.ui.ssh.ForegroundServiceContractCoordinator
import com.nodeseek.app.ui.ssh.LiteSshForegroundService
import com.nodeseek.app.ui.ssh.LiteSshSessionManager
import com.nodeseek.app.ui.ssh.SshTerminalConsoleBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class OpsSshStabilizationRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        SshTerminalConsoleBuffer.clearStaticCache()
        Dispatchers.resetMain()
    }

    private fun createVault(name: String): SshServerVault = SshServerVault(
        vaultFile = File(tempFolder.root, name),
        cipher = InMemoryTestCipher(),
        ioDispatcher = testDispatcher,
    )

    @Test
    fun `stalled SSH session stdin writer never blocks keystrokes on a newly started session`() = runBlocking {
        val vault = createVault("stdin_isolation_vault.json")
        val server = vault.saveServer(
            SshServerDraft(
                alias = "Stall Isolation VPS",
                host = "198.51.100.90",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )

        val session1WriteEntered = CountDownLatch(1)
        val releaseSession1Write = CountDownLatch(1)
        val session2ReceivedLatch = CountDownLatch(1)
        val session2Received = AtomicReference<String?>(null)
        val sessionCounter = AtomicInteger(0)

        val transport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> =
                error("Expected 3-arg execute")

            override fun execute(
                request: SshConnectionRequest,
                command: String,
                onStdinReady: (SshStdinWriter) -> Unit,
            ): Flow<SshStreamEvent> = flow {
                val id = sessionCounter.incrementAndGet()
                emit(SshStreamEvent.Connected)
                if (id == 1) {
                    onStdinReady(
                        SshStdinWriter {
                            session1WriteEntered.countDown()
                            // Simulate a half-open TCP socket stalled for up to 60s
                            releaseSession1Write.await(10, TimeUnit.SECONDS)
                        },
                    )
                } else {
                    onStdinReady(
                        SshStdinWriter { payload ->
                            session2Received.set(payload)
                            session2ReceivedLatch.countDown()
                        },
                    )
                }
                awaitCancellation()
            }
        }

        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = transport, outputThrottleMillis = 0L),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
        )

        try {
            // Session 1 enters a blocking stdin write
            manager.openInteractiveTerminal(server.id)
            manager.sendTerminalInput("stalled-key")
            assertTrue("Session 1 stdin write must start blocking", session1WriteEntered.await(3, TimeUnit.SECONDS))

            // Start Session 2 while Session 1's write thread is still stalled
            manager.openInteractiveTerminal(server.id)
            manager.sendTerminalInput("fresh-key")

            assertTrue(
                "Session 2 keystroke must NOT be blocked behind Session 1's stalled stdin writer",
                session2ReceivedLatch.await(2, TimeUnit.SECONDS),
            )
            assertEquals("fresh-key", session2Received.get())
        } finally {
            releaseSession1Write.countDown()
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `LiteSshExecutor dispatches auto-responder writes on stdinWriteDispatcher without blocking processingDispatcher`() = runBlocking {
        val writerThreadName = AtomicReference<String?>(null)
        val writeDone = CountDownLatch(1)
        val gate = Channel<String>(Channel.UNLIMITED)

        val transport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> =
                error("Expected 3-arg execute")

            override fun execute(
                request: SshConnectionRequest,
                command: String,
                onStdinReady: (SshStdinWriter) -> Unit,
            ): Flow<SshStreamEvent> = flow {
                onStdinReady { payload ->
                    writerThreadName.set(Thread.currentThread().name)
                    gate.trySend(payload)
                    writeDone.countDown()
                }
                emit(SshStreamEvent.Connected)
                emit(SshStreamEvent.OutputChunk("Proceed? [y/N]: "))
                val reply = gate.receive()
                emit(SshStreamEvent.OutputChunk("$reply\ndone\n"))
                emit(SshStreamEvent.Completed(0))
            }
        }

        val events = mutableListOf<LiteSshExecutionEvent>()
        LiteSshExecutor(
            transport = transport,
            outputThrottleMillis = 0L,
            processingDispatcher = Dispatchers.Default,
            stdinWriteDispatcher = Dispatchers.IO,
        ).runCommand(
            request = SshConnectionRequest(host = "198.51.100.91"),
            command = "./bench.sh",
            autoRespondConfig = SshAutoRespondConfig(enabled = true, idleDebounceMillis = 0L),
        ).collect { events += it }

        assertTrue(writeDone.await(3, TimeUnit.SECONDS))
        assertNotNull(writerThreadName.get())
        assertEquals(1, events.filterIsInstance<LiteSshExecutionEvent.AutoResponded>().size)
    }

    @Test
    fun `JSchSshTransport invokeOnCompletion disconnects asynchronously without blocking cancelling thread`() = runBlocking {
        val connectEntered = CountDownLatch(1)
        val unblockConnect = CountDownLatch(1)
        val disconnectThreadName = AtomicReference<String?>(null)
        val teardownLog = Collections.synchronizedList(mutableListOf<String>())

        val connector = SshSessionConnector { spec ->
            object : ManagedSshSession {
                override val lastTunnelError: String? = null
                override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult? {
                    connectEntered.countDown()
                    unblockConnect.await(5, TimeUnit.SECONDS)
                    throw IOException("Disconnected during cancel")
                }

                override fun setPortForwardingL(
                    bindAddress: String,
                    localPort: Int,
                    targetHost: String,
                    targetPort: Int,
                    connectTimeoutMillis: Int,
                ): Int = 0

                override fun delPortForwardingL(bindAddress: String, localPort: Int) = Unit
                override fun openExecChannel(): ManagedExecChannel = error("unused")
                override fun disconnect() {
                    disconnectThreadName.set(Thread.currentThread().name)
                    // Simulate slow socket disconnect (~200ms) that MUST NOT block job.cancel()
                    Thread.sleep(200L)
                    teardownLog += "disconnect:${spec.logicalHost}"
                    unblockConnect.countDown()
                }
            }
        }

        val transport = JSchSshTransport(
            ioDispatcher = Dispatchers.IO,
            vaultRepository = null,
            sessionConnector = connector,
        )
        val job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                transport.openSftpSession(
                    SshConnectionRequest(
                        host = "198.51.100.92",
                        port = 22,
                        username = "root",
                        authMethod = SshAuthMethod.PASSWORD,
                        secret = "pw",
                    ),
                )
            }
        }

        assertTrue(connectEntered.await(3, TimeUnit.SECONDS))
        val callerThread = Thread.currentThread().name
        val cancelStartNanos = System.nanoTime()
        job.cancel()
        val cancelElapsedMs = (System.nanoTime() - cancelStartNanos) / 1_000_000L
        job.join()

        assertTrue("job.cancel() must return immediately without blocking on 200ms disconnect (took ${cancelElapsedMs}ms)", cancelElapsedMs < 100L)
        assertNotNull(disconnectThreadName.get())
        assertTrue(
            "Disconnect must execute on async disconnect pool instead of caller thread ($callerThread -> ${disconnectThreadName.get()})",
            disconnectThreadName.get()!!.startsWith("JSchAsyncDisconnect-"),
        )
        assertEquals(listOf("disconnect:198.51.100.92"), teardownLog)
    }

    @Test
    fun `runOneShotCommand returns complete ANSI and plain output via lazy snapshot materialization`() = runBlocking {
        val vault = createVault("oneshot_lazy_vault.json")
        val server = vault.saveServer(
            SshServerDraft(
                alias = "OneShot VPS",
                host = "198.51.100.93",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )
        val transport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Connected)
                repeat(40) { idx ->
                    emit(SshStreamEvent.OutputChunk("\u001B[32mline-$idx\u001B[0m\n"))
                }
                emit(SshStreamEvent.Completed(exitCode = 0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = transport, outputThrottleMillis = 0L),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
        )
        try {
            val res = manager.runOneShotCommand(profile = server, command = "seq 40").getOrThrow()
            assertEquals(0, res.exitCode)
            assertTrue(res.plainOutput.contains("line-0"))
            assertTrue(res.plainOutput.contains("line-39"))
            assertFalse(res.plainOutput.contains("\u001B["))
            assertTrue(res.sanitizedAnsiOutput.contains("\u001B[32m"))
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `sessionRuns enforces MAX_SESSION_RUNS cap and SshTerminalConsoleBuffer enforces bounded static cache`() = runBlocking {
        val vault = createVault("session_runs_cap_vault.json")
        val server = vault.saveServer(
            SshServerDraft(
                alias = "Bounded Runs VPS",
                host = "198.51.100.94",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )
        val runIdx = AtomicInteger(0)
        val transport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                val n = runIdx.incrementAndGet()
                emit(SshStreamEvent.Connected)
                emit(SshStreamEvent.OutputChunk("run-output-$n\n"))
                emit(SshStreamEvent.Completed(0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = transport, outputThrottleMillis = 0L),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
        )
        try {
            manager.selectServer(server.id)
            repeat(LiteSshSessionManager.MAX_SESSION_RUNS + 5) {
                manager.runSelectedPreset()
            }
            assertEquals(LiteSshSessionManager.MAX_SESSION_RUNS, manager.uiState.value.sessionRuns.size)
            assertTrue(manager.uiState.value.sessionRuns.last().sanitizedAnsiOutput.contains("run-output-${LiteSshSessionManager.MAX_SESSION_RUNS + 5}"))

            // Verify SshTerminalConsoleBuffer static cache respects entry and total-line caps & clears on clearSessionRuns
            SshTerminalConsoleBuffer.clearStaticCache()
            val bigText = (1..3_000).joinToString("\n") { "console line $it" }
            repeat(6) { idx ->
                SshTerminalConsoleBuffer.renderStaticTranscriptWithMetrics(
                    sourceKey = "run-$idx",
                    sanitizedAnsiText = bigText,
                    maskIp = false,
                    knownServerHost = null,
                    defaultForeground = Color.White,
                )
            }
            assertTrue(
                "Static cache entries must be capped at <= ${SshTerminalConsoleBuffer.MAX_STATIC_CACHE_ENTRIES}",
                SshTerminalConsoleBuffer.staticCacheSizeForTest() <= SshTerminalConsoleBuffer.MAX_STATIC_CACHE_ENTRIES,
            )
            assertTrue(
                "Static cache total lines must stay bounded <= ${SshTerminalConsoleBuffer.MAX_STATIC_CACHE_TOTAL_LINES}",
                SshTerminalConsoleBuffer.staticCacheTotalLinesForTest() <= SshTerminalConsoleBuffer.MAX_STATIC_CACHE_TOTAL_LINES,
            )

            manager.clearSessionRuns()
            assertEquals(0, SshTerminalConsoleBuffer.staticCacheSizeForTest())
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `JschSftpClient caps symlink stats and preserves existing remote file on cancelled upload or non-POSIX rename`() = runBlocking {
        val statCount = AtomicInteger(0)
        val files = linkedMapOf("/root/config.json" to "ORIGINAL_CONTENT".toByteArray(StandardCharsets.UTF_8))
        val failDirectOverwriteRename = AtomicBoolean(false)

        val channel = object : ManagedSftpChannel {
            override val isClosed: Boolean = false
            override fun connect(connectTimeoutMillis: Int) = Unit
            override fun pwd(): String = "/root"
            override fun getHome(): String = "/root"
            override fun ls(path: String): List<SftpLsEntry> =
                (1..100).map { idx -> SftpLsEntry("link_$idx", isDir = false, isLink = true) }

            override fun stat(path: String): SftpAttrs? {
                if (path.contains("link_")) {
                    statCount.incrementAndGet()
                    return SftpAttrs(isDir = false)
                }
                val data = files[path] ?: return null
                return SftpAttrs(isDir = false, sizeBytes = data.size.toLong())
            }

            override fun lstat(path: String): SftpAttrs? = stat(path)
            override fun get(path: String): InputStream = ByteArrayInputStream(files[path] ?: ByteArray(0))
            override fun get(path: String, skipOffsetBytes: Long): InputStream = get(path)
            override fun put(inputStream: InputStream, path: String, overwrite: Boolean) {
                files[path] = inputStream.readBytes()
            }

            override fun rename(oldPath: String, newPath: String) {
                if (failDirectOverwriteRename.get() && newPath in files) {
                    throw SftpException(ChannelSftp.SSH_FX_FAILURE, "SFTP v3 non-POSIX rename")
                }
                val bytes = files.remove(oldPath) ?: throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "missing")
                files[newPath] = bytes
            }

            override fun mkdir(path: String) = Unit
            override fun rm(path: String) {
                files.remove(path)
            }

            override fun rmdir(path: String) = Unit
            override fun disconnect() = Unit
        }

        val client = JschSftpClient(channel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        // 1. Symlink stat RPC storm capped at MAX_SYMLINK_STATS_PER_DIR (64)
        val listed = client.listDir("/usr/bin")
        assertEquals(100, listed.size)
        assertEquals(JschSftpClient.MAX_SYMLINK_STATS_PER_DIR, statCount.get())

        // 2. Upload overwriting existing file that fails mid-stream leaves original untouched & removes staging temp file
        val failingStream = object : InputStream() {
            private var emitted = 0
            override fun read(): Int {
                if (emitted++ < 4) return 'X'.code
                throw IOException("Network dropped mid-upload")
            }
        }
        val err = runCatching {
            client.uploadStream("/root/config.json", failingStream, overwrite = true)
        }.exceptionOrNull()
        assertNotNull(err)
        assertEquals("ORIGINAL_CONTENT", String(files["/root/config.json"]!!, StandardCharsets.UTF_8))
        assertEquals("Staging temp file must be cleaned up", setOf("/root/config.json"), files.keys)

        // 3. Non-POSIX SFTP v3 server (rejects rename over existing) succeeds atomically via rollback-aside rename
        failDirectOverwriteRename.set(true)
        val written = client.uploadStream(
            "/root/config.json",
            ByteArrayInputStream("NEW_CONFIG".toByteArray(StandardCharsets.UTF_8)),
            overwrite = true,
        )
        assertEquals(10L, written)
        assertEquals("NEW_CONFIG", String(files["/root/config.json"]!!, StandardCharsets.UTF_8))
        assertEquals("No leftover temp or prev files", setOf("/root/config.json"), files.keys)
    }

    @Test
    fun `ForegroundServiceContractCoordinator tracks startId and blocks stale stop from killing newly started session`() {
        val coordinator = ForegroundServiceContractCoordinator()
        val service = LiteSshForegroundService()

        // Session 1 starts and promotes with startId = 11
        assertEquals(
            ForegroundServiceContractCoordinator.StartDirective.START_FOREGROUND_SERVICE,
            coordinator.requestStartOrUpdate(),
        )
        assertTrue(coordinator.onServicePromotedToForeground(service = service, startId = 11))

        val stopPair = coordinator.requestStopWithStartId()
        assertNotNull(stopPair)
        assertEquals(service, stopPair!!.first)
        assertEquals(11, stopPair.second)
        assertTrue(coordinator.canStopFromController(service, expectedStartId = 11))

        // Before old stop executes, Session 2 starts -> old startId=11 stop must now be rejected
        assertEquals(
            ForegroundServiceContractCoordinator.StartDirective.START_FOREGROUND_SERVICE,
            coordinator.requestStartOrUpdate(),
        )
        assertFalse(
            "Stale stop from session 1 must NOT strip/stop newly started session 2",
            coordinator.canStopFromController(service, expectedStartId = 11),
        )
        assertTrue(coordinator.onServicePromotedToForeground(service = service, startId = 12))
        assertEquals(12, coordinator.requestStopWithStartId()?.second)
    }
}
