package com.nodeseek.app.data.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Shared POSIX shell primitives, GZIP+Base64 heredoc staging, ANSI stripping, and marker parsing
 * used by both cloud restock (`anode_restockd.py`) and Telegram cloud monitor (`anode_tg_monitord.py`)
 * daemons so security & reliability fixes never drift across modules.
 */
object RemotePosixShellSupport {

    const val DEFAULT_MAX_REMOTE_DECODED_BYTES: Int = 2 * 1024 * 1024
    const val DEFAULT_BASE64_WRAP_COLUMNS: Int = 76

    val SAFE_BASE64_REGEX: Regex = Regex("""^[A-Za-z0-9+/=_-]+$""")
    val SAFE_STAGED_FILENAME_REGEX: Regex = Regex("""^[A-Za-z0-9._-]+$""")
    val SAFE_OCTAL_MODE_REGEX: Regex = Regex("""^[0-7]{3,4}$""")
    val ANSI_ESCAPE_REGEX: Regex =
        Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")

    /**
     * Bounded POSIX wait loop after sending `SIGTERM` to a verified daemon PID
     * (polling `kill -0` up to 20 × 0.2s ≈ 4s), escalating to `SIGKILL` if the process is still
     * alive so subsequent `--watchdog` invocations never race with an exiting daemon.
     */
    const val STOP_VERIFIED_PID_SHELL: String =
        """kill -TERM "${'$'}_pid" 2>/dev/null || true; _w=0; while [ "${'$'}_w" -lt 20 ] && kill -0 "${'$'}_pid" 2>/dev/null; do sleep 0.2 2>/dev/null || sleep 1; _w=$((_w + 1)); done; if kill -0 "${'$'}_pid" 2>/dev/null; then kill -KILL "${'$'}_pid" 2>/dev/null || true; sleep 0.2 2>/dev/null || sleep 1; fi"""

    /**
     * POSIX snippet exporting `XDG_RUNTIME_DIR` and `DBUS_SESSION_BUS_ADDRESS` (when the user
     * runtime bus socket exists) so `systemctl --user` works reliably in non-interactive shells.
     */
    const val EXPORT_USER_SYSTEMD_ENV_SHELL: String =
        """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"; if [ -z "${'$'}{DBUS_SESSION_BUS_ADDRESS:-}" ] && [ -S "${'$'}XDG_RUNTIME_DIR/bus" ]; then export DBUS_SESSION_BUS_ADDRESS="unix:path=${'$'}XDG_RUNTIME_DIR/bus"; fi"""

    class StagedFilePayload(
        val fileName: String,
        val payloadBytes: ByteArray,
        val modeOctal: String = "600",
    )

    /**
     * Builds a POSIX snippet that collects and stops ALL running daemon PIDs matching [scriptName]
     * and belonging strictly to `${'$'}BASE` (from [pidName], [stateName], and `/proc` / `ps` scan).
     * Never disturbs any other daemon directory or script.
     */
    fun buildStopAllDaemonPidsShell(
        scriptName: String,
        pidName: String,
        stateName: String,
    ): String {
        require(SAFE_STAGED_FILENAME_REGEX.matches(scriptName)) { "Unsafe script name: $scriptName" }
        require(SAFE_STAGED_FILENAME_REGEX.matches(pidName)) { "Unsafe pid filename: $pidName" }
        require(SAFE_STAGED_FILENAME_REGEX.matches(stateName)) { "Unsafe state filename: $stateName" }
        return """_pids=""; """ +
            """if [ -f "${'$'}BASE/$pidName" ]; then _p=$(tr -dc '0-9' < "${'$'}BASE/$pidName" 2>/dev/null || true); [ -n "${'$'}_p" ] && _pids="${'$'}_pids ${'$'}_p"; fi; """ +
            """if [ -f "${'$'}BASE/$stateName" ]; then _p=$(sed -n 's/.*"daemonPid"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "${'$'}BASE/$stateName" 2>/dev/null | head -n 1); [ -n "${'$'}_p" ] && _pids="${'$'}_pids ${'$'}_p"; fi; """ +
            """if [ -d /proc ]; then for _pf in /proc/[0-9]*/cmdline; do [ -r "${'$'}_pf" ] || continue; _p=${'$'}{_pf#/proc/}; _p=${'$'}{_p%/cmdline}; [ "${'$'}_p" = "${'$'}${'$'}" ] && continue; _c=$(tr '\000' ' ' < "${'$'}_pf" 2>/dev/null || true); case "${'$'}_c" in *$scriptName*--daemon*) case "${'$'}_c" in *"${'$'}BASE"*) _pids="${'$'}_pids ${'$'}_p" ;; esac ;; esac; done; """ +
            """elif command -v ps >/dev/null 2>&1; then _ps_p=$(ps -eo pid=,args= 2>/dev/null | awk -v b="${'$'}BASE" 'index(${'$'}0,"$scriptName") && index(${'$'}0,"--daemon") && index(${'$'}0,b) {print ${'$'}1}' || true); [ -n "${'$'}_ps_p" ] && _pids="${'$'}_pids ${'$'}_ps_p"; fi; """ +
            """_seen=" "; for _pid in ${'$'}_pids; do case "${'$'}_seen" in *" ${'$'}_pid "*) continue ;; esac; _seen="${'$'}_seen${'$'}_pid "; if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null && [ "${'$'}_pid" != "${'$'}${'$'}" ]; then _cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); [ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); case "${'$'}_cmd" in *$scriptName*) $STOP_VERIFIED_PID_SHELL ;; esac; fi; done"""
    }

    /**
     * Stages one or more files into `$HOME/[baseDirRel]` (`0700` dir, specified octal mode) over
     * PTY/exec without SFTP via GZIP + 76-col wrapped Base64 single-quoted heredoc, verified by
     * SHA-256 and atomically installed with `fsync` + `os.replace`.
     */
    fun buildStageFilesViaPythonScript(
        baseDirRel: String,
        heredocDelimiter: String,
        tempFilePrefix: String,
        files: List<StagedFilePayload>,
    ): String {
        require(files.isNotEmpty()) { "At least one file is required for remote staging" }
        val lines = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$baseDirRel"""",
            """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE"""",
        )
        val decodePy = """
            import base64,gzip,hashlib,os,sys,tempfile
            dst,exp,mode=sys.argv[1],sys.argv[2],int(sys.argv[3],8)
            raw=gzip.decompress(base64.b64decode(sys.stdin.read().encode("ascii")))
            if hashlib.sha256(raw).hexdigest()!=exp:
             raise SystemExit("sha256 mismatch for "+dst)
            fd,tmp=tempfile.mkstemp(prefix="$tempFilePrefix",dir=os.path.dirname(dst))
            try:
             with os.fdopen(fd,"wb") as f:
              f.write(raw)
              f.flush()
              os.fsync(f.fileno())
             os.chmod(tmp,mode)
             os.replace(tmp,dst)
            except Exception:
             try: os.unlink(tmp)
             except OSError: pass
             raise
        """.trimIndent()

        for (file in files) {
            val cleanName = validateSafeStagedFilename(file.fileName)
            val cleanMode = file.modeOctal.trim()
            require(SAFE_OCTAL_MODE_REGEX.matches(cleanMode)) {
                "Unsafe octal permission mode: $cleanMode"
            }
            val expectedSha256 = sha256Hex(file.payloadBytes)
            val wrappedBase64 = gzipAndWrapBase64(file.payloadBytes)
            lines += """python3 -c '$decodePy' "${'$'}BASE/$cleanName" '$expectedSha256' '$cleanMode' <<'$heredocDelimiter'"""
            lines += wrappedBase64
            lines += heredocDelimiter
        }
        return lines.joinToString("\n")
    }

    fun validateSafeStagedFilename(fileName: String): String {
        val cleanName = fileName.trim()
        require(
            cleanName.isNotEmpty() &&
                cleanName != "." &&
                !cleanName.contains("..") &&
                SAFE_STAGED_FILENAME_REGEX.matches(cleanName),
        ) { "Unsafe staged filename: $cleanName" }
        return cleanName
    }

    fun extractMarkedGzipBase64Text(
        rawOutput: String,
        beginMarker: String,
        endMarker: String,
        maxDecodedBytes: Int = DEFAULT_MAX_REMOTE_DECODED_BYTES,
    ): String? {
        val cleaned = stripAnsi(rawOutput).replace("\r\n", "\n").replace("\r", "\n")
        val startIdx = cleaned.lastIndexOf(beginMarker)
        if (startIdx < 0) return null
        val contentStart = startIdx + beginMarker.length
        val endIdx = cleaned.indexOf(endMarker, contentStart)
        if (endIdx < 0) return null
        val b64 = cleaned.substring(contentStart, endIdx)
            .replace(Regex("""\s+"""), "")
        if (b64.isEmpty()) return null
        return runCatching {
            val compressed = Base64.getDecoder().decode(b64)
            GZIPInputStream(ByteArrayInputStream(compressed)).use { gz ->
                readBoundedStreamUtf8(gz, maxDecodedBytes)
            }
        }.getOrNull()
    }

    fun gzipAndWrapBase64(
        payloadBytes: ByteArray,
        wrapColumns: Int = DEFAULT_BASE64_WRAP_COLUMNS,
    ): String {
        val gzipped = ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { gz ->
                gz.write(payloadBytes)
            }
            baos.toByteArray()
        }
        return Base64.getEncoder()
            .encodeToString(gzipped)
            .chunked(wrapColumns)
            .joinToString("\n")
    }

    fun sha256Hex(payloadBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(payloadBytes)
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun stripAnsi(raw: String): String = ANSI_ESCAPE_REGEX.replace(raw, "")

    fun parseMarkerKeyValues(
        rawOutput: String,
        prefix: String,
        pickLast: Boolean = true,
    ): Map<String, String>? {
        val cleaned = stripAnsi(rawOutput)
        val matchingLines = cleaned
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith(prefix) }
        val line = (if (pickLast) matchingLines.lastOrNull() else matchingLines.firstOrNull())
            ?: return null
        val payload = line.substringAfter(prefix)
        val map = LinkedHashMap<String, String>()
        payload.split('|').forEach { seg ->
            val eqIdx = seg.indexOf('=')
            if (eqIdx > 0) {
                map[seg.substring(0, eqIdx).trim()] = seg.substring(eqIdx + 1).trim()
            }
        }
        return map
    }

    fun readBoundedStreamUtf8(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8_192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("Decoded remote payload exceeds $maxBytes bytes")
            }
            out.write(buf, 0, read)
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }
}
