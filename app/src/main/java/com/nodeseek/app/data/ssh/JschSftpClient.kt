package com.nodeseek.app.data.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.nodeseek.app.domain.ssh.SshSftpClient
import com.nodeseek.app.domain.ssh.SshSftpEntry
import com.nodeseek.app.domain.ssh.SshSftpErrorCode
import com.nodeseek.app.domain.ssh.SshSftpException
import com.nodeseek.app.domain.ssh.SshSftpRollbackResult
import com.nodeseek.app.domain.ssh.SshSftpTextContent
import com.nodeseek.app.domain.ssh.SshSftpWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class SftpLsEntry(
    val filename: String,
    val longname: String = "",
    val isDir: Boolean,
    val isLink: Boolean = false,
    val sizeBytes: Long = 0L,
    val permissionsString: String = "",
    val modifiedEpochSeconds: Long = 0L,
)

internal data class SftpAttrs(
    val isDir: Boolean,
    val isLink: Boolean = false,
    val sizeBytes: Long = 0L,
    val permissionsString: String = "",
    val modifiedEpochSeconds: Long = 0L,
)

/**
 * Thin wrapper over `com.jcraft.jsch.ChannelSftp` allowing deterministic JVM unit testing
 * of [JschSftpClient] without requiring a live `sshd` server.
 */
internal interface ManagedSftpChannel {
    val isClosed: Boolean
    fun connect(connectTimeoutMillis: Int)
    fun pwd(): String
    fun getHome(): String
    fun ls(path: String): List<SftpLsEntry>
    fun stat(path: String): SftpAttrs?
    fun lstat(path: String): SftpAttrs?
    fun get(path: String): InputStream
    fun get(path: String, skipOffsetBytes: Long): InputStream
    fun put(inputStream: InputStream, path: String, overwrite: Boolean = true)
    fun rename(oldPath: String, newPath: String) {
        throw UnsupportedOperationException("rename not supported by channel implementation")
    }
    fun mkdir(path: String)
    fun rm(path: String)
    fun rmdir(path: String)
    fun disconnect()
}

internal class JschManagedSftpChannel(
    private val channel: ChannelSftp,
) : ManagedSftpChannel {

    override val isClosed: Boolean
        get() = channel.isClosed

    override fun connect(connectTimeoutMillis: Int) {
        channel.connect(connectTimeoutMillis)
        runCatching { channel.setFilenameEncoding("UTF-8") }
    }

    override fun pwd(): String = runSftpCall("pwd") { channel.pwd() }

    override fun getHome(): String = runSftpCall("getHome") { channel.home }

    override fun ls(path: String): List<SftpLsEntry> = runSftpCall(path) {
        val raw = channel.ls(path)
        val entries = ArrayList<SftpLsEntry>(raw.size)
        for (lsEntry in raw) {
            if (lsEntry == null) continue
            val attrs: SftpATTRS? = lsEntry.attrs
            entries += SftpLsEntry(
                filename = lsEntry.filename.orEmpty(),
                longname = lsEntry.longname.orEmpty(),
                isDir = attrs?.isDir == true,
                isLink = attrs?.isLink == true,
                sizeBytes = attrs?.size ?: 0L,
                permissionsString = attrs?.permissionsString.orEmpty(),
                modifiedEpochSeconds = attrs?.mTime?.toLong() ?: 0L,
            )
        }
        entries
    }

    override fun stat(path: String): SftpAttrs? = try {
        channel.stat(path)?.toDomainAttrs()
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw mapJschSftpException(e, path)
    }

    override fun lstat(path: String): SftpAttrs? = try {
        channel.lstat(path)?.toDomainAttrs()
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw mapJschSftpException(e, path)
    }

    override fun get(path: String): InputStream = runSftpCall(path) {
        channel.get(path)
    }

    override fun get(path: String, skipOffsetBytes: Long): InputStream = runSftpCall(path) {
        channel.get(path, null, skipOffsetBytes.coerceAtLeast(0L))
    }

    override fun put(inputStream: InputStream, path: String, overwrite: Boolean) {
        runSftpCall(path) {
            val mode = if (overwrite) ChannelSftp.OVERWRITE else ChannelSftp.RESUME
            channel.put(inputStream, path, mode)
        }
    }

    override fun rename(oldPath: String, newPath: String) {
        runSftpCall(newPath) {
            channel.rename(oldPath, newPath)
        }
    }

    override fun mkdir(path: String) {
        runSftpCall(path) { channel.mkdir(path) }
    }

    override fun rm(path: String) {
        runSftpCall(path) { channel.rm(path) }
    }

    override fun rmdir(path: String) {
        runSftpCall(path) { channel.rmdir(path) }
    }

    override fun disconnect() {
        channel.disconnect()
    }

    private inline fun <T> runSftpCall(target: String, block: () -> T): T {
        return try {
            block()
        } catch (e: SftpException) {
            findWrappedSshSftpException(e)?.let { throw it }
            throw mapJschSftpException(e, target)
        }
    }

    private fun findWrappedSshSftpException(root: Throwable): SshSftpException? {
        var cursor: Throwable? = root.cause
        var depth = 0
        while (cursor != null && depth < 8) {
            if (cursor is SshSftpException) return cursor
            cursor = cursor.cause
            depth++
        }
        return null
    }

    private fun SftpATTRS.toDomainAttrs(): SftpAttrs = SftpAttrs(
        isDir = isDir,
        isLink = isLink,
        sizeBytes = size,
        permissionsString = permissionsString.orEmpty(),
        modifiedEpochSeconds = mTime.toLong(),
    )

    companion object {
        internal fun mapJschSftpException(e: SftpException, target: String): SshSftpException {
            val code = when (e.id) {
                ChannelSftp.SSH_FX_NO_SUCH_FILE -> SshSftpErrorCode.NOT_FOUND
                ChannelSftp.SSH_FX_PERMISSION_DENIED -> SshSftpErrorCode.PERMISSION_DENIED
                else -> SshSftpErrorCode.UNKNOWN
            }
            val msg = when (code) {
                SshSftpErrorCode.NOT_FOUND -> "远程路径不存在：$target"
                SshSftpErrorCode.PERMISSION_DENIED -> "权限不足（$target），请检查账户权限或使用 root 登录"
                else -> "SFTP 操作失败（$target）：${e.message?.takeIf { it.isNotBlank() } ?: "code=${e.id}"}"
            }
            return SshSftpException(code = code, message = msg, cause = e)
        }
    }
}

/**
 * Coroutine-safe [SshSftpClient] serializing all operations against a single `ChannelSftp`
 * via [Mutex] on [ioDispatcher], supporting directory browsing, log tailing, binary guards,
 * streaming uploads, and atomic-intent `.bak` backups before config overwrites.
 */
class JschSftpClient internal constructor(
    private val channel: ManagedSftpChannel,
    override val homeDirectory: String,
    private val onCloseResources: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SshSftpClient {

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = !closed.get() && !channel.isClosed

    override suspend fun listDir(path: String): List<SshSftpEntry> = serializedOp {
        val resolvedDir = normalizeRemoteDirPath(path, homeDirectory)
        val rawEntries = channel.ls(resolvedDir)
        val entries = ArrayList<SshSftpEntry>(rawEntries.size)
        var symlinkStatsPerformed = 0
        for (entry in rawEntries) {
            currentCoroutineContext().ensureActive()
            if (entry.filename.isEmpty() || entry.filename == "." || entry.filename == "..") {
                continue
            }
            val childPath = joinRemotePath(resolvedDir, entry.filename)
            val resolvedIsDir = if (entry.isLink && symlinkStatsPerformed < MAX_SYMLINK_STATS_PER_DIR) {
                symlinkStatsPerformed++
                runCatching { channel.stat(childPath)?.isDir == true }.getOrDefault(entry.isDir)
            } else {
                entry.isDir
            }
            entries += SshSftpEntry(
                name = entry.filename,
                fullPath = childPath,
                isDirectory = resolvedIsDir,
                isSymlink = entry.isLink,
                sizeBytes = entry.sizeBytes.coerceAtLeast(0L),
                permissionsString = entry.permissionsString,
                modifiedEpochSeconds = entry.modifiedEpochSeconds.coerceAtLeast(0L),
            )
        }
        entries.sortWith(
            compareByDescending<SshSftpEntry> { it.isDirectory }
                .thenBy { it.name.lowercase() },
        )
        entries
    }

    override suspend fun readTextPreview(
        remotePath: String,
        maxBytes: Long,
        tailIfLarger: Boolean,
    ): SshSftpTextContent = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        val safeMax = maxBytes.coerceAtLeast(1L)
        val attrs = channel.stat(cleanPath) ?: run {
            val linkAttrs = runCatching { channel.lstat(cleanPath) }.getOrNull()
            if (linkAttrs?.isLink == true) {
                throw SshSftpException(
                    SshSftpErrorCode.NOT_FOUND,
                    "符号链接指向的目标不存在（断链）：$cleanPath",
                )
            }
            throw SshSftpException(SshSftpErrorCode.NOT_FOUND, "文件不存在：$cleanPath")
        }
        if (attrs.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "目标是目录，无法作为文本打开：$cleanPath")
        }

        val totalBytes = attrs.sizeBytes.coerceAtLeast(0L)
        if (totalBytes > safeMax && !tailIfLarger) {
            throw SshSftpException(
                code = SshSftpErrorCode.FILE_TOO_LARGE,
                message = "文件超过 ${safeMax / 1024} KB，不支持在线编辑以防截断",
            )
        }

        val isTruncated = totalBytes > safeMax
        val offset = if (isTruncated) (totalBytes - safeMax).coerceAtLeast(0L) else 0L
        val readLimit = minOf(safeMax, Int.MAX_VALUE.toLong()).toInt()
        val payloadBytes = if (offset > 0L) {
            channel.get(cleanPath, offset).use { stream ->
                readAtMost(stream, readLimit)
            }
        } else {
            channel.get(cleanPath).use { stream ->
                readAtMost(stream, readLimit)
            }
        }

        val isBinary = isLikelyBinary(payloadBytes)
        val text = if (isBinary) {
            ""
        } else {
            var textOffset = 0
            if (offset > 0L) {
                var skipped = 0
                while (textOffset < payloadBytes.size &&
                    skipped < 3 &&
                    (payloadBytes[textOffset].toInt() and 0xC0) == 0x80
                ) {
                    textOffset++
                    skipped++
                }
            }
            String(payloadBytes, textOffset, payloadBytes.size - textOffset, StandardCharsets.UTF_8)
        }
        val canEdit = !isTruncated && !isBinary && totalBytes <= SshSftpClient.MAX_EDITABLE_BYTES

        SshSftpTextContent(
            remotePath = cleanPath,
            text = text,
            totalBytes = totalBytes,
            readBytes = payloadBytes.size.toLong(),
            isTruncatedFromHead = isTruncated,
            isBinaryDetected = isBinary,
            canEdit = canEdit,
        )
    }

    override suspend fun writeWithBakBackup(
        remotePath: String,
        content: ByteArray,
        createBackupIfExists: Boolean,
    ): SshSftpWriteResult = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        if (content.size.toLong() > SshSftpClient.MAX_EDITABLE_BYTES) {
            throw SshSftpException(
                code = SshSftpErrorCode.FILE_TOO_LARGE,
                message = "待保存内容超过 ${SshSftpClient.MAX_EDITABLE_BYTES / 1024} KB 上限",
            )
        }

        val existing = channel.stat(cleanPath)
        if (existing != null && existing.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "目标路径是目录，无法覆盖写入：$cleanPath")
        }

        var backupCreated = false
        var backupPath: String? = null
        if (existing != null && createBackupIfExists) {
            if (existing.sizeBytes > SshSftpClient.MAX_EDITABLE_BYTES) {
                throw SshSftpException(
                    code = SshSftpErrorCode.FILE_TOO_LARGE,
                    message = "原文件过大（${existing.sizeBytes / 1024} KB），暂不支持在线覆写备份",
                )
            }
            val maxEditableInt = SshSftpClient.MAX_EDITABLE_BYTES.toInt()
            val originalBytes = channel.get(cleanPath).use { stream ->
                readAtMost(stream, maxEditableInt + 1)
            }
            if (originalBytes.size.toLong() > SshSftpClient.MAX_EDITABLE_BYTES) {
                throw SshSftpException(
                    code = SshSftpErrorCode.FILE_TOO_LARGE,
                    message = "原文件在读取备份时已超过 ${SshSftpClient.MAX_EDITABLE_BYTES / 1024} KB 上限，已中止覆盖原文件",
                )
            }
            val candidateBackupPath = "$cleanPath.bak"
            try {
                channel.put(
                    inputStream = ByteArrayInputStream(originalBytes),
                    path = candidateBackupPath,
                    overwrite = true,
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (t is SshSftpException) throw t
                if (t is SftpException) {
                    throw JschManagedSftpChannel.mapJschSftpException(t, candidateBackupPath)
                }
                throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "创建备份文件 $candidateBackupPath 失败，已中止覆盖原文件：${t.message ?: t.javaClass.simpleName}",
                    cause = t,
                )
            }
            val verifiedBackup = channel.stat(candidateBackupPath)
                ?: throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "备份文件 $candidateBackupPath 未能通过校验，已中止覆盖原文件",
                )
            if (verifiedBackup.sizeBytes != originalBytes.size.toLong()) {
                throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "备份文件 $candidateBackupPath 写入大小与原文件不一致（期望 ${originalBytes.size} B，实际 ${verifiedBackup.sizeBytes} B），已中止覆盖原文件",
                )
            }
            backupCreated = true
            backupPath = candidateBackupPath
        }

        channel.put(
            inputStream = ByteArrayInputStream(content),
            path = cleanPath,
            overwrite = true,
        )

        SshSftpWriteResult(
            remotePath = cleanPath,
            backupPath = backupPath,
            bytesWritten = content.size.toLong(),
            backupCreated = backupCreated,
        )
    }

    override suspend fun uploadStream(
        remotePath: String,
        inputStream: InputStream,
        overwrite: Boolean,
    ): Long = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        val existing = channel.stat(cleanPath)
        if (existing != null && existing.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "目标路径是目录，无法上传覆盖：$cleanPath")
        }
        val useAtomicStaging = existing != null && overwrite
        val stagingPath = if (useAtomicStaging) {
            val parentDir = parentDirectory(cleanPath)
            val baseName = cleanPath.substringAfterLast('/')
            val token = UUID.randomUUID().toString().replace("-", "").take(10)
            joinRemotePath(parentDir, ".$baseName.anode-tmp-$token")
        } else {
            cleanPath
        }
        val cancelled = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val counted = BoundedCountingInputStream(
            delegate = inputStream,
            maxBytes = SshSftpClient.MAX_UPLOAD_BYTES,
            cancelled = cancelled,
        )
        coroutineScope {
            val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!completed.get()) {
                        cancelled.set(true)
                    }
                }
            }
            try {
                channel.put(
                    inputStream = counted,
                    path = stagingPath,
                    overwrite = if (useAtomicStaging) true else overwrite,
                )
                if (cancelled.get()) {
                    runCatching { if (!channel.isClosed) channel.rm(stagingPath) }
                    throw CancellationException("SFTP 上传已取消")
                }
                if (useAtomicStaging) {
                    replaceExistingFileAtomically(
                        stagingPath = stagingPath,
                        targetPath = cleanPath,
                    )
                }
                counted.bytesRead.get()
            } catch (t: Throwable) {
                if (useAtomicStaging || existing == null) {
                    runCatching { if (!channel.isClosed) channel.rm(stagingPath) }
                }
                if (cancelled.get() && t !is CancellationException) {
                    throw CancellationException("SFTP 上传已取消", t)
                }
                throw t
            } finally {
                completed.set(true)
                cancelWatcher.cancel()
            }
        }
    }

    /**
     * Atomically promotes [stagingPath] over an existing [targetPath].
     *
     * OpenSSH SFTP (`posix-rename@openssh.com`) supports overwriting [targetPath] in one rename;
     * non-POSIX SFTP v3 servers (e.g. Dropbear) reject rename-over-existing, in which case we
     * move [targetPath] aside to a sibling rollback path, rename [stagingPath] into place, and
     * either clean up the rollback copy or restore [targetPath] on failure.
     */
    private fun replaceExistingFileAtomically(
        stagingPath: String,
        targetPath: String,
    ) {
        val directErr = try {
            channel.rename(stagingPath, targetPath)
            return
        } catch (t: Throwable) {
            t
        }
        val parentDir = parentDirectory(targetPath)
        val baseName = targetPath.substringAfterLast('/')
        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val rollbackPath = joinRemotePath(parentDir, ".$baseName.anode-prev-$token")
        var movedOriginalAside = false
        try {
            channel.rename(targetPath, rollbackPath)
            movedOriginalAside = true
            channel.rename(stagingPath, targetPath)
            runCatching { if (!channel.isClosed) channel.rm(rollbackPath) }
        } catch (fallbackErr: Throwable) {
            if (movedOriginalAside) {
                runCatching {
                    if (!channel.isClosed) channel.rename(rollbackPath, targetPath)
                }
            }
            throw if (directErr is SshSftpException) directErr else fallbackErr
        }
    }

    override suspend fun downloadToStream(
        remotePath: String,
        output: OutputStream,
        maxBytes: Long,
    ): Long = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        val safeMax = maxBytes.coerceAtLeast(1L)
        val attrs = channel.stat(cleanPath) ?: run {
            val linkAttrs = runCatching { channel.lstat(cleanPath) }.getOrNull()
            if (linkAttrs?.isLink == true) {
                throw SshSftpException(
                    SshSftpErrorCode.NOT_FOUND,
                    "符号链接指向的目标不存在（断链）：$cleanPath",
                )
            }
            throw SshSftpException(SshSftpErrorCode.NOT_FOUND, "文件不存在：$cleanPath")
        }
        if (attrs.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "目标是目录，仅支持单文件下载：$cleanPath")
        }
        if (attrs.sizeBytes > safeMax) {
            throw SshSftpException(
                code = SshSftpErrorCode.FILE_TOO_LARGE,
                message = "文件超过 ${formatSizeLimitLabel(safeMax)} 下载上限，暂不支持单文件导出",
            )
        }

        val remoteStream = channel.get(cleanPath)
        val cancelled = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        coroutineScope {
            val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!completed.get()) {
                        cancelled.set(true)
                        runCatching { remoteStream.close() }
                    }
                }
            }
            try {
                var totalBytes = 0L
                val buffer = ByteArray(16 * 1024)
                remoteStream.use { input ->
                    while (true) {
                        if (cancelled.get()) {
                            throw CancellationException("SFTP 下载已取消")
                        }
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > 0) {
                            if (cancelled.get()) {
                                throw CancellationException("SFTP 下载已取消")
                            }
                            val nextTotal = totalBytes + n.toLong()
                            if (nextTotal > safeMax) {
                                throw SshSftpException(
                                    code = SshSftpErrorCode.FILE_TOO_LARGE,
                                    message = "下载内容超过 ${formatSizeLimitLabel(safeMax)} 上限，已中止导出",
                                )
                            }
                            output.write(buffer, 0, n)
                            totalBytes = nextTotal
                        }
                    }
                    if (cancelled.get()) {
                        throw CancellationException("SFTP 下载已取消")
                    }
                    output.flush()
                }
                totalBytes
            } catch (t: Throwable) {
                if (cancelled.get() && t !is CancellationException) {
                    throw CancellationException("SFTP 下载已取消", t)
                }
                throw t
            } finally {
                completed.set(true)
                cancelWatcher.cancel()
            }
        }
    }

    override suspend fun rollbackFromBak(
        remotePath: String,
        maxBytes: Long,
    ): SshSftpRollbackResult = serializedOp {
        val (targetPath, backupPath) = resolveRollbackPaths(remotePath, homeDirectory)
        val safeMax = maxBytes.coerceAtLeast(1L)

        val bakAttrs = channel.stat(backupPath) ?: run {
            val linkAttrs = runCatching { channel.lstat(backupPath) }.getOrNull()
            if (linkAttrs?.isLink == true) {
                throw SshSftpException(
                    SshSftpErrorCode.NOT_FOUND,
                    "备份符号链接指向的目标不存在（断链）：$backupPath",
                )
            }
            throw SshSftpException(SshSftpErrorCode.NOT_FOUND, "未找到备份文件：$backupPath")
        }
        if (bakAttrs.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "备份路径是目录，无法执行回滚：$backupPath")
        }
        if (bakAttrs.sizeBytes > safeMax) {
            throw SshSftpException(
                code = SshSftpErrorCode.FILE_TOO_LARGE,
                message = "备份文件超过 ${formatSizeLimitLabel(safeMax)} 回滚上限，已中止恢复",
            )
        }

        val targetAttrs = channel.stat(targetPath)
        if (targetAttrs != null && targetAttrs.isDir) {
            throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "回滚目标路径是目录，无法覆盖：$targetPath")
        }

        val maxInt = minOf(safeMax, Int.MAX_VALUE.toLong()).toInt()
        val readLimit = if (maxInt == Int.MAX_VALUE) Int.MAX_VALUE else maxInt + 1
        val backupBytes = channel.get(backupPath).use { stream ->
            readAtMost(stream, readLimit)
        }
        if (backupBytes.size.toLong() > safeMax) {
            throw SshSftpException(
                code = SshSftpErrorCode.FILE_TOO_LARGE,
                message = "备份文件在读取时已超过 ${formatSizeLimitLabel(safeMax)} 上限，已中止恢复",
            )
        }
        currentCoroutineContext().ensureActive()

        val parentDir = parentDirectory(targetPath)
        val baseName = targetPath.substringAfterLast('/')
        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val stagingPath = joinRemotePath(parentDir, ".$baseName.anode-rollback-$token")
        try {
            channel.put(
                inputStream = ByteArrayInputStream(backupBytes),
                path = stagingPath,
                overwrite = true,
            )
            val stagedAttrs = channel.stat(stagingPath)
                ?: throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "回滚临时文件校验失败，已中止覆盖原文件（.bak 备份保持完整）",
                )
            if (stagedAttrs.sizeBytes != backupBytes.size.toLong()) {
                throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "回滚临时文件大小与备份不一致（期望 ${backupBytes.size} B，实际 ${stagedAttrs.sizeBytes} B），已中止覆盖原文件",
                )
            }
            replaceExistingFileAtomically(
                stagingPath = stagingPath,
                targetPath = targetPath,
            )
        } catch (t: Throwable) {
            runCatching { if (!channel.isClosed) channel.rm(stagingPath) }
            throw t
        }

        SshSftpRollbackResult(
            targetPath = targetPath,
            backupPath = backupPath,
            bytesRestored = backupBytes.size.toLong(),
            backupPreserved = true,
        )
    }

    override suspend fun fileExists(remotePath: String): Boolean = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        val attrs = channel.stat(cleanPath)
        attrs != null && !attrs.isDir
    }

    override suspend fun mkdir(remotePath: String) = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        channel.mkdir(cleanPath)
    }

    override suspend fun delete(remotePath: String, isDirectory: Boolean) = serializedOp {
        val cleanPath = resolveFilePath(remotePath, homeDirectory)
        // Symlinks (even when pointing to directories) must be unlinked via rm(), never rmdir().
        val isSymlink = if (isDirectory) {
            runCatching { channel.lstat(cleanPath)?.isLink == true }.getOrDefault(false)
        } else {
            false
        }
        if (isDirectory && !isSymlink) {
            channel.rmdir(cleanPath)
        } else {
            channel.rm(cleanPath)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channel.disconnect() }
        runCatching { onCloseResources() }
    }

    private suspend inline fun <T> serializedOp(crossinline block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        if (closed.get() || channel.isClosed) {
            throw SshSftpException(SshSftpErrorCode.CONNECTION_LOST, "SFTP 会话已断开，请重新连接")
        }
        return mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed.get() || channel.isClosed) {
                throw SshSftpException(SshSftpErrorCode.CONNECTION_LOST, "SFTP 会话已断开，请重新连接")
            }
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (sftpEx: SshSftpException) {
                    throw sftpEx
                } catch (e: SftpException) {
                    var cause: Throwable? = e.cause
                    var depth = 0
                    while (cause != null && depth < 8) {
                        if (cause is SshSftpException) throw cause
                        cause = cause.cause
                        depth++
                    }
                    throw JschManagedSftpChannel.mapJschSftpException(e, "")
                } catch (t: Throwable) {
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    val code = if (channel.isClosed ||
                        msg.contains("closed", ignoreCase = true) ||
                        msg.contains("pipe", ignoreCase = true) ||
                        msg.contains("disconnect", ignoreCase = true)
                    ) {
                        SshSftpErrorCode.CONNECTION_LOST
                    } else {
                        SshSftpErrorCode.UNKNOWN
                    }
                    throw SshSftpException(code = code, message = msg, cause = t)
                }
            }
        }
    }

    private class BoundedCountingInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
        private val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) : FilterInputStream(delegate) {
        val bytesRead = AtomicLong(0L)

        override fun read(): Int {
            if (cancelled.get()) throw CancellationException("SFTP 上传已取消")
            val b = super.read()
            if (b >= 0) {
                val next = bytesRead.incrementAndGet()
                if (next > maxBytes) {
                    throw SshSftpException(
                        SshSftpErrorCode.FILE_TOO_LARGE,
                        "上传文件超过 ${maxBytes / (1024L * 1024L)} MB 上限",
                    )
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (cancelled.get()) throw CancellationException("SFTP 上传已取消")
            val count = super.read(b, off, len)
            if (count > 0) {
                val next = bytesRead.addAndGet(count.toLong())
                if (next > maxBytes) {
                    throw SshSftpException(
                        SshSftpErrorCode.FILE_TOO_LARGE,
                        "上传文件超过 ${maxBytes / (1024L * 1024L)} MB 上限",
                    )
                }
            }
            return count
        }
    }

    companion object {
        internal const val MAX_SYMLINK_STATS_PER_DIR: Int = 64

        private fun rejectControlCharsInPath(raw: String) {
            if (raw.any { it == '\u0000' || it == '\r' || it == '\n' }) {
                throw SshSftpException(
                    code = SshSftpErrorCode.UNKNOWN,
                    message = "远程路径包含非法控制字符",
                )
            }
        }

        internal fun normalizeRemoteDirPath(rawPath: String, homeDirectory: String): String {
            rejectControlCharsInPath(rawPath)
            rejectControlCharsInPath(homeDirectory)
            val cleanHome = homeDirectory.trim().ifBlank { "/" }.let { normalizeSlashes(it) }
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty() || trimmed == ".") return cleanHome
            if (trimmed == "~") return cleanHome
            if (trimmed.startsWith("~/")) {
                return joinRemotePath(cleanHome, trimmed.removePrefix("~/"))
            }
            val absolute = if (trimmed.startsWith("/")) trimmed else joinRemotePath(cleanHome, trimmed)
            return normalizeSlashes(absolute)
        }

        internal fun resolveFilePath(rawPath: String, homeDirectory: String): String {
            rejectControlCharsInPath(rawPath)
            rejectControlCharsInPath(homeDirectory)
            val cleanHome = homeDirectory.trim().ifBlank { "/" }.let { normalizeSlashes(it) }
            val trimmed = rawPath.trim()
            require(trimmed.isNotEmpty()) { "远程路径不能为空" }
            val absolute = when {
                trimmed == "~" -> cleanHome
                trimmed.startsWith("~/") -> joinRemotePath(cleanHome, trimmed.removePrefix("~/"))
                trimmed.startsWith("/") -> trimmed
                else -> joinRemotePath(cleanHome, trimmed)
            }
            return normalizeSlashes(absolute)
        }

        internal fun joinRemotePath(baseDir: String, child: String): String {
            rejectControlCharsInPath(baseDir)
            rejectControlCharsInPath(child)
            val cleanChild = child.trim().trimStart('/')
            if (cleanChild.isEmpty()) return normalizeSlashes(baseDir)
            val cleanBase = normalizeSlashes(baseDir)
            val joined = if (cleanBase == "/") "/$cleanChild" else "$cleanBase/$cleanChild"
            return normalizeSlashes(joined)
        }

        internal fun normalizeSlashes(path: String): String {
            rejectControlCharsInPath(path)
            val parts = path.split('/')
            val stack = ArrayDeque<String>()
            for (seg in parts) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(seg)
                }
            }
            return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
        }

        internal fun parentDirectory(path: String): String {
            val normalized = normalizeSlashes(path)
            if (normalized == "/") return "/"
            val lastSlash = normalized.lastIndexOf('/')
            return if (lastSlash <= 0) "/" else normalized.substring(0, lastSlash)
        }

        /**
         * Resolves either a target file path (`/etc/ssh/sshd_config`) or its `.bak` backup path
         * (`/etc/ssh/sshd_config.bak`) into `(targetPath, backupPath)`.
         */
        internal fun resolveRollbackPaths(
            remotePath: String,
            homeDirectory: String,
        ): Pair<String, String> {
            val clean = resolveFilePath(remotePath, homeDirectory)
            if (clean == "/") {
                throw SshSftpException(SshSftpErrorCode.IS_DIRECTORY, "根目录无法执行 .bak 回滚")
            }
            return if (clean.endsWith(".bak")) {
                val target = clean.removeSuffix(".bak")
                val targetName = target.substringAfterLast('/')
                if (target.isEmpty() || target == "/" || targetName.isEmpty() || targetName == "." || targetName == "..") {
                    throw SshSftpException(
                        code = SshSftpErrorCode.UNKNOWN,
                        message = "无效的备份文件名，无法推导回滚目标：$clean",
                    )
                }
                target to clean
            } else {
                clean to "$clean.bak"
            }
        }

        private fun formatSizeLimitLabel(maxBytes: Long): String = when {
            maxBytes >= 1024L * 1024L -> "${maxBytes / (1024L * 1024L)} MB"
            maxBytes >= 1024L -> "${maxBytes / 1024L} KB"
            else -> "$maxBytes B"
        }

        internal fun isLikelyBinary(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return false
            val sampleLen = bytes.size.coerceAtMost(8192)
            var controlCount = 0
            for (i in 0 until sampleLen) {
                val unsigned = bytes[i].toInt() and 0xFF
                if (unsigned == 0x00) return true
                // Allow TAB (0x09), LF (0x0A), CR (0x0D), ESC (0x1B)
                val isControl = unsigned < 0x20 &&
                    unsigned != 0x09 &&
                    unsigned != 0x0A &&
                    unsigned != 0x0D &&
                    unsigned != 0x1B
                if (isControl) controlCount++
            }
            return controlCount.toDouble() / sampleLen.toDouble() > 0.10
        }

        private fun readAtMost(stream: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8192)
            var remaining = maxBytes
            while (remaining > 0) {
                val n = stream.read(buffer, 0, minOf(buffer.size, remaining))
                if (n < 0) break
                if (n > 0) {
                    out.write(buffer, 0, n)
                    remaining -= n
                }
            }
            return out.toByteArray()
        }
    }
}
