package com.nodeseek.app.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import com.nodeseek.app.data.ssh.JSchSshTransport
import com.nodeseek.app.data.ssh.JschSftpClient
import com.nodeseek.app.data.ssh.ManagedExecChannel
import com.nodeseek.app.data.ssh.ManagedSftpChannel
import com.nodeseek.app.data.ssh.ManagedSshSession
import com.nodeseek.app.data.ssh.SftpAttrs
import com.nodeseek.app.data.ssh.SftpLsEntry
import com.nodeseek.app.data.ssh.SshHopEndpointSpec
import com.nodeseek.app.data.ssh.SshSessionConnector
import com.nodeseek.app.data.ssh.SshServerVault
import com.nodeseek.app.domain.ssh.HostKeyInfo
import com.nodeseek.app.domain.ssh.HostKeyVerificationResult
import com.nodeseek.app.domain.ssh.InMemoryTestCipher
import com.nodeseek.app.domain.ssh.LiteSshExecutor
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshConnectionRequest
import com.nodeseek.app.domain.ssh.SshHostKeyMismatchException
import com.nodeseek.app.domain.ssh.SshServerDraft
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpEntry
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpQuickShortcuts
import com.nodeseek.app.domain.ssh.SshSftpRollbackResult
import com.nodeseek.app.domain.ssh.SshSftpTextContent
import com.nodeseek.app.domain.ssh.SshSftpTransport
import com.nodeseek.app.domain.ssh.SshSftpWriteResult
import com.nodeseek.app.domain.ssh.SshStreamEvent
import com.nodeseek.app.domain.ssh.SshTransport
import com.nodeseek.app.domain.ssh.isValidBakBackupFileName
import com.nodeseek.app.ui.ssh.LiteSshSessionManager
import com.nodeseek.app.ui.ssh.LiteSshViewModel
import com.nodeseek.app.ui.ssh.SshSftpOpenFileState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class JschSftpClientAndDrawerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeManagedSftpChannel(
        private val home: String = "/root",
    ) : ManagedSftpChannel {
        val dirs = mutableSetOf("/", "/root", "/etc", "/etc/ssh", "/var", "/var/log")
        val files = linkedMapOf<String, ByteArray>()
        val symlinks = linkedMapOf<String, String>()
        val opLog = mutableListOf<String>()
        var failPutOnBak = false
        var failPosixRenameOverExisting = false
        var closed = false

        override val isClosed: Boolean get() = closed

        override fun connect(connectTimeoutMillis: Int) {
            opLog += "connect"
        }

        override fun pwd(): String = home
        override fun getHome(): String = home

        override fun ls(path: String): List<SftpLsEntry> {
            opLog += "ls:$path"
            val result = mutableListOf(
                SftpLsEntry(".", isDir = true),
                SftpLsEntry("..", isDir = true),
            )
            val prefix = if (path == "/") "/" else "$path/"
            val seen = mutableSetOf<String>()
            for (d in dirs) {
                if (d != path && d.startsWith(prefix)) {
                    val rest = d.removePrefix(prefix)
                    if ('/' !in rest && rest.isNotEmpty() && seen.add(rest)) {
                        result += SftpLsEntry(rest, isDir = true, permissionsString = "drwxr-xr-x", modifiedEpochSeconds = 1000L)
                    }
                }
            }
            for ((f, bytes) in files) {
                if (f.startsWith(prefix)) {
                    val rest = f.removePrefix(prefix)
                    if ('/' !in rest && rest.isNotEmpty() && seen.add(rest)) {
                        result += SftpLsEntry(rest, isDir = false, sizeBytes = bytes.size.toLong(), permissionsString = "-rw-r--r--", modifiedEpochSeconds = 2000L)
                    }
                }
            }
            for ((s, _) in symlinks) {
                if (s.startsWith(prefix)) {
                    val rest = s.removePrefix(prefix)
                    if ('/' !in rest && rest.isNotEmpty() && seen.add(rest)) {
                        result += SftpLsEntry(rest, isDir = false, isLink = true, permissionsString = "lrwxrwxrwx")
                    }
                }
            }
            return result
        }

        override fun stat(path: String): SftpAttrs? {
            opLog += "stat:$path"
            val target = symlinks[path] ?: path
            if (target in dirs) return SftpAttrs(isDir = true, permissionsString = "drwxr-xr-x")
            val bytes = files[target] ?: return null
            return SftpAttrs(isDir = false, sizeBytes = bytes.size.toLong(), permissionsString = "-rw-r--r--")
        }

        override fun lstat(path: String): SftpAttrs? {
            opLog += "lstat:$path"
            if (path in symlinks) {
                return SftpAttrs(isDir = false, isLink = true, permissionsString = "lrwxrwxrwx")
            }
            return stat(path)
        }

        override fun get(path: String): InputStream {
            opLog += "get:$path"
            val bytes = files[path] ?: throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file")
            return ByteArrayInputStream(bytes)
        }

        override fun get(path: String, skipOffsetBytes: Long): InputStream {
            opLog += "get:$path@$skipOffsetBytes"
            val bytes = files[path] ?: throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file")
            val start = skipOffsetBytes.toInt().coerceIn(0, bytes.size)
            return ByteArrayInputStream(bytes.copyOfRange(start, bytes.size))
        }

        override fun put(inputStream: InputStream, path: String, overwrite: Boolean) {
            opLog += "put:$path"
            if (failPutOnBak && path.endsWith(".bak")) {
                throw SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "Permission denied")
            }
            files[path] = inputStream.readBytes()
        }

        override fun rename(oldPath: String, newPath: String) {
            opLog += "rename:$oldPath->$newPath"
            if (failPosixRenameOverExisting && newPath in files) {
                throw SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure")
            }
            val data = files.remove(oldPath)
                ?: throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "missing")
            files[newPath] = data
        }

        override fun mkdir(path: String) {
            opLog += "mkdir:$path"
            dirs += path
        }

        override fun rm(path: String) {
            opLog += "rm:$path"
            if (files.remove(path) == null && symlinks.remove(path) == null) {
                throw SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "missing")
            }
        }

        override fun rmdir(path: String) {
            opLog += "rmdir:$path"
            dirs.remove(path)
        }

        override fun disconnect() {
            opLog += "disconnect"
            closed = true
        }
    }

    @Test
    fun `listDir filters dot entries resolves symlink dirs and sorts dirs first`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        ch.dirs += "/root/zeta_dir"
        ch.dirs += "/root/alpha_dir"
        ch.files["/root/beta.conf"] = "ok".toByteArray()
        ch.symlinks["/root/link_etc"] = "/etc"

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val entries = client.listDir(".")

        assertFalse(entries.any { it.name == "." || it.name == ".." })
        assertEquals(listOf("alpha_dir", "link_etc", "zeta_dir", "beta.conf"), entries.map { it.name })
        assertTrue(entries.first { it.name == "link_etc" }.isDirectory)
        assertTrue(entries.first { it.name == "link_etc" }.isSymlink)
    }

    @Test
    fun `readTextPreview tails large logs detects binary and guards oversized edits`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        val bigLog = ("A".repeat(100) + "TAIL_MARKER_END").toByteArray(StandardCharsets.UTF_8)
        ch.files["/var/log/auth.log"] = bigLog
        ch.files["/root/bin.dat"] = byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x00, 0x01)

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        val logPreview = client.readTextPreview("/var/log/auth.log", maxBytes = 20L, tailIfLarger = true)
        assertTrue(logPreview.isTruncatedFromHead)
        assertFalse(logPreview.canEdit)
        assertTrue(logPreview.text.endsWith("TAIL_MARKER_END"))

        val binaryPreview = client.readTextPreview("/root/bin.dat", maxBytes = 1024L, tailIfLarger = false)
        assertTrue(binaryPreview.isBinaryDetected)
        assertFalse(binaryPreview.canEdit)

        var threwTooLarge = false
        try {
            client.readTextPreview("/var/log/auth.log", maxBytes = 20L, tailIfLarger = false)
        } catch (e: SshSftpException) {
            threwTooLarge = e.code == SshSftpErrorCode.FILE_TOO_LARGE
        }
        assertTrue(threwTooLarge)
    }

    @Test
    fun `writeWithBakBackup creates verified bak before overwriting and aborts on bak failure`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        ch.files["/etc/ssh/sshd_config"] = "Port 22\n".toByteArray(StandardCharsets.UTF_8)

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val writeRes = client.writeWithBakBackup(
            remotePath = "/etc/ssh/sshd_config",
            content = "Port 2222\n".toByteArray(StandardCharsets.UTF_8),
        )
        assertTrue(writeRes.backupCreated)
        assertEquals("/etc/ssh/sshd_config.bak", writeRes.backupPath)
        assertEquals("Port 22\n", String(ch.files["/etc/ssh/sshd_config.bak"]!!))
        assertEquals("Port 2222\n", String(ch.files["/etc/ssh/sshd_config"]!!))
        assertEquals(
            listOf(
                "stat:/etc/ssh/sshd_config",
                "get:/etc/ssh/sshd_config",
                "put:/etc/ssh/sshd_config.bak",
                "stat:/etc/ssh/sshd_config.bak",
                "put:/etc/ssh/sshd_config",
            ),
            ch.opLog,
        )

        // Backup write failure MUST abort before overwriting target
        ch.opLog.clear()
        ch.failPutOnBak = true
        var threwPerm = false
        try {
            client.writeWithBakBackup(
                remotePath = "/etc/ssh/sshd_config",
                content = "Port 9999\n".toByteArray(StandardCharsets.UTF_8),
            )
        } catch (e: SshSftpException) {
            threwPerm = e.code == SshSftpErrorCode.PERMISSION_DENIED
        }
        assertTrue(threwPerm)
        assertEquals("Port 2222\n", String(ch.files["/etc/ssh/sshd_config"]!!))

        // New file writes without .bak
        ch.failPutOnBak = false
        val newRes = client.writeWithBakBackup("/etc/caddy/Caddyfile", ":80 {\n}\n".toByteArray())
        assertFalse(newRes.backupCreated)
        assertNull(newRes.backupPath)
    }

    @Test
    fun `writeWithBakBackup_mismatchedLargerBackupSize_abortsOverwrite`() = runBlocking {
        val delegate = FakeManagedSftpChannel()
        delegate.files["/etc/ssh/sshd_config"] = "Port 22\n".toByteArray(StandardCharsets.UTF_8)
        val inflatedStatChannel = object : ManagedSftpChannel by delegate {
            override fun stat(path: String): SftpAttrs? {
                val base = delegate.stat(path) ?: return null
                return if (path.endsWith(".bak")) {
                    base.copy(sizeBytes = base.sizeBytes + 4L)
                } else {
                    base
                }
            }
        }
        val client = JschSftpClient(inflatedStatChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        var threw = false
        try {
            client.writeWithBakBackup(
                remotePath = "/etc/ssh/sshd_config",
                content = "Port 2222\n".toByteArray(StandardCharsets.UTF_8),
            )
        } catch (e: SshSftpException) {
            threw = e.code == SshSftpErrorCode.UNKNOWN && e.message?.contains("大小") == true
        }
        assertTrue(threw)
        assertEquals("Port 22\n", String(delegate.files["/etc/ssh/sshd_config"]!!))
    }

    @Test
    fun `sftpOps_nullByteOrNewlineInPath_rejected`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val badPaths = listOf(
            "/etc/dir\u0000evil",
            "/etc/dir\nevil",
            "/etc/dir\revil",
        )
        for (bad in badPaths) {
            var rejectedList = false
            try {
                client.listDir(bad)
            } catch (_: SshSftpException) {
                rejectedList = true
            }
            assertTrue("Expected listDir rejection for control chars", rejectedList)

            var rejectedWrite = false
            try {
                client.writeWithBakBackup(bad, "test".toByteArray())
            } catch (_: SshSftpException) {
                rejectedWrite = true
            }
            assertTrue("Expected writeWithBakBackup rejection for control chars", rejectedWrite)
        }
        assertTrue("Channel must not be invoked for invalid control-char paths", ch.opLog.isEmpty())
    }

    @Test
    fun `uploadBytes mkdir and delete operate cleanly on ManagedSftpChannel`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        val written = client.uploadBytes("/root/deploy.sh", "#!/bin/sh\necho ok\n".toByteArray())
        assertEquals(18L, written)
        client.mkdir("/root/certs")
        assertTrue("/root/certs" in ch.dirs)
        client.delete("/root/deploy.sh", isDirectory = false)
        assertFalse("/root/deploy.sh" in ch.files)
        client.delete("/root/certs", isDirectory = true)
        assertFalse("/root/certs" in ch.dirs)
    }

    @Test
    fun `JSchSshTransport openSftpSession supports ProxyJump TOFU and reverse teardown`() = runBlocking {
        val events = mutableListOf<String>()
        val sftpChannel = FakeManagedSftpChannel("/home/ops")
        val connector = SshSessionConnector { spec: SshHopEndpointSpec ->
            object : ManagedSshSession {
                override val lastTunnelError: String? = null
                override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult? {
                    events += "connect:${spec.logicalHost}:${spec.connectHost}:${spec.connectPort}"
                    if (spec.expectedHostKeyFingerprint != null &&
                        spec.expectedHostKeyFingerprint != "SHA256:good" &&
                        !spec.allowHostKeyMismatchOverride
                    ) {
                        throw SshHostKeyMismatchException(
                            expectedFingerprint = spec.expectedHostKeyFingerprint,
                            actualHostKey = HostKeyInfo(spec.logicalHost, spec.logicalPort, "ssh-ed25519", "SHA256:good"),
                            serverId = spec.serverId,
                            serverAlias = spec.displayLabel,
                        )
                    }
                    return HostKeyVerificationResult.FirstUseTrust(
                        HostKeyInfo(spec.logicalHost, spec.logicalPort, "ssh-ed25519", "SHA256:good"),
                    )
                }

                override fun setPortForwardingL(bindAddress: String, localPort: Int, targetHost: String, targetPort: Int, connectTimeoutMillis: Int): Int {
                    events += "fwd:${spec.logicalHost}->$targetHost:$targetPort"
                    return 45678
                }

                override fun delPortForwardingL(bindAddress: String, localPort: Int) {
                    events += "delfwd:${spec.logicalHost}:$localPort"
                }

                override fun openExecChannel(): ManagedExecChannel = error("unused")
                override fun openSftpChannel(): ManagedSftpChannel {
                    events += "openSftp:${spec.logicalHost}"
                    return sftpChannel
                }

                override fun disconnect() {
                    events += "disconnect:${spec.logicalHost}"
                }
            }
        }

        val transport = JSchSshTransport(
            ioDispatcher = Dispatchers.Unconfined,
            vaultRepository = null,
            sessionConnector = connector,
        )
        val req = SshConnectionRequest(
            serverId = "target",
            alias = "Target",
            host = "10.10.0.5",
            port = 22,
            username = "ops",
            secret = "pw",
            jumpHosts = listOf(
                com.nodeseek.app.domain.ssh.SshJumpHop(
                    serverId = "bastion",
                    alias = "Bastion",
                    host = "bastion.example.com",
                    port = 22,
                    username = "jump",
                    secret = "pw",
                ),
            ),
        )

        val observed = mutableListOf<String?>()
        val client = transport.openSftpSession(req) { _, id -> observed += id }
        assertEquals("/home/ops", client.homeDirectory)
        assertEquals(listOf("bastion", "target"), observed)
        client.close()

        // Reverse order: sftpChannel disconnect -> target disconnect -> jump delPortForwardingL -> jump disconnect
        val dTargetIdx = events.indexOf("disconnect:10.10.0.5")
        val delFwdIdx = events.indexOf("delfwd:bastion.example.com:45678")
        val dJumpIdx = events.indexOf("disconnect:bastion.example.com")
        assertTrue(dTargetIdx in 0 until delFwdIdx)
        assertTrue(delFwdIdx < dJumpIdx)

        // TOFU mismatch closes jump session cleanly before opening SFTP channel
        events.clear()
        val badReq = req.copy(expectedHostKeyFingerprint = "SHA256:wrong")
        var threwMismatch = false
        try {
            transport.openSftpSession(badReq)
        } catch (_: SshHostKeyMismatchException) {
            threwMismatch = true
        }
        assertTrue(threwMismatch)
        assertTrue("delfwd:bastion.example.com:45678" in events)
        assertTrue("disconnect:bastion.example.com" in events)
        assertFalse(events.any { it.startsWith("openSftp:") })
    }

    @Test
    fun `JSchSshTransport openMultiplexedSession reuses single session across exec and SFTP with ProxyJump reverse teardown`() = runBlocking {
        val events = mutableListOf<String>()
        var createCount = 0
        var targetConnectCount = 0
        var bastionConnectCount = 0
        var execChannelSeq = 0
        var sftpChannelSeq = 0
        val createdSftpChannels = mutableListOf<FakeManagedSftpChannel>()

        val connector = SshSessionConnector { spec: SshHopEndpointSpec ->
            createCount++
            object : ManagedSshSession {
                override val lastTunnelError: String? = null
                override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult {
                    events += "connect:${spec.logicalHost}:${spec.connectHost}:${spec.connectPort}"
                    if (spec.logicalHost == "10.10.0.5") targetConnectCount++ else bastionConnectCount++
                    if (spec.expectedHostKeyFingerprint != null &&
                        spec.expectedHostKeyFingerprint != "SHA256:good" &&
                        !spec.allowHostKeyMismatchOverride
                    ) {
                        throw SshHostKeyMismatchException(
                            expectedFingerprint = spec.expectedHostKeyFingerprint,
                            actualHostKey = HostKeyInfo(spec.logicalHost, spec.logicalPort, "ssh-ed25519", "SHA256:good"),
                            serverId = spec.serverId,
                            serverAlias = spec.displayLabel,
                        )
                    }
                    return HostKeyVerificationResult.FirstUseTrust(
                        HostKeyInfo(spec.logicalHost, spec.logicalPort, "ssh-ed25519", "SHA256:good"),
                    )
                }

                override fun setPortForwardingL(
                    bindAddress: String,
                    localPort: Int,
                    targetHost: String,
                    targetPort: Int,
                    connectTimeoutMillis: Int,
                ): Int {
                    events += "fwd:${spec.logicalHost}->$targetHost:$targetPort"
                    return 46789
                }

                override fun delPortForwardingL(bindAddress: String, localPort: Int) {
                    events += "delfwd:${spec.logicalHost}:$localPort"
                }

                override fun openExecChannel(): ManagedExecChannel {
                    val id = ++execChannelSeq
                    events += "openExec#$id:${spec.logicalHost}"
                    var cmdText = ""
                    return object : ManagedExecChannel {
                        override val inputStream: InputStream
                            get() = ByteArrayInputStream("out#$id:$cmdText\n".toByteArray(StandardCharsets.UTF_8))
                        override val isClosed: Boolean = true
                        override val exitStatus: Int = 0
                        override fun setCommand(command: String) {
                            cmdText = command
                        }
                        override fun connect(connectTimeoutMillis: Int) {
                            events += "connectExec#$id"
                        }
                        override fun disconnect() {
                            events += "disconnectExec#$id"
                        }
                    }
                }

                override fun openSftpChannel(): ManagedSftpChannel {
                    val id = ++sftpChannelSeq
                    events += "openSftp#$id:${spec.logicalHost}"
                    val ch = FakeManagedSftpChannel("/home/ops")
                    createdSftpChannels += ch
                    return object : ManagedSftpChannel by ch {
                        override fun connect(connectTimeoutMillis: Int) {
                            events += "connectSftp#$id"
                            ch.connect(connectTimeoutMillis)
                        }
                        override fun disconnect() {
                            events += "disconnectSftp#$id"
                            ch.disconnect()
                        }
                    }
                }

                override fun disconnect() {
                    events += "disconnectSession:${spec.logicalHost}"
                }
            }
        }

        val transport = JSchSshTransport(
            ioDispatcher = Dispatchers.Unconfined,
            vaultRepository = null,
            sessionConnector = connector,
        )
        val req = SshConnectionRequest(
            serverId = "target",
            alias = "Target",
            host = "10.10.0.5",
            port = 22,
            username = "ops",
            secret = "pw",
            jumpHosts = listOf(
                com.nodeseek.app.domain.ssh.SshJumpHop(
                    serverId = "bastion",
                    alias = "Bastion",
                    host = "bastion.example.com",
                    port = 22,
                    username = "jump",
                    secret = "pw",
                ),
            ),
        )

        val observed = mutableListOf<String?>()
        val session = transport.openMultiplexedSession(req) { _, id -> observed += id }
        assertEquals(listOf("bastion", "target"), observed)
        assertEquals(2, createCount)
        assertEquals(1, bastionConnectCount)
        assertEquals(1, targetConnectCount)

        // 1. First exec command on open session -> disconnects ONLY exec channel #1
        val ev1 = session.executeCommand("echo step1").toList()
        val out1 = ev1.filterIsInstance<SshStreamEvent.OutputChunk>().joinToString("") { it.rawText }
        assertEquals("out#1:echo step1\n", out1)
        assertEquals(0, ev1.filterIsInstance<SshStreamEvent.Completed>().single().exitCode)
        assertTrue("disconnectExec#1" in events)
        assertFalse(events.any { it.startsWith("disconnectSession:") })

        // 2. SFTP upload on SAME open session -> disconnects ONLY sftp channel #1
        val uploadedBytes = session.withSftpClient { client ->
            assertEquals("/home/ops", client.homeDirectory)
            client.uploadBytes("/home/ops/.config.json.tmp", "{\"ok\":true}".toByteArray())
        }
        assertEquals(11L, uploadedBytes)
        assertEquals("{\"ok\":true}", String(createdSftpChannels.single().files.getValue("/home/ops/.config.json.tmp")))
        assertTrue("disconnectSftp#1" in events)
        assertFalse(events.any { it.startsWith("disconnectSession:") })

        // 3. Second exec command on SAME open session -> STILL 1 connect total!
        val ev2 = session.executeCommand("echo step2").toList()
        val out2 = ev2.filterIsInstance<SshStreamEvent.OutputChunk>().joinToString("") { it.rawText }
        assertEquals("out#2:echo step2\n", out2)
        assertEquals(1, bastionConnectCount)
        assertEquals(1, targetConnectCount)
        assertEquals(2, createCount)
        assertTrue("disconnectExec#2" in events)
        assertFalse(events.any { it.startsWith("disconnectSession:") })

        // 4. Close session (idempotent) -> tears down target then jump delForward -> jump disconnect
        session.close()
        session.close()

        val targetDisconnectIdx = events.indexOf("disconnectSession:10.10.0.5")
        val delFwdIdx = events.indexOf("delfwd:bastion.example.com:46789")
        val jumpDisconnectIdx = events.indexOf("disconnectSession:bastion.example.com")
        assertTrue(targetDisconnectIdx in 0 until delFwdIdx)
        assertTrue(delFwdIdx < jumpDisconnectIdx)
        assertEquals(1, events.count { it == "disconnectSession:10.10.0.5" })
        assertEquals(1, events.count { it == "disconnectSession:bastion.example.com" })

        // 5. Host-key mismatch during openMultiplexedSession tears down bastion hop cleanly
        events.clear()
        var threwMismatch = false
        try {
            transport.openMultiplexedSession(req.copy(expectedHostKeyFingerprint = "SHA256:wrong"))
        } catch (_: SshHostKeyMismatchException) {
            threwMismatch = true
        }
        assertTrue(threwMismatch)
        assertTrue("delfwd:bastion.example.com:46789" in events)
        assertTrue("disconnectSession:bastion.example.com" in events)
    }

    @Test
    fun `JSchSshTransport openMultiplexedSession errors on mid-stream session close and closes hops on return-dispatch cancel`() = runBlocking {
        // 1. Mid-stream session.close() causing EOF (-1) on reader MUST fail executeCommand (never silent success!)
        val readStarted = java.util.concurrent.CountDownLatch(1)
        val allowEof = java.util.concurrent.CountDownLatch(1)
        val disconnectedExec = java.util.concurrent.atomic.AtomicBoolean(false)

        val closeMidStreamConnector = SshSessionConnector { _ ->
            object : ManagedSshSession {
                override val lastTunnelError: String? = null
                override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult? = null
                override fun setPortForwardingL(bindAddress: String, localPort: Int, targetHost: String, targetPort: Int, connectTimeoutMillis: Int): Int = 0
                override fun delPortForwardingL(bindAddress: String, localPort: Int) = Unit
                override fun openExecChannel(): ManagedExecChannel = object : ManagedExecChannel {
                    override val inputStream: InputStream = object : InputStream() {
                        override fun read(): Int {
                            readStarted.countDown()
                            allowEof.await(3, java.util.concurrent.TimeUnit.SECONDS)
                            return -1
                        }
                    }
                    override val isClosed: Boolean get() = disconnectedExec.get()
                    override val exitStatus: Int = 0
                    override fun connect(connectTimeoutMillis: Int) = Unit
                    override fun disconnect() {
                        disconnectedExec.set(true)
                        allowEof.countDown()
                    }
                }
                override fun disconnect() = Unit
            }
        }

        val transport1 = JSchSshTransport(
            ioDispatcher = Dispatchers.IO,
            vaultRepository = null,
            sessionConnector = closeMidStreamConnector,
        )
        val session = transport1.openMultiplexedSession(
            SshConnectionRequest(host = "10.0.0.1", port = 22, username = "root", secret = "pw"),
        )
        val closer = launch(Dispatchers.Default) {
            assertTrue(readStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))
            session.close()
        }
        var streamError: Throwable? = null
        try {
            session.executeCommand("sleep 10").toList()
        } catch (t: Throwable) {
            streamError = t
        }
        closer.join()
        assertNotNull("Expected mid-stream session.close() to fail executeCommand flow", streamError)
        assertTrue(
            "Expected session-closed error, got: ${streamError?.message}",
            streamError?.message.orEmpty().contains("SSH 复用会话已关闭"),
        )
        assertTrue(disconnectedExec.get())

        // 2. Cancelling openMultiplexedSession during return-dispatch MUST close the created session & tunnel hops
        val sessionDisconnected = java.util.concurrent.atomic.AtomicBoolean(false)
        val cancelSelfRef = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)
        val cancelOnReturnConnector = SshSessionConnector { _ ->
            object : ManagedSshSession {
                override val lastTunnelError: String? = null
                override fun connect(connectTimeoutMillis: Int): HostKeyVerificationResult? {
                    // Cancel the caller coroutine right as connect finishes so withContext throws on return dispatch
                    cancelSelfRef.get()?.cancel()
                    return null
                }
                override fun setPortForwardingL(bindAddress: String, localPort: Int, targetHost: String, targetPort: Int, connectTimeoutMillis: Int): Int = 0
                override fun delPortForwardingL(bindAddress: String, localPort: Int) = Unit
                override fun openExecChannel(): ManagedExecChannel = error("unused")
                override fun disconnect() {
                    sessionDisconnected.set(true)
                }
            }
        }
        val transport2 = JSchSshTransport(
            ioDispatcher = Dispatchers.IO,
            vaultRepository = null,
            sessionConnector = cancelOnReturnConnector,
        )
        val openJob = launch(Dispatchers.Default) {
            cancelSelfRef.set(coroutineContext[kotlinx.coroutines.Job])
            transport2.openMultiplexedSession(
                SshConnectionRequest(host = "10.0.0.2", port = 22, username = "root", secret = "pw"),
            )
        }
        openJob.join()
        assertTrue("Cancelled openMultiplexedSession must disconnect created session", sessionDisconnected.get())
    }

    @Test
    fun `LiteSshViewModel SFTP drawer guides PANEL_TERMINAL credentials edits with bak and uploads`() = runTest {
        val vault = SshServerVault(
            vaultFile = File(tempFolder.root, "sftp_drawer_vault_${System.nanoTime()}.json"),
            cipher = InMemoryTestCipher(),
            ioDispatcher = testDispatcher,
        )
        val probeOnly = vault.saveServer(
            SshServerDraft(
                alias = "ProbeOnly",
                host = "",
                username = "root",
                connectionMode = SshConnectionMode.PANEL_TERMINAL,
                probePanelId = "p1",
                probeServerId = "1",
            ),
        )
        val direct = vault.saveServer(
            SshServerDraft(
                alias = "DirectBox",
                host = "198.51.100.44",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )

        var sftpConnectCount = 0
        val remoteFiles = linkedMapOf("/etc/ssh/sshd_config" to "Port 22\n".toByteArray())
        val fakeClient = object : SshSftpClient {
            override val homeDirectory: String = "/root"
            override val isConnected: Boolean = true
            override suspend fun listDir(path: String): List<SshSftpEntry> {
                val base = if (path == ".") "/root" else path
                return remoteFiles.keys
                    .filter { it.startsWith(if (base == "/") "/" else "$base/") }
                    .map { full ->
                        SshSftpEntry(
                            name = full.substringAfterLast('/'),
                            fullPath = full,
                            isDirectory = false,
                            sizeBytes = remoteFiles[full]?.size?.toLong() ?: 0L,
                        )
                    }
            }
            override suspend fun readTextPreview(remotePath: String, maxBytes: Long, tailIfLarger: Boolean): SshSftpTextContent {
                val data = remoteFiles[remotePath] ?: error("missing")
                return SshSftpTextContent(remotePath, String(data), data.size.toLong(), data.size.toLong(), canEdit = true)
            }
            override suspend fun writeWithBakBackup(remotePath: String, content: ByteArray, createBackupIfExists: Boolean): SshSftpWriteResult {
                val orig = remoteFiles[remotePath]
                val bakPath = "$remotePath.bak"
                if (orig != null) remoteFiles[bakPath] = orig
                remoteFiles[remotePath] = content
                return SshSftpWriteResult(remotePath, if (orig != null) bakPath else null, content.size.toLong(), orig != null)
            }
            override suspend fun uploadStream(remotePath: String, inputStream: InputStream, overwrite: Boolean): Long {
                val bytes = inputStream.readBytes()
                remoteFiles[remotePath] = bytes
                return bytes.size.toLong()
            }
            override suspend fun mkdir(remotePath: String) = Unit
            override suspend fun delete(remotePath: String, isDirectory: Boolean) {
                remoteFiles.remove(remotePath)
            }
            override fun close() = Unit
        }
        val fakeSftpTransport = object : SshSftpTransport {
            override suspend fun openSftpSession(request: SshConnectionRequest, onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit): SshSftpClient {
                sftpConnectCount++
                return fakeClient
            }
        }
        val noopTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Completed(0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = noopTransport),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
            sftpTransportOverride = fakeSftpTransport,
        )
        val vm = LiteSshViewModel(sessionManager = manager, ownsSessionManagerScope = true)

        // 1. Probe-only server without direct SSH credentials shows credential guidance without calling transport
        vm.openSftpDrawer(probeOnly.id)
        assertTrue(vm.uiState.value.sftpDrawer.isOpen)
        assertTrue(vm.uiState.value.sftpDrawer.needsDirectSshCredentials)
        assertEquals(0, sftpConnectCount)

        // 2. Direct SSH server opens SFTP, opens sshd_config shortcut, edits & saves with .bak
        vm.openSftpDrawer(direct.id)
        assertEquals(1, sftpConnectCount)
        assertTrue(vm.uiState.value.sftpDrawer.isConnected)

        val sshdShortcut = SshSftpQuickShortcuts.presets.first { it.id == "sshd_config" }
        vm.sftpOpenQuickShortcut(sshdShortcut)
        assertNotNull(vm.uiState.value.sftpDrawer.openFile)
        assertTrue(vm.uiState.value.sftpDrawer.openFile!!.isEditMode)

        vm.sftpUpdateEditorContent("Port 2222\n")
        vm.sftpSaveFileWithBak()
        assertEquals("Port 22\n", String(remoteFiles["/etc/ssh/sshd_config.bak"]!!))
        assertEquals("Port 2222\n", String(remoteFiles["/etc/ssh/sshd_config"]!!))
        assertTrue(vm.uiState.value.sftpDrawer.lastBackupBanner!!.contains(".bak"))

        // 3. Upload stream places file in currentPath and refreshes
        vm.sftpCloseFileViewer()
        vm.sftpUploadStream("cert.pem", ByteArrayInputStream("CERT".toByteArray()))
        assertEquals("CERT", String(remoteFiles["/root/cert.pem"]!!))
        assertTrue(vm.uiState.value.sftpDrawer.entries.any { it.name == "cert.pem" })

        vm.dismissSftpDrawer()
        assertFalse(vm.uiState.value.sftpDrawer.isOpen)
    }

    @Test
    fun `readTextPreview clamps Long MAX_VALUE and path helpers canonicalize dotdot segments`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        ch.files["/etc/ssh/sshd_config"] = "Port 22\n".toByteArray(StandardCharsets.UTF_8)

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val preview = client.readTextPreview("/etc/ssh/sshd_config", maxBytes = Long.MAX_VALUE, tailIfLarger = true)
        assertEquals("Port 22\n", preview.text)
        assertEquals(8L, preview.readBytes)

        assertEquals("/etc/ssh/sshd_config", JschSftpClient.resolveFilePath("/root/../etc/ssh/sshd_config", "/root"))
        assertEquals("/etc/ssh/sshd_config", JschSftpClient.resolveFilePath("../etc/ssh/sshd_config", "/root"))
        assertEquals("/", JschSftpClient.parentDirectory("/root/.."))
        assertEquals("/etc", JschSftpClient.parentDirectory("/root/../etc/ssh"))
        assertEquals("/", JschSftpClient.normalizeRemoteDirPath("/../../..", "/root"))
    }

    @Test
    fun `switching to PANEL_TERMINAL mid-connect and cancelling save or upload behave safely`() = runTest {
        val vault = SshServerVault(
            vaultFile = File(tempFolder.root, "sftp_race_vault_${System.nanoTime()}.json"),
            cipher = InMemoryTestCipher(),
            ioDispatcher = testDispatcher,
        )
        val directA = vault.saveServer(
            SshServerDraft(
                alias = "DirectA",
                host = "198.51.100.10",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )
        val probeB = vault.saveServer(
            SshServerDraft(
                alias = "ProbeB",
                host = "",
                username = "root",
                connectionMode = SshConnectionMode.PANEL_TERMINAL,
                probePanelId = "p1",
                probeServerId = "2",
            ),
        )

        val connectGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val saveGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var staleClosedCount = 0
        var allowDirectConnectImmediately = false

        val fakeClientA = object : SshSftpClient {
            override val homeDirectory: String = "/root"
            override val isConnected: Boolean = true
            override suspend fun listDir(path: String): List<SshSftpEntry> = emptyList()
            override suspend fun readTextPreview(remotePath: String, maxBytes: Long, tailIfLarger: Boolean): SshSftpTextContent =
                SshSftpTextContent(remotePath, "Port 22\n", 8L, 8L, canEdit = true)
            override suspend fun writeWithBakBackup(remotePath: String, content: ByteArray, createBackupIfExists: Boolean): SshSftpWriteResult {
                saveGate.await()
                return SshSftpWriteResult(remotePath, "$remotePath.bak", content.size.toLong(), true)
            }
            override suspend fun uploadStream(remotePath: String, inputStream: InputStream, overwrite: Boolean): Long = 0L
            override suspend fun mkdir(remotePath: String) = Unit
            override suspend fun delete(remotePath: String, isDirectory: Boolean) = Unit
            override fun close() {
                staleClosedCount++
            }
        }
        val fakeSftpTransport = object : SshSftpTransport {
            override suspend fun openSftpSession(request: SshConnectionRequest, onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit): SshSftpClient {
                if (!allowDirectConnectImmediately) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        connectGate.await()
                    }
                }
                return fakeClientA
            }
        }
        val noopTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Completed(0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = noopTransport),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
            sftpTransportOverride = fakeSftpTransport,
        )

        try {
            // 1. Mid-connect switch to PANEL_TERMINAL must NOT let DirectA overwrite ProbeB drawer
            manager.openSftpDrawer(directA.id)
            assertTrue(manager.uiState.value.sftpDrawer.isConnecting)
            manager.openSftpDrawer(probeB.id)
            connectGate.complete(Unit)

            val afterRace = manager.uiState.value.sftpDrawer
            assertTrue(afterRace.isOpen)
            assertEquals(probeB.id, afterRace.serverId)
            assertTrue(afterRace.needsDirectSshCredentials)
            assertFalse(afterRace.isConnected)
            assertFalse(afterRace.isConnecting)
            assertEquals(1, staleClosedCount)

            // 2. Directory refresh while sftpSaveFileWithBak is in-flight must NOT silently cancel the write;
            // explicit dismissal cancels cleanly and resets isSaving/isOperating.
            allowDirectConnectImmediately = true
            manager.openSftpDrawer(directA.id)
            assertTrue(manager.uiState.value.sftpDrawer.isConnected)

            manager.sftpOpenFile("/etc/ssh/sshd_config", preferEditMode = true)
            assertNotNull(manager.uiState.value.sftpDrawer.openFile)
            manager.sftpUpdateEditorContent("Port 2222\n")
            manager.sftpSaveFileWithBak()
            assertTrue(manager.uiState.value.sftpDrawer.openFile!!.isSaving)

            manager.sftpRefreshCurrentDir()
            assertTrue("Directory refresh must not silently cancel an in-flight write", manager.uiState.value.sftpDrawer.openFile!!.isSaving)
            assertTrue(manager.uiState.value.sftpDrawer.isOperating)
            assertTrue(manager.uiState.value.sftpDrawer.errorMessage.orEmpty().contains("写入"))

            manager.dismissSftpDrawer()
            assertFalse(manager.uiState.value.sftpDrawer.isOpen)
            assertFalse(manager.uiState.value.sftpDrawer.isOperating)

            // 3. Cancelling queued sftpUploadStream closes the InputStream via invokeOnCompletion
            var streamClosed = false
            val trackedStream = object : ByteArrayInputStream("DATA".toByteArray()) {
                override fun close() {
                    streamClosed = true
                    super.close()
                }
            }
            val queuedManager = LiteSshSessionManager(
                vaultRepository = vault,
                executor = LiteSshExecutor(transport = noopTransport),
                externalScope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)),
                enableElapsedTicker = false,
                sftpTransportOverride = fakeSftpTransport,
            )
            try {
                // Connect synchronously enough by advancing scheduler
                queuedManager.openSftpDrawer(directA.id)
                testScheduler.advanceUntilIdle()
                queuedManager.sftpUploadStream("test.crt", trackedStream)
                // Immediately cancel before scheduled coroutine runs
                queuedManager.dismissSftpDrawer()
                testScheduler.advanceUntilIdle()
                assertTrue(streamClosed)
            } finally {
                queuedManager.disposeOwnedScopeForTests()
            }
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `immediate sftpOpenFile triggered on isConnected emission never closes active SftpClient`() = runBlocking {
        repeat(20) { iteration ->
            val vault = SshServerVault(
                vaultFile = File(tempFolder.root, "sftp_connect_race_${iteration}_${System.nanoTime()}.json"),
                cipher = InMemoryTestCipher(),
                ioDispatcher = Dispatchers.Unconfined,
            )
            val server = vault.saveServer(
                SshServerDraft(
                    alias = "RaceServer",
                    host = "198.51.100.77",
                    port = 22,
                    username = "root",
                    authMethod = SshAuthMethod.PASSWORD,
                    secret = "pw",
                ),
            )

            var closed = false
            val client = object : SshSftpClient {
                override val homeDirectory: String = "/root"
                override val isConnected: Boolean get() = !closed
                override suspend fun listDir(path: String): List<SshSftpEntry> = emptyList()
                override suspend fun readTextPreview(remotePath: String, maxBytes: Long, tailIfLarger: Boolean): SshSftpTextContent {
                    if (closed) throw IllegalStateException("SFTP client closed prematurely!")
                    return SshSftpTextContent(remotePath, "Port 22\n", 8L, 8L, canEdit = true)
                }
                override suspend fun writeWithBakBackup(remotePath: String, content: ByteArray, createBackupIfExists: Boolean): SshSftpWriteResult =
                    SshSftpWriteResult(remotePath, "$remotePath.bak", content.size.toLong(), true)
                override suspend fun uploadStream(remotePath: String, inputStream: InputStream, overwrite: Boolean): Long = 0L
                override suspend fun mkdir(remotePath: String) = Unit
                override suspend fun delete(remotePath: String, isDirectory: Boolean) = Unit
                override fun close() {
                    closed = true
                }
            }
            val transport = object : SshSftpTransport {
                override suspend fun openSftpSession(
                    request: SshConnectionRequest,
                    onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
                ): SshSftpClient = client
            }
            val noopTransport = object : SshTransport {
                override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                    emit(SshStreamEvent.Completed(0))
                }
            }
            val manager = LiteSshSessionManager(
                vaultRepository = vault,
                executor = LiteSshExecutor(transport = noopTransport),
                externalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                enableElapsedTicker = false,
                sftpTransportOverride = transport,
            )

            val triggered = java.util.concurrent.atomic.AtomicBoolean(false)
            val collectorJob = launch(Dispatchers.Default) {
                manager.uiState.collect { state ->
                    if (state.sftpDrawer.isConnected && triggered.compareAndSet(false, true)) {
                        manager.sftpOpenFile("/etc/ssh/sshd_config", preferEditMode = true)
                    }
                }
            }
            try {
                kotlinx.coroutines.withTimeout(3_000L) {
                    manager.uiState.first { state -> state.servers.any { it.id == server.id } }
                }
                manager.openSftpDrawer(server.id)
                val finalState = kotlinx.coroutines.withTimeout(3_000L) {
                    manager.uiState.first {
                        it.sftpDrawer.openFile?.remotePath == "/etc/ssh/sshd_config" || it.sftpDrawer.errorMessage != null
                    }
                }
                assertFalse("Client closed prematurely on iter=$iteration", closed)
                assertNull("Unexpected error on iter=$iteration: ${finalState.sftpDrawer.errorMessage}", finalState.sftpDrawer.errorMessage)
                assertEquals("/etc/ssh/sshd_config", finalState.sftpDrawer.openFile?.remotePath)
                assertTrue(finalState.sftpDrawer.isConnected)
            } finally {
                collectorJob.cancel()
                manager.disposeOwnedScopeForTests()
            }
        }
    }

    @Test
    fun `delete unlinks directory symlink via rm, broken symlink reports clear error, tail preview avoids UTF-8 split, and bak read is bounded`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        ch.symlinks["/root/link_etc"] = "/etc"
        ch.symlinks["/root/broken_link"] = "/does/not/exist"
        // 4 Chinese chars = 12 bytes UTF-8; tailing last 7 bytes lands mid-character on char 2
        ch.files["/root/utf8.log"] = "你好世界".toByteArray(StandardCharsets.UTF_8)

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        // 1. resolveFilePath handles bare "~"
        assertEquals("/root", JschSftpClient.resolveFilePath("~", "/root"))

        // 2. Deleting a symlink-to-directory must call rm (NOT rmdir) and preserve /etc
        client.delete("/root/link_etc", isDirectory = true)
        assertTrue("Expected rm:/root/link_etc in ${ch.opLog}", "rm:/root/link_etc" in ch.opLog)
        assertFalse("Must NOT call rmdir on a symlink", "rmdir:/root/link_etc" in ch.opLog)
        assertTrue("Target directory /etc must remain intact", "/etc" in ch.dirs)
        assertFalse("/root/link_etc" in ch.symlinks)

        // 3. Broken symlink reports clear Chinese diagnostic
        val brokenErr = runCatching { client.readTextPreview("/root/broken_link") }.exceptionOrNull()
        assertTrue(brokenErr is SshSftpException)
        assertEquals(SshSftpErrorCode.NOT_FOUND, (brokenErr as SshSftpException).code)
        assertTrue(brokenErr.message!!.contains("断链"))

        // 4. Tail preview skips orphaned leading UTF-8 continuation bytes so no U+FFFD appears
        val tail = client.readTextPreview("/root/utf8.log", maxBytes = 7L, tailIfLarger = true)
        assertTrue(tail.isTruncatedFromHead)
        assertFalse("Tail text must not contain U+FFFD replacement char: '${tail.text}'", tail.text.contains('\uFFFD'))
        assertEquals("世界", tail.text)

        // 5. writeWithBakBackup guards TOCTOU file growth > MAX_EDITABLE_BYTES via bounded readAtMost
        val grownChannel = object : ManagedSftpChannel by FakeManagedSftpChannel() {
            override fun stat(path: String): SftpAttrs? =
                SftpAttrs(isDir = false, sizeBytes = 100L) // small at stat time
            override fun get(path: String): InputStream =
                ByteArrayInputStream(ByteArray(SshSftpClient.MAX_EDITABLE_BYTES.toInt() + 1024) { 'A'.code.toByte() })
        }
        val grownClient = JschSftpClient(grownChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val grownErr = runCatching {
            grownClient.writeWithBakBackup("/root/grown.conf", "new".toByteArray(), createBackupIfExists = true)
        }.exceptionOrNull()
        assertTrue(grownErr is SshSftpException)
        assertEquals(SshSftpErrorCode.FILE_TOO_LARGE, (grownErr as SshSftpException).code)

        // 6. New-file upload exceeding MAX_UPLOAD_BYTES cleans up partial remote file via rm
        val partialChannel = object : ManagedSftpChannel {
            val ops = mutableListOf<String>()
            override val isClosed: Boolean = false
            override fun connect(connectTimeoutMillis: Int) = Unit
            override fun pwd(): String = "/root"
            override fun getHome(): String = "/root"
            override fun ls(path: String): List<SftpLsEntry> = emptyList()
            override fun stat(path: String): SftpAttrs? = null // new file
            override fun lstat(path: String): SftpAttrs? = null
            override fun get(path: String): InputStream = error("unused")
            override fun get(path: String, skipOffsetBytes: Long): InputStream = error("unused")
            override fun put(inputStream: InputStream, path: String, overwrite: Boolean) {
                ops += "put:$path"
                val buf = ByteArray(64 * 1024)
                while (inputStream.read(buf) >= 0) {
                    // keep reading until BoundedCountingInputStream throws FILE_TOO_LARGE
                }
            }
            override fun mkdir(path: String) = Unit
            override fun rm(path: String) {
                ops += "rm:$path"
            }
            override fun rmdir(path: String) = Unit
            override fun disconnect() = Unit
        }
        val oversizedStream = object : InputStream() {
            private var remaining = SshSftpClient.MAX_UPLOAD_BYTES + 1024L
            override fun read(): Int = if (remaining-- > 0) 'x'.code else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        val partialClient = JschSftpClient(partialChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val uploadErr = runCatching {
            partialClient.uploadStream("/root/huge.bin", oversizedStream)
        }.exceptionOrNull()
        assertTrue(uploadErr is SshSftpException)
        assertEquals(SshSftpErrorCode.FILE_TOO_LARGE, (uploadErr as SshSftpException).code)
        assertTrue("Expected partial file cleanup rm:/root/huge.bin in ${partialChannel.ops}", "rm:/root/huge.bin" in partialChannel.ops)
    }

    @Test
    fun `LiteSshSessionManager passes isDirectory=false for directory symlink delete and updates isConnected on dropped save or mkdir or delete`() = runTest {
        val vault = SshServerVault(
            vaultFile = File(tempFolder.root, "sftp_drop_vault_${System.nanoTime()}.json"),
            cipher = InMemoryTestCipher(),
            ioDispatcher = testDispatcher,
        )
        val direct = vault.saveServer(
            SshServerDraft(
                alias = "DropTest",
                host = "198.51.100.33",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )

        var connected = true
        var failOpsWithDrop = false
        val deletedArgs = mutableListOf<Pair<String, Boolean>>()
        val fakeClient = object : SshSftpClient {
            override val homeDirectory: String = "/root"
            override val isConnected: Boolean get() = connected
            override suspend fun listDir(path: String): List<SshSftpEntry> = emptyList()
            override suspend fun readTextPreview(remotePath: String, maxBytes: Long, tailIfLarger: Boolean): SshSftpTextContent =
                SshSftpTextContent(remotePath, "Port 22\n", 8L, 8L, canEdit = true)
            override suspend fun writeWithBakBackup(remotePath: String, content: ByteArray, createBackupIfExists: Boolean): SshSftpWriteResult {
                if (failOpsWithDrop) {
                    connected = false
                    throw SshSftpException(SshSftpErrorCode.CONNECTION_LOST, "lost")
                }
                return SshSftpWriteResult(remotePath, "$remotePath.bak", content.size.toLong(), true)
            }
            override suspend fun uploadStream(remotePath: String, inputStream: InputStream, overwrite: Boolean): Long = 0L
            override suspend fun mkdir(remotePath: String) {
                if (failOpsWithDrop) {
                    connected = false
                    throw SshSftpException(SshSftpErrorCode.CONNECTION_LOST, "lost")
                }
            }
            override suspend fun delete(remotePath: String, isDirectory: Boolean) {
                deletedArgs += remotePath to isDirectory
                if (failOpsWithDrop) {
                    connected = false
                    throw SshSftpException(SshSftpErrorCode.CONNECTION_LOST, "lost")
                }
            }
            override fun close() {
                connected = false
            }
        }
        val transport = object : SshSftpTransport {
            override suspend fun openSftpSession(request: SshConnectionRequest, onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit): SshSftpClient = fakeClient
        }
        val noopTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow { emit(SshStreamEvent.Completed(0)) }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = noopTransport),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
            sftpTransportOverride = transport,
        )
        try {
            manager.openSftpDrawer(direct.id)
            assertTrue(manager.uiState.value.sftpDrawer.isConnected)

            // Symlink-to-dir entry must pass isDirectory = false to client.delete
            val symlinkDir = SshSftpEntry(name = "link_etc", fullPath = "/root/link_etc", isDirectory = true, isSymlink = true)
            manager.sftpDeleteEntry(symlinkDir)
            assertEquals(listOf("/root/link_etc" to false), deletedArgs)

            // Save failure due to dropped connection must update drawer.isConnected = false
            manager.sftpOpenFile("/etc/ssh/sshd_config", preferEditMode = true)
            manager.sftpUpdateEditorContent("Port 2222\n")
            failOpsWithDrop = true
            manager.sftpSaveFileWithBak()
            assertFalse(manager.uiState.value.sftpDrawer.isConnected)
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `downloadToStream streams binary bytes accurately rejects directories broken links and enforces stat plus TOCTOU size limits`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        val payload = ByteArray(40 * 1024) { idx -> (idx % 251).toByte() }
        ch.files["/root/cert.p12"] = payload
        ch.symlinks["/root/link_etc"] = "/etc"
        ch.symlinks["/root/broken_link"] = "/no/such/target"

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        // 1. Happy path streams exact bytes without closing caller's OutputStream
        var outputClosed = false
        val capture = object : ByteArrayOutputStream() {
            override fun close() {
                outputClosed = true
                super.close()
            }
        }
        val bytesWritten = client.downloadToStream("/root/cert.p12", capture, maxBytes = 64L * 1024L)
        assertEquals(payload.size.toLong(), bytesWritten)
        assertArrayEquals(payload, capture.toByteArray())
        assertFalse("downloadToStream must flush but not close caller OutputStream", outputClosed)

        // 2. Rejects directory and symlink-to-directory
        val dirErr = runCatching {
            client.downloadToStream("/etc", ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(dirErr is SshSftpException)
        assertEquals(SshSftpErrorCode.IS_DIRECTORY, (dirErr as SshSftpException).code)

        val linkDirErr = runCatching {
            client.downloadToStream("/root/link_etc", ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(linkDirErr is SshSftpException)
        assertEquals(SshSftpErrorCode.IS_DIRECTORY, (linkDirErr as SshSftpException).code)

        // 3. Rejects missing file and broken symlink
        val missingErr = runCatching {
            client.downloadToStream("/root/missing.conf", ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(missingErr is SshSftpException)
        assertEquals(SshSftpErrorCode.NOT_FOUND, (missingErr as SshSftpException).code)

        val brokenErr = runCatching {
            client.downloadToStream("/root/broken_link", ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(brokenErr is SshSftpException)
        assertEquals(SshSftpErrorCode.NOT_FOUND, (brokenErr as SshSftpException).code)
        assertTrue(brokenErr.message.orEmpty().contains("断链"))

        // 4. Rejects oversized file at stat check
        val statTooBigErr = runCatching {
            client.downloadToStream("/root/cert.p12", ByteArrayOutputStream(), maxBytes = 1024L)
        }.exceptionOrNull()
        assertTrue(statTooBigErr is SshSftpException)
        assertEquals(SshSftpErrorCode.FILE_TOO_LARGE, (statTooBigErr as SshSftpException).code)

        // 5. Rejects TOCTOU file that grows past maxBytes during streaming
        val growingChannel = object : ManagedSftpChannel by FakeManagedSftpChannel() {
            override fun stat(path: String): SftpAttrs? = SftpAttrs(isDir = false, sizeBytes = 512L)
            override fun get(path: String): InputStream = ByteArrayInputStream(ByteArray(4096) { 0x42 })
        }
        val growingClient = JschSftpClient(growingChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val toctouErr = runCatching {
            growingClient.downloadToStream("/root/growing.log", ByteArrayOutputStream(), maxBytes = 1024L)
        }.exceptionOrNull()
        assertTrue(toctouErr is SshSftpException)
        assertEquals(SshSftpErrorCode.FILE_TOO_LARGE, (toctouErr as SshSftpException).code)
    }

    @Test
    fun `downloadToStream cancels promptly mid-stream and closes remote InputStream`() = runBlocking {
        val readStarted = CountDownLatch(1)
        val remoteClosed = AtomicBoolean(false)
        val unblocked = CountDownLatch(1)

        val blockingChannel = object : ManagedSftpChannel by FakeManagedSftpChannel() {
            override fun stat(path: String): SftpAttrs? = SftpAttrs(isDir = false, sizeBytes = 1024L)
            override fun get(path: String): InputStream = object : InputStream() {
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    readStarted.countDown()
                    unblocked.await(5, TimeUnit.SECONDS)
                    return -1
                }

                override fun close() {
                    remoteClosed.set(true)
                    unblocked.countDown()
                }
            }
        }
        val client = JschSftpClient(blockingChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.IO)

        var caughtCancellation = false
        val job = launch(Dispatchers.Default) {
            try {
                client.downloadToStream("/root/slow.log", ByteArrayOutputStream(), maxBytes = 1024L * 1024L)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        assertTrue("Expected download read() to start", readStarted.await(3, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue("Expected remote InputStream to be closed on cancellation", remoteClosed.get())
        assertTrue("Expected CancellationException to be thrown after cancellation", caughtCancellation)
    }

    @Test
    fun `rollbackFromBak restores target from both target path and bak path preserves bak handles non-POSIX SFTP v3 and guards invalid cases`() = runBlocking {
        val ch = FakeManagedSftpChannel()
        val originalGood = "Port 22\nPermitRootLogin prohibit-password\n".toByteArray(StandardCharsets.UTF_8)
        val brokenEdit = "Port invalid_broken_config\n".toByteArray(StandardCharsets.UTF_8)
        ch.files["/etc/ssh/sshd_config"] = brokenEdit
        ch.files["/etc/ssh/sshd_config.bak"] = originalGood

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        // 1. Rollback by target path restores original and keeps .bak intact
        val res1 = client.rollbackFromBak("/etc/ssh/sshd_config")
        assertEquals("/etc/ssh/sshd_config", res1.targetPath)
        assertEquals("/etc/ssh/sshd_config.bak", res1.backupPath)
        assertEquals(originalGood.size.toLong(), res1.bytesRestored)
        assertTrue(res1.backupPreserved)
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config"])
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config.bak"])
        assertTrue(client.fileExists("/etc/ssh/sshd_config.bak"))
        assertFalse("No stray rollback temp files left behind", ch.files.keys.any { "anode-rollback" in it })

        // 2. Rollback by selecting the .bak file directly on a non-POSIX SFTP v3 server
        ch.files["/etc/ssh/sshd_config"] = "corrupted again\n".toByteArray(StandardCharsets.UTF_8)
        ch.failPosixRenameOverExisting = true
        val res2 = client.rollbackFromBak("/etc/ssh/sshd_config.bak")
        assertEquals("/etc/ssh/sshd_config", res2.targetPath)
        assertEquals("/etc/ssh/sshd_config.bak", res2.backupPath)
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config"])
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config.bak"])
        assertFalse("No stray prev temp files left behind", ch.files.keys.any { "anode-prev" in it })

        // 3. Recreates deleted original file purely from .bak
        ch.failPosixRenameOverExisting = false
        ch.files.remove("/etc/ssh/sshd_config")
        val res3 = client.rollbackFromBak("/etc/ssh/sshd_config.bak")
        assertEquals("/etc/ssh/sshd_config", res3.targetPath)
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config"])
        assertArrayEquals(originalGood, ch.files["/etc/ssh/sshd_config.bak"])

        // 4. Guards: missing .bak, directory .bak, directory target, oversized .bak, degenerate /.bak
        val missingBakErr = runCatching { client.rollbackFromBak("/etc/ssh/nonexistent.conf") }.exceptionOrNull()
        assertTrue(missingBakErr is SshSftpException)
        assertEquals(SshSftpErrorCode.NOT_FOUND, (missingBakErr as SshSftpException).code)

        ch.dirs += "/etc/ssh/dir.bak"
        val dirBakErr = runCatching { client.rollbackFromBak("/etc/ssh/dir") }.exceptionOrNull()
        assertTrue(dirBakErr is SshSftpException)
        assertEquals(SshSftpErrorCode.IS_DIRECTORY, (dirBakErr as SshSftpException).code)

        ch.dirs += "/etc/ssh/sub"
        ch.files["/etc/ssh/sub.bak"] = "data".toByteArray()
        val dirTargetErr = runCatching { client.rollbackFromBak("/etc/ssh/sub.bak") }.exceptionOrNull()
        assertTrue(dirTargetErr is SshSftpException)
        assertEquals(SshSftpErrorCode.IS_DIRECTORY, (dirTargetErr as SshSftpException).code)

        val oversizedErr = runCatching {
            client.rollbackFromBak("/etc/ssh/sshd_config", maxBytes = 8L)
        }.exceptionOrNull()
        assertTrue(oversizedErr is SshSftpException)
        assertEquals(SshSftpErrorCode.FILE_TOO_LARGE, (oversizedErr as SshSftpException).code)

        val degenerateErr = runCatching { client.rollbackFromBak("/etc/.bak") }.exceptionOrNull()
        assertTrue(degenerateErr is SshSftpException)

        // 5. Staging verification mismatch aborts without overwriting target or deleting .bak, and cleans staging file
        val chBadStage = FakeManagedSftpChannel()
        chBadStage.files["/etc/ssh/sshd_config"] = brokenEdit
        chBadStage.files["/etc/ssh/sshd_config.bak"] = originalGood
        val mismatchChannel = object : ManagedSftpChannel by chBadStage {
            override fun stat(path: String): SftpAttrs? {
                val base = chBadStage.stat(path) ?: return null
                return if ("anode-rollback" in path) base.copy(sizeBytes = base.sizeBytes + 5L) else base
            }
        }
        val badClient = JschSftpClient(mismatchChannel, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val stageErr = runCatching { badClient.rollbackFromBak("/etc/ssh/sshd_config") }.exceptionOrNull()
        assertTrue(stageErr is SshSftpException)
        assertArrayEquals("Target must remain untouched on staging mismatch", brokenEdit, chBadStage.files["/etc/ssh/sshd_config"])
        assertArrayEquals(".bak must remain intact on staging mismatch", originalGood, chBadStage.files["/etc/ssh/sshd_config.bak"])
        assertFalse("Leftover staging file must be cleaned up", chBadStage.files.keys.any { "anode-rollback" in it })
    }

    @Test
    fun `LiteSshSessionManager SFTP download cleans up on failure or cancel and rollback refreshes directory and open editor`() = runTest {
        val vault = SshServerVault(
            vaultFile = File(tempFolder.root, "sftp_dl_rb_vault_${System.nanoTime()}.json"),
            cipher = InMemoryTestCipher(),
            ioDispatcher = testDispatcher,
        )
        val server = vault.saveServer(
            SshServerDraft(
                alias = "OpsBox",
                host = "198.51.100.45",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )

        val ch = FakeManagedSftpChannel()
        ch.files["/etc/ssh/sshd_config"] = "Port 22\n".toByteArray(StandardCharsets.UTF_8)
        val realClient = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)

        val transport = object : SshSftpTransport {
            override suspend fun openSftpSession(
                request: SshConnectionRequest,
                onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
            ): SshSftpClient = realClient
        }
        val noopTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Completed(0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = noopTransport),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
            sftpTransportOverride = transport,
        )
        try {
            manager.openSftpDrawer(server.id)
            manager.sftpListDir("/etc/ssh")
            manager.sftpOpenFile("/etc/ssh/sshd_config", preferEditMode = true)
            assertFalse(manager.uiState.value.sftpDrawer.openFile!!.hasBakBackup)

            // 1. Save with .bak marks hasBakBackup = true and writes sshd_config.bak
            manager.sftpUpdateEditorContent("Port 2222\n# broken line\n")
            manager.sftpSaveFileWithBak()
            val afterSave = manager.uiState.value.sftpDrawer.openFile!!
            assertTrue(afterSave.hasBakBackup)
            assertEquals("/etc/ssh/sshd_config.bak", afterSave.rollbackBackupPath)
            assertEquals("Port 2222\n# broken line\n", afterSave.editedText)
            assertFalse(afterSave.isDirty)

            // 2. Single-file SAF download writes exact content, closes output stream, never calls cleanup
            val outBytes = ByteArrayOutputStream()
            val outClosed = AtomicBoolean(false)
            val cleanupCount = AtomicInteger(0)
            val trackedOut = object : OutputStream() {
                override fun write(b: Int) = outBytes.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = outBytes.write(b, off, len)
                override fun close() {
                    outClosed.set(true)
                    outBytes.close()
                }
            }
            manager.sftpDownloadFileToStream(
                remotePath = "/etc/ssh/sshd_config",
                fileName = "sshd_config",
                outputStream = trackedOut,
                onFailureCleanup = { cleanupCount.incrementAndGet() },
            )
            assertTrue(outClosed.get())
            assertEquals(0, cleanupCount.get())
            assertEquals("Port 2222\n# broken line\n", outBytes.toString(StandardCharsets.UTF_8.name()))
            assertNull(manager.uiState.value.sftpDrawer.errorMessage)
            assertTrue(manager.uiState.value.sftpDrawer.lastBackupBanner.orEmpty().contains("sshd_config"))

            // 3. Download failure (directory) closes output stream and calls cleanup exactly once
            val failOutClosed = AtomicBoolean(false)
            val failCleanupCount = AtomicInteger(0)
            val failOut = object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() {
                    failOutClosed.set(true)
                }
            }
            manager.sftpDownloadFileToStream(
                remotePath = "/etc/ssh",
                fileName = "ssh",
                outputStream = failOut,
                onFailureCleanup = { failCleanupCount.incrementAndGet() },
            )
            assertTrue(failOutClosed.get())
            assertEquals(1, failCleanupCount.get())
            assertTrue(manager.uiState.value.sftpDrawer.errorMessage.orEmpty().contains("目录"))

            // 4. Rollback from .bak while file is open in edit mode restores content, keeps edit mode, resets isDirty
            manager.sftpUpdateEditorContent("unsaved edits before rollback\n")
            assertTrue(manager.uiState.value.sftpDrawer.openFile!!.isDirty)
            manager.sftpRollbackFromBak("/etc/ssh/sshd_config")
            val afterRollback = manager.uiState.value.sftpDrawer.openFile!!
            assertEquals("/etc/ssh/sshd_config", afterRollback.remotePath)
            assertEquals("Port 22\n", afterRollback.originalText)
            assertEquals("Port 22\n", afterRollback.editedText)
            assertFalse(afterRollback.isDirty)
            assertTrue(afterRollback.isEditMode)
            assertTrue(afterRollback.hasBakBackup)
            assertTrue(manager.uiState.value.sftpDrawer.lastBackupBanner.orEmpty().contains("回滚恢复"))
            assertTrue(manager.uiState.value.sftpDrawer.entries.any { it.name == "sshd_config.bak" })

            // 5. Opening the .bak file itself and rolling back switches open viewer to restored original file
            ch.files["/etc/ssh/sshd_config"] = "Port 9999\n".toByteArray(StandardCharsets.UTF_8)
            manager.sftpOpenFile("/etc/ssh/sshd_config.bak", preferEditMode = false)
            val bakView = manager.uiState.value.sftpDrawer.openFile!!
            assertTrue(bakView.isBakBackupFile)
            assertEquals("/etc/ssh/sshd_config", bakView.rollbackTargetPath)
            manager.sftpRollbackFromBak("/etc/ssh/sshd_config.bak")
            val restoredFromBakView = manager.uiState.value.sftpDrawer.openFile!!
            assertEquals("/etc/ssh/sshd_config", restoredFromBakView.remotePath)
            assertEquals("Port 22\n", restoredFromBakView.originalText)
            assertTrue(restoredFromBakView.hasBakBackup)

            // 6. Queued download cancelled before coroutine starts closes OutputStream and invokes cleanup once
            val queuedDispatcher = StandardTestDispatcher(testScheduler)
            val queuedManager = LiteSshSessionManager(
                vaultRepository = vault,
                executor = LiteSshExecutor(transport = noopTransport),
                externalScope = CoroutineScope(SupervisorJob() + queuedDispatcher),
                enableElapsedTicker = false,
                sftpTransportOverride = transport,
            )
            try {
                queuedManager.openSftpDrawer(server.id)
                testScheduler.advanceUntilIdle()
                val cancelledOutClosed = AtomicBoolean(false)
                val cancelledCleanup = AtomicInteger(0)
                val cancelledOut = object : OutputStream() {
                    override fun write(b: Int) = Unit
                    override fun close() {
                        cancelledOutClosed.set(true)
                    }
                }
                queuedManager.sftpDownloadFileToStream(
                    remotePath = "/etc/ssh/sshd_config",
                    fileName = "sshd_config",
                    outputStream = cancelledOut,
                    onFailureCleanup = { cancelledCleanup.incrementAndGet() },
                )
                queuedManager.dismissSftpDrawer()
                testScheduler.advanceUntilIdle()
                assertTrue(cancelledOutClosed.get())
                assertEquals(1, cancelledCleanup.get())
            } finally {
                queuedManager.disposeOwnedScopeForTests()
            }
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }

    @Test
    fun `nested bak rollback restores foo_bak from foo_bak_bak without touching foo and rejects degenerate dot bak names`() = runTest {
        // 1. Valid .bak filename guard rejects degenerate `.bak`, `..bak`, `...bak`, and paths containing `/`
        assertFalse(isValidBakBackupFileName(".bak"))
        assertFalse(isValidBakBackupFileName("..bak"))
        assertFalse(isValidBakBackupFileName("...bak"))
        assertFalse(isValidBakBackupFileName("foo"))
        assertFalse(isValidBakBackupFileName("/etc/foo.bak"))
        assertTrue(isValidBakBackupFileName("foo.bak"))
        assertTrue(isValidBakBackupFileName("foo.bak.bak"))
        assertTrue(isValidBakBackupFileName(".env.bak"))
        assertTrue(isValidBakBackupFileName("....bak"))

        val dotBakOpen = SshSftpOpenFileState(
            remotePath = "/etc/..bak",
            fileName = "..bak",
            originalText = "",
            editedText = "",
            hasBakBackup = false,
        )
        assertFalse(dotBakOpen.isBakBackupFile)
        assertNull(dotBakOpen.rollbackTargetPath)
        assertNull(dotBakOpen.rollbackBackupPath)

        val dotDotBakOpen = SshSftpOpenFileState(
            remotePath = "/etc/...bak",
            fileName = "...bak",
            originalText = "",
            editedText = "",
            hasBakBackup = false,
        )
        assertFalse(dotDotBakOpen.isBakBackupFile)
        assertNull(dotDotBakOpen.rollbackTargetPath)
        assertNull(dotDotBakOpen.rollbackBackupPath)

        // 2. Client-level rollback on foo.bak.bak restores ONLY foo.bak and never modifies foo
        val ch = FakeManagedSftpChannel()
        val fooContent = "live foo content\n".toByteArray(StandardCharsets.UTF_8)
        val fooBakEdited = "edited foo.bak content\n".toByteArray(StandardCharsets.UTF_8)
        val fooBakBakOriginal = "original foo.bak snapshot\n".toByteArray(StandardCharsets.UTF_8)
        ch.files["/etc/ssh/foo"] = fooContent
        ch.files["/etc/ssh/foo.bak"] = fooBakEdited
        ch.files["/etc/ssh/foo.bak.bak"] = fooBakBakOriginal

        val client = JschSftpClient(ch, homeDirectory = "/root", ioDispatcher = Dispatchers.Unconfined)
        val nestedRes = client.rollbackFromBak("/etc/ssh/foo.bak.bak")
        assertEquals("/etc/ssh/foo.bak", nestedRes.targetPath)
        assertEquals("/etc/ssh/foo.bak.bak", nestedRes.backupPath)
        assertArrayEquals("foo.bak must be restored from foo.bak.bak", fooBakBakOriginal, ch.files["/etc/ssh/foo.bak"])
        assertArrayEquals("foo.bak.bak must be preserved", fooBakBakOriginal, ch.files["/etc/ssh/foo.bak.bak"])
        assertArrayEquals("foo must NEVER be modified when rolling back foo.bak.bak", fooContent, ch.files["/etc/ssh/foo"])

        assertTrue(runCatching { client.rollbackFromBak("/etc/..bak") }.exceptionOrNull() is SshSftpException)
        assertTrue(runCatching { client.rollbackFromBak("/etc/...bak") }.exceptionOrNull() is SshSftpException)

        // 3. Session manager flow passing rollbackBackupPath for nested foo.bak.bak restores foo.bak and leaves foo intact
        ch.files["/etc/ssh/foo.bak"] = fooBakEdited
        val vault = SshServerVault(
            vaultFile = File(tempFolder.root, "sftp_nested_bak_vault_${System.nanoTime()}.json"),
            cipher = InMemoryTestCipher(),
            ioDispatcher = testDispatcher,
        )
        val server = vault.saveServer(
            SshServerDraft(
                alias = "NestedBakBox",
                host = "198.51.100.46",
                port = 22,
                username = "root",
                authMethod = SshAuthMethod.PASSWORD,
                secret = "pw",
            ),
        )
        val transport = object : SshSftpTransport {
            override suspend fun openSftpSession(
                request: SshConnectionRequest,
                onHostKeyObserved: (HostKeyVerificationResult, String?) -> Unit,
            ): SshSftpClient = client
        }
        val noopTransport = object : SshTransport {
            override fun execute(request: SshConnectionRequest, command: String): Flow<SshStreamEvent> = flow {
                emit(SshStreamEvent.Completed(0))
            }
        }
        val manager = LiteSshSessionManager(
            vaultRepository = vault,
            executor = LiteSshExecutor(transport = noopTransport),
            externalScope = CoroutineScope(SupervisorJob() + testDispatcher),
            enableElapsedTicker = false,
            sftpTransportOverride = transport,
        )
        try {
            manager.openSftpDrawer(server.id)
            manager.sftpListDir("/etc/ssh")
            manager.sftpOpenFile("/etc/ssh/foo.bak.bak", preferEditMode = false)
            val openNested = manager.uiState.value.sftpDrawer.openFile!!
            assertTrue(openNested.isBakBackupFile)
            assertEquals("/etc/ssh/foo.bak", openNested.rollbackTargetPath)
            assertEquals("/etc/ssh/foo.bak.bak", openNested.rollbackBackupPath)

            // Matches SshSftpDrawerSheet confirm dialog passing rollbackBackupPath
            manager.sftpRollbackFromBak(openNested.rollbackBackupPath!!)
            assertArrayEquals("foo.bak must be restored", fooBakBakOriginal, ch.files["/etc/ssh/foo.bak"])
            assertArrayEquals("foo must remain untouched", fooContent, ch.files["/etc/ssh/foo"])
            assertEquals("/etc/ssh/foo.bak", manager.uiState.value.sftpDrawer.openFile?.remotePath)
            assertEquals("original foo.bak snapshot\n", manager.uiState.value.sftpDrawer.openFile?.originalText)
        } finally {
            manager.disposeOwnedScopeForTests()
        }
    }
}
