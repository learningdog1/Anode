package com.nodeseek.app.data.restock.remote

import com.nodeseek.app.domain.restock.remote.RemoteEnvProbeResult
import com.nodeseek.app.domain.restock.remote.RemoteKeepAliveMode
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
 * Generates the zero-dependency Python 3.8+ remote restock daemon (`anode_restockd.py`) and
 * POSIX-compatible shell scripts for environment probing, `systemd`/`crontab` installation,
 * hot config reload, loopback-only FlareSolverr Docker deployment, remote URL probing,
 * remote test push, and complete uninstall + credential wipe.
 *
 * Security invariants:
 * - `anode_restockd.py` uses ONLY Python 3.8+ standard library modules and opens ZERO inbound ports.
 * - Remote directory `~/.anode/restock` is strictly `0700`; config/state/events files are `0600`
 *   written via temp-file + `os.replace`.
 * - Optional FlareSolverr container binds strictly to `127.0.0.1:8191:8191` (never `0.0.0.0:8191`).
 */
object RemoteRestockDaemonScriptBuilder {

    const val CURRENT_SCRIPT_VERSION: Int = 2

    const val REMOTE_BASE_DIR_REL: String = ".anode/restock"
    const val REMOTE_SCRIPT_NAME: String = "anode_restockd.py"
    const val REMOTE_CONFIG_NAME: String = "config.json"
    const val REMOTE_STATE_NAME: String = "state.json"
    const val REMOTE_EVENTS_NAME: String = "events.jsonl"
    const val REMOTE_PID_NAME: String = "daemon.pid"
    const val REMOTE_TEST_CONFIG_NAME: String = ".test_push_config.json"

    const val SYSTEMD_SERVICE_NAME: String = "anode-restock.service"
    const val CRON_WATCHDOG_MARKER: String = "# anode-restock-watchdog"

    const val FLARESOLVERR_CONTAINER_NAME: String = "anode-flaresolverr"
    const val FLARESOLVERR_IMAGE: String = "ghcr.io/flaresolverr/flaresolverr:latest"
    const val FLARESOLVERR_LOOPBACK_BIND: String = "127.0.0.1:8191:8191"
    const val FLARESOLVERR_LOOPBACK_URL: String = "http://127.0.0.1:8191"

    internal const val PROBE_MARKER_PREFIX: String = "__ANODE_RESTOCK_PROBE__|"
    internal const val PULL_STATUS_MARKER_PREFIX: String = "__ANODE_RESTOCK_PULL__|"
    internal const val STATE_B64_BEGIN_MARKER: String = "__ANODE_RESTOCK_STATE_B64_BEGIN__"
    internal const val STATE_B64_END_MARKER: String = "__ANODE_RESTOCK_STATE_B64_END__"
    internal const val EVENTS_B64_BEGIN_MARKER: String = "__ANODE_RESTOCK_EVENTS_B64_BEGIN__"
    internal const val EVENTS_B64_END_MARKER: String = "__ANODE_RESTOCK_EVENTS_B64_END__"
    internal const val PAYLOAD_HEREDOC_DELIMITER: String = "__ANODE_PAYLOAD__"
    internal const val JSON_BEGIN_MARKER: String = "__ANODE_RESTOCK_JSON_BEGIN__"
    internal const val JSON_END_MARKER: String = "__ANODE_RESTOCK_JSON_END__"
    internal const val TEST_PUSH_MARKER_PREFIX: String = "__ANODE_RESTOCK_TEST_PUSH__|"

    private const val MAX_REMOTE_PULL_READ_BYTES: Int = 1024 * 1024
    private const val MAX_REMOTE_DECODED_BYTES: Int = 2 * 1024 * 1024
    private const val BASE64_WRAP_COLUMNS: Int = 76
    private val SAFE_BASE64_REGEX = Regex("""^[A-Za-z0-9+/=_-]+$""")
    private val SAFE_STAGED_FILENAME_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
    private val SAFE_OCTAL_MODE_REGEX = Regex("""^[0-7]{3,4}$""")
    private val ANSI_ESCAPE_REGEX = Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")

    /**
     * Bounded POSIX wait loop after sending `SIGTERM` to a verified `anode_restockd.py` PID
     * (polling `kill -0` up to 20 × 0.2s ≈ 4s), escalating to `SIGKILL` if the process is still
     * alive so subsequent `--watchdog` invocations never race with an exiting daemon.
     */
    private const val STOP_VERIFIED_PID_SHELL: String =
        """kill -TERM "${'$'}_pid" 2>/dev/null || true; _w=0; while [ "${'$'}_w" -lt 20 ] && kill -0 "${'$'}_pid" 2>/dev/null; do sleep 0.2 2>/dev/null || sleep 1; _w=$((_w + 1)); done; if kill -0 "${'$'}_pid" 2>/dev/null; then kill -KILL "${'$'}_pid" 2>/dev/null || true; sleep 0.2 2>/dev/null || sleep 1; fi"""

    /**
     * Descriptor for a file staged atomically into `~/.anode/restock/` over PTY/exec without SFTP.
     */
    class StagedRemoteFile(
        val fileName: String,
        val payloadBytes: ByteArray,
        val modeOctal: String = "600",
    )

    /**
     * Lightweight parsed status returned by [buildPullStatusScript].
     */
    data class RemotePullStatus(
        val daemonRunning: Boolean,
        val keepAliveMode: RemoteKeepAliveMode,
        val localFlareSolverrReachable: Boolean,
        val installedScriptVersion: Int? = null,
    )

    /**
     * Returns the complete Python 3.8+ standard-library-only `anode_restockd.py` source.
     */
    fun buildPythonDaemonScript(): String = PYTHON_DAEMON_TEMPLATE

    /**
     * POSIX sh script that probes Python 3.8+, privilege/sudo, systemd/user-systemd/crontab,
     * Docker engine readiness, RAM capacity, local `127.0.0.1:8191` FlareSolverr reachability,
     * currently installed `anode_restockd.py` version, live daemon status, and active keep-alive mode.
     */
    fun buildEnvironmentProbeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
        buildProbeEmitSnippet(emitFullProbe = true),
    ).joinToString("\n")

    /**
     * POSIX sh status check executed during `pullStateAndEvents`.
     *
     * When [includePayloads] is `false` (Direct SSH + SFTP mode), emits only the lightweight status
     * marker. When [includePayloads] is `true` (Probe Panel WebSocket Terminal or SFTP-less mode),
     * additionally emits GZIP + 76-col Base64 encoded `state.json` and incremental `events.jsonl`
     * (`detectedAtEpochMillis > afterEpochMillis`) between explicit markers in a single round-trip.
     */
    fun buildPullStatusScript(
        includePayloads: Boolean = false,
        afterEpochMillis: Long = 0L,
    ): String {
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
            buildProbeEmitSnippet(emitFullProbe = false),
        )
        if (includePayloads) {
            parts += buildPullPayloadsPythonSnippet(afterEpochMillis)
        }
        return parts.joinToString("\n")
    }

    /**
     * Stages a single file into `~/.anode/restock/` without SFTP using GZIP + 76-column wrapped
     * Base64 fed through a single-quoted heredoc (`<<'__ANODE_PAYLOAD__'`), verified on the remote
     * VPS against its exact SHA-256 hex digest and atomically replaced with [modeOctal] (`0600`).
     */
    fun buildStageFileViaPythonScript(
        fileName: String,
        payloadBytes: ByteArray,
        modeOctal: String = "600",
    ): String = buildStageFilesViaPythonScript(
        listOf(
            StagedRemoteFile(
                fileName = fileName,
                payloadBytes = payloadBytes,
                modeOctal = modeOctal,
            ),
        ),
    )

    /**
     * Stages one or more files into `~/.anode/restock/` (`0700` dir, `0600` staged files) in a
     * single terminal round-trip without SFTP. Never interpolates raw JSON or secrets onto shell
     * command arguments; every payload is GZIP-compressed, wrapped to 76 Base64 columns
     * (`[A-Za-z0-9+/=\n]`), passed via single-quoted heredoc `<<'__ANODE_PAYLOAD__'`, and
     * SHA-256 verified before atomic `os.replace`.
     */
    fun buildStageFilesViaPythonScript(files: List<StagedRemoteFile>): String {
        require(files.isNotEmpty()) { "At least one file is required for remote staging" }
        val lines = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE"""",
        )
        val decodePy = """
            import base64,gzip,hashlib,os,sys,tempfile
            dst,exp,mode=sys.argv[1],sys.argv[2],int(sys.argv[3],8)
            raw=gzip.decompress(base64.b64decode(sys.stdin.read().encode("ascii")))
            if hashlib.sha256(raw).hexdigest()!=exp:
             raise SystemExit("sha256 mismatch for "+dst)
            fd,tmp=tempfile.mkstemp(prefix=".anode_stage_",dir=os.path.dirname(dst))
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
            val cleanName = file.fileName.trim()
            require(
                cleanName.isNotEmpty() &&
                    cleanName != "." &&
                    !cleanName.contains("..") &&
                    SAFE_STAGED_FILENAME_REGEX.matches(cleanName),
            ) { "Unsafe staged filename: $cleanName" }
            val cleanMode = file.modeOctal.trim()
            require(SAFE_OCTAL_MODE_REGEX.matches(cleanMode)) {
                "Unsafe octal permission mode: $cleanMode"
            }
            val expectedSha256 = sha256Hex(file.payloadBytes)
            val wrappedBase64 = gzipAndWrapBase64(file.payloadBytes)
            lines += """python3 -c '$decodePy' "${'$'}BASE/$cleanName" '$expectedSha256' '$cleanMode' <<'$PAYLOAD_HEREDOC_DELIMITER'"""
            lines += wrappedBase64
            lines += PAYLOAD_HEREDOC_DELIMITER
        }
        return lines.joinToString("\n")
    }

    /**
     * Creates `~/.anode/restock` with strict `0700` permissions before SFTP uploads and
     * optionally emits the currently installed script version marker for zero-roundtrip upgrade checks.
     */
    fun buildPrepareDirectoryScript(): String = listOf(
        """mkdir -p "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL" && chmod 700 "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """_sv=""; if [ -f "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" ]; then _sv=$(sed -n 's/^SCRIPT_VERSION = \([0-9][0-9]*\).*/\1/p' "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" 2>/dev/null | head -n 1); fi""",
        """printf '%s\n' "__ANODE_RESTOCK_PREP__|script_ver=${'$'}_sv"""",
    ).joinToString("\n")

    fun parsePrepareScriptVersion(rawOutput: String): Int? {
        val kv = parseMarkerKeyValues(rawOutput, "__ANODE_RESTOCK_PREP__|", pickLast = true) ?: return null
        return kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 }
    }

    /**
     * Atomically promotes staged SFTP `.tmp` files into `~/.anode/restock/` with strict `0700`/`0600`
     * permissions, configures keep-alive supervision (`SYSTEMD_SYSTEM` -> `SYSTEMD_USER` with
     * `loginctl enable-linger` -> `CRON_WATCHDOG` fallback), starts/restarts the daemon, and emits
     * a fresh environment probe marker.
     */
    fun buildInstallAndStartDaemonScript(
        promoteScriptTmp: Boolean,
        promoteConfigTmp: Boolean,
        promoteStateTmp: Boolean,
    ): String {
        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE"""",
        )
        if (promoteScriptTmp) {
            parts += """chmod 700 "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME""""
        }
        if (promoteConfigTmp) {
            parts += """chmod 600 "${'$'}BASE/.$REMOTE_CONFIG_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_CONFIG_NAME.tmp" "${'$'}BASE/$REMOTE_CONFIG_NAME""""
        }
        if (promoteStateTmp) {
            parts += """chmod 600 "${'$'}BASE/.$REMOTE_STATE_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_STATE_NAME.tmp" "${'$'}BASE/$REMOTE_STATE_NAME""""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] && chmod 700 "${'$'}BASE/$REMOTE_SCRIPT_NAME" || { echo "missing $REMOTE_SCRIPT_NAME" >&2; exit 2; }"""
        parts += """[ -f "${'$'}BASE/$REMOTE_CONFIG_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_CONFIG_NAME" || true"""
        parts += """[ -f "${'$'}BASE/$REMOTE_STATE_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_STATE_NAME" || true"""
        parts += """[ -f "${'$'}BASE/$REMOTE_EVENTS_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_EVENTS_NAME" || true"""
        parts += """PY_BIN=$(command -v python3 2>/dev/null || true)"""
        parts += """[ -n "${'$'}PY_BIN" ] || { echo "python3 not found" >&2; exit 3; }"""
        parts += """RUN_USER=$(id -un 2>/dev/null || whoami 2>/dev/null || echo root)"""
        parts += """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1"""
        parts += """SUDO_NP=0; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO_NP=1; fi"""
        parts += """SUDO=""; [ "${'$'}IS_ROOT" -eq 0 ] && [ "${'$'}SUDO_NP" -eq 1 ] && SUDO="sudo -n""""
        parts += """HAS_SYSTEMD=0; if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then HAS_SYSTEMD=1; fi"""
        parts += """HAS_USER_SYSTEMD=0; if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && systemctl --user show-environment >/dev/null 2>&1; then HAS_USER_SYSTEMD=1; fi"""
        parts += """HAS_CRONTAB=0; command -v crontab >/dev/null 2>&1 && HAS_CRONTAB=1"""
        parts += """remove_anode_cron() { if [ "${'$'}HAS_CRONTAB" -eq 1 ]; then _cur=$(crontab -l 2>/dev/null || true); _flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-restock-watchdog' || true); if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; fi; }"""
        parts += """stop_standalone_daemon() { if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null; then _cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); [ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); case "${'$'}_cmd" in *anode_restockd.py*) $STOP_VERIFIED_PID_SHELL ;; esac; fi; fi; }"""
        parts += """INSTALLED_MODE="NONE""""
        // 1. Try SYSTEMD_SYSTEM when root or passwordless sudo + systemd active
        parts += """if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && { [ "${'$'}IS_ROOT" -eq 1 ] || [ "${'$'}SUDO_NP" -eq 1 ]; }; then """ +
            """stop_standalone_daemon; """ +
            """remove_anode_cron; """ +
            """UNIT_TMP="${'$'}BASE/.anode-restock.service.tmp"; """ +
            """cat <<EOF > "${'$'}UNIT_TMP"
[Unit]
Description=Anode Cloud Restock Monitor Daemon
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${'$'}RUN_USER
WorkingDirectory=${'$'}BASE
Environment=HOME=${'$'}HOME
Environment=PYTHONUNBUFFERED=1
ExecStart=${'$'}PY_BIN ${'$'}BASE/$REMOTE_SCRIPT_NAME --dir ${'$'}BASE --daemon
ExecReload=/bin/kill -HUP \${'$'}MAINPID
Restart=always
RestartSec=5
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
EOF
""" +
            """if ${'$'}SUDO cp "${'$'}UNIT_TMP" "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" && rm -f "${'$'}UNIT_TMP" && ${'$'}SUDO systemctl daemon-reload && ${'$'}SUDO systemctl enable "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 && ${'$'}SUDO systemctl restart "$SYSTEMD_SERVICE_NAME"; then """ +
            """INSTALLED_MODE="SYSTEMD_SYSTEM"; """ +
            """else rm -f "${'$'}UNIT_TMP" 2>/dev/null || true; fi; """ +
            """fi"""
        // 2. Try SYSTEMD_USER when non-root without passwordless sudo
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_USER_SYSTEMD" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """remove_anode_cron; """ +
            """mkdir -p "${'$'}HOME/.config/systemd/user"; """ +
            """cat <<EOF > "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME"
[Unit]
Description=Anode Cloud Restock Monitor Daemon (User)
After=network-online.target

[Service]
Type=simple
WorkingDirectory=${'$'}BASE
Environment=PYTHONUNBUFFERED=1
ExecStart=${'$'}PY_BIN ${'$'}BASE/$REMOTE_SCRIPT_NAME --dir ${'$'}BASE --daemon
ExecReload=/bin/kill -HUP \${'$'}MAINPID
Restart=always
RestartSec=5

[Install]
WantedBy=default.target
EOF
""" +
            """command -v loginctl >/dev/null 2>&1 && loginctl enable-linger "${'$'}RUN_USER" >/dev/null 2>&1 || true; """ +
            """if systemctl --user daemon-reload && systemctl --user enable "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 && systemctl --user restart "$SYSTEMD_SERVICE_NAME"; then """ +
            """INSTALLED_MODE="SYSTEMD_USER"; """ +
            """fi; """ +
            """fi"""
        // 3. Fallback to CRON_WATCHDOG (Alpine / LXC / OpenVZ / no systemd)
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_CRONTAB" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """_cur=$(crontab -l 2>/dev/null | grep -v 'anode-restock-watchdog' || true); """ +
            """_line1="@reboot ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """_line2="* * * * * ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """{ [ -n "${'$'}_cur" ] && printf '%s\n' "${'$'}_cur"; printf '%s\n%s\n' "${'$'}_line1" "${'$'}_line2"; } | crontab -; """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """INSTALLED_MODE="CRON_WATCHDOG"; """ +
            """fi"""
        // 4. Last-resort direct detached watchdog start if even crontab is absent
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ]; then """ +
            """stop_standalone_daemon; """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        parts += """sleep 0.4 2>/dev/null || sleep 1"""
        parts += buildProbeEmitSnippet(emitFullProbe = true)
        return parts.joinToString("\n")
    }

    /**
     * Atomically promotes `.config.json.tmp` -> `config.json` (`0600`), optionally promotes a staged
     * `anode_restockd.py` upgrade (triggering a clean restart instead of SIGHUP), and reloads/starts
     * the active daemon.
     */
    fun buildPromoteConfigAndReloadScript(promoteScriptTmp: Boolean = false): String {
        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """chmod 700 "${'$'}BASE" 2>/dev/null || true""",
        )
        if (promoteScriptTmp) {
            parts += """chmod 700 "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME""""
        }
        parts += """chmod 600 "${'$'}BASE/.$REMOTE_CONFIG_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_CONFIG_NAME.tmp" "${'$'}BASE/$REMOTE_CONFIG_NAME""""
        parts += """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1"""
        parts += """SUDO=""; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO="sudo -n"; fi"""
        parts += """RELOADED=0"""
        val systemdAction = if (promoteScriptTmp) {
            "restart"
        } else {
            parts += """NEED_RESTART=0"""
            parts += """if [ -f "${'$'}BASE/$REMOTE_STATE_NAME" ]; then _st_ver=$(sed -n 's/.*"scriptVersion"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "${'$'}BASE/$REMOTE_STATE_NAME" 2>/dev/null | head -n 1); if [ -n "${'$'}_st_ver" ] && [ "${'$'}_st_ver" != "$CURRENT_SCRIPT_VERSION" ]; then NEED_RESTART=1; fi; fi"""
            parts += """SYSTEMD_ACTION="reload"; [ "${'$'}NEED_RESTART" -eq 1 ] && SYSTEMD_ACTION="restart""""
            """"${'$'}SYSTEMD_ACTION""""
        }
        parts += """if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ] && [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """if systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then """ +
            """(${'$'}SUDO systemctl $systemdAction "$SYSTEMD_SERVICE_NAME" 2>/dev/null || ${'$'}SUDO systemctl restart "$SYSTEMD_SERVICE_NAME" 2>/dev/null) && RELOADED=1 || true; """ +
            """else """ +
            """${'$'}SUDO systemctl restart "$SYSTEMD_SERVICE_NAME" 2>/dev/null && RELOADED=1 || true; """ +
            """fi; """ +
            """fi"""
        parts += """if [ "${'$'}RELOADED" -eq 0 ] && command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """if systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then """ +
            """(systemctl --user $systemdAction "$SYSTEMD_SERVICE_NAME" 2>/dev/null || systemctl --user restart "$SYSTEMD_SERVICE_NAME" 2>/dev/null) && RELOADED=1 || true; """ +
            """else """ +
            """systemctl --user restart "$SYSTEMD_SERVICE_NAME" 2>/dev/null && RELOADED=1 || true; """ +
            """fi; """ +
            """fi"""
        val nonSystemdPidAction = if (promoteScriptTmp) {
            STOP_VERIFIED_PID_SHELL
        } else {
            """if [ "${'$'}NEED_RESTART" -eq 1 ]; then $STOP_VERIFIED_PID_SHELL; else kill -HUP "${'$'}_pid" 2>/dev/null && RELOADED=1 || true; fi"""
        }
        parts += """if [ "${'$'}RELOADED" -eq 0 ] && [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then """ +
            """_pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); """ +
            """if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null; then """ +
            """_cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); """ +
            """[ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); """ +
            """case "${'$'}_cmd" in *anode_restockd.py*) $nonSystemdPidAction ;; esac; """ +
            """fi; """ +
            """fi"""
        parts += """if [ "${'$'}RELOADED" -eq 0 ] && [ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] && command -v python3 >/dev/null 2>&1; then """ +
            """python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        return parts.joinToString("\n")
    }

    /**
     * Deploys FlareSolverr via Docker bound STRICTLY to loopback (`127.0.0.1:8191:8191`) —
     * NEVER exposing `0.0.0.0:8191` to the public internet.
     */
    fun buildDeployLoopbackFlareSolverrScript(): String = listOf(
        """set -e""",
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1""",
        """SUDO=""; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO="sudo -n"; fi""",
        """command -v docker >/dev/null 2>&1 || { echo "未检测到 Docker，请先在 VPS 上安装 Docker" >&2; exit 10; }""",
        """DOCKER_CMD="docker"""",
        """if ! docker info >/dev/null 2>&1; then """ +
            """if [ -n "${'$'}SUDO" ] && ${'$'}SUDO docker info >/dev/null 2>&1; then DOCKER_CMD="${'$'}SUDO docker"; """ +
            """else echo "Docker 守护进程未运行或当前用户无权访问 Docker Socket" >&2; exit 11; fi; """ +
            """fi""",
        """${'$'}DOCKER_CMD rm -f $FLARESOLVERR_CONTAINER_NAME >/dev/null 2>&1 || true""",
        """${'$'}DOCKER_CMD run -d --restart unless-stopped --name $FLARESOLVERR_CONTAINER_NAME -p $FLARESOLVERR_LOOPBACK_BIND $FLARESOLVERR_IMAGE""",
        """READY=0; _i=0; while [ "${'$'}_i" -lt 20 ]; do """ +
            """if command -v python3 >/dev/null 2>&1 && python3 -c 'import urllib.request; r=urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8191/v1", data=b"{\"cmd\":\"sessions.list\"}", headers={"Content-Type":"application/json"}), timeout=2); raise SystemExit(0 if r.status==200 else 1)' >/dev/null 2>&1; then READY=1; break; fi; """ +
            """if command -v curl >/dev/null 2>&1 && curl -fsS -m 2 -H "Content-Type: application/json" -d '{"cmd":"sessions.list"}' http://127.0.0.1:8191/v1 >/dev/null 2>&1; then READY=1; break; fi; """ +
            """sleep 1; _i=$((_i + 1)); done""",
        """[ "${'$'}READY" -eq 1 ] || echo "WARN: FlareSolverr 容器已启动，但 20s 内尚未就绪（首次启动 Chromium 可能需要更长时间）"""",
    ).joinToString("\n")

    /**
     * Runs `anode_restockd.py --probe-url <base64Payload>` wrapped in deterministic JSON markers,
     * optionally atomically promoting a staged script temp file (`0600`) first with an `EXIT`
     * cleanup trap so orphaned temp files never linger or collide across concurrent callers.
     */
    fun buildProbeUrlCommand(
        base64Payload: String,
        promoteScriptTmp: Boolean = false,
        stagedScriptTmpName: String = ".$REMOTE_SCRIPT_NAME.tmp",
    ): String {
        val clean = base64Payload.trim()
        require(clean.isNotEmpty() && SAFE_BASE64_REGEX.matches(clean)) {
            "Invalid base64 probe payload"
        }
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        )
        if (promoteScriptTmp) {
            val cleanTmpName = stagedScriptTmpName.trim()
            require(
                cleanTmpName.isNotEmpty() &&
                    cleanTmpName != "." &&
                    !cleanTmpName.contains("..") &&
                    SAFE_STAGED_FILENAME_REGEX.matches(cleanTmpName),
            ) { "Unsafe staged script temp filename: $cleanTmpName" }
            parts += """trap 'rm -f "${'$'}BASE/$cleanTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""
            parts += """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE""""
            parts += """[ -f "${'$'}BASE/$cleanTmpName" ] && chmod 600 "${'$'}BASE/$cleanTmpName" && mv -f "${'$'}BASE/$cleanTmpName" "${'$'}BASE/$REMOTE_SCRIPT_NAME" || exit 5"""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "远端守护脚本尚未部署，请先完成云端部署" >&2; exit 4; }"""
        parts += """printf '%s%s\n' '__ANODE_RESTOCK_' 'JSON_BEGIN__'"""
        parts += """python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --probe-url '$clean'"""
        parts += """_rc=${'$'}?"""
        parts += """printf '\n%s%s\n' '__ANODE_RESTOCK_' 'JSON_END__'"""
        parts += """exit "${'$'}_rc""""
        return parts.joinToString("\n")
    }

    /**
     * Promotes optional staged script + temporary test push config, invokes `--test-push`,
     * and ALWAYS deletes the temporary test config afterwards so credentials never linger.
     */
    fun buildTestPushCommand(
        promoteScriptTmp: Boolean,
        useTempConfig: Boolean = true,
    ): String {
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        )
        if (useTempConfig) {
            parts += """trap 'rm -f "${'$'}BASE/$REMOTE_TEST_CONFIG_NAME" 2>/dev/null || true' EXIT HUP INT TERM"""
        }
        parts += """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE""""
        if (promoteScriptTmp) {
            parts += """if [ -f "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" ]; then chmod 700 "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME"; fi"""
        }
        val cfgPath = if (useTempConfig) {
            parts += """chmod 600 "${'$'}BASE/$REMOTE_TEST_CONFIG_NAME" 2>/dev/null || true"""
            """${'$'}BASE/$REMOTE_TEST_CONFIG_NAME"""
        } else {
            """${'$'}BASE/$REMOTE_CONFIG_NAME"""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "远端守护脚本不存在" >&2; exit 4; }"""
        parts += """_out=$(python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --config "$cfgPath" --test-push 2>&1); _rc=${'$'}?"""
        if (useTempConfig) {
            parts += """rm -f "${'$'}BASE/$REMOTE_TEST_CONFIG_NAME" 2>/dev/null || true"""
        }
        parts += """_clean=$(printf '%s' "${'$'}_out" | tr '\r\n|' '   ')"""
        parts += """printf '%s\n' "${TEST_PUSH_MARKER_PREFIX}ok=$([ "${'$'}_rc" -eq 0 ] && echo 1 || echo 0)|detail=${'$'}_clean""""
        parts += """exit "${'$'}_rc""""
        return parts.joinToString("\n")
    }

    /**
     * Completely stops and uninstalls systemd system/user services, strips Anode's crontab
     * watchdog entries without disturbing any user cron jobs, terminates any verified
     * `anode_restockd.py` process, and wipes `~/.anode/restock` (`rm -rf`).
     */
    fun buildUninstallAndWipeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
        """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1""",
        """SUDO=""; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO="sudo -n"; fi""",
        // 1. Remove systemd system unit
        """if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """${'$'}SUDO systemctl disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; """ +
            """${'$'}SUDO rm -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; """ +
            """${'$'}SUDO systemctl daemon-reload >/dev/null 2>&1 || true; """ +
            """fi""",
        // 2. Remove systemd user unit
        """if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """systemctl --user disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; """ +
            """rm -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; """ +
            """systemctl --user daemon-reload >/dev/null 2>&1 || true; """ +
            """fi""",
        // 3. Strip only Anode's crontab entries
        """if command -v crontab >/dev/null 2>&1; then """ +
            """_cur=$(crontab -l 2>/dev/null || true); """ +
            """if printf '%s\n' "${'$'}_cur" | grep -q 'anode-restock-watchdog'; then """ +
            """_flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-restock-watchdog' || true); """ +
            """if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; """ +
            """fi; """ +
            """fi""",
        // 4. Stop verified PID strictly matching anode_restockd.py
        """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then """ +
            """_pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); """ +
            """if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null; then """ +
            """_cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); """ +
            """[ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); """ +
            """case "${'$'}_cmd" in *anode_restockd.py*) $STOP_VERIFIED_PID_SHELL ;; esac; """ +
            """fi; """ +
            """fi""",
        // 5. Wipe all remote files & credentials
        """rm -rf "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """rmdir "${'$'}HOME/.anode" 2>/dev/null || true""",
    ).joinToString("\n")

    /**
     * Parses [PROBE_MARKER_PREFIX] emitted by [buildEnvironmentProbeScript] or
     * [buildInstallAndStartDaemonScript].
     */
    fun parseEnvironmentProbeOutput(rawOutput: String): RemoteEnvProbeResult? {
        val kv = parseMarkerKeyValues(rawOutput, PROBE_MARKER_PREFIX, pickLast = true) ?: return null
        return RemoteEnvProbeResult(
            python3Available = kv["py_ok"] == "1",
            pythonVersion = kv["py_ver"].orEmpty().trim(),
            isRoot = kv["is_root"] == "1",
            hasSudoNoPasswd = kv["sudo_np"] == "1",
            hasSystemd = kv["systemd"] == "1",
            hasUserSystemd = kv["user_systemd"] == "1",
            hasCrontab = kv["crontab"] == "1",
            hasDocker = kv["docker"] == "1",
            dockerDaemonReady = kv["docker_ready"] == "1",
            totalMemoryMb = kv["mem_total"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            availableMemoryMb = kv["mem_avail"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            localFlareSolverrReachable = kv["fs_local"] == "1",
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
            isDaemonRunning = kv["running"] == "1",
            keepAliveMode = parseKeepAliveMode(kv["keep_alive"]),
        )
    }

    /**
     * Parses [PULL_STATUS_MARKER_PREFIX] emitted by [buildPullStatusScript].
     */
    fun parsePullStatusOutput(rawOutput: String): RemotePullStatus? {
        val kv = parseMarkerKeyValues(rawOutput, PULL_STATUS_MARKER_PREFIX, pickLast = true) ?: return null
        return RemotePullStatus(
            daemonRunning = kv["running"] == "1",
            keepAliveMode = parseKeepAliveMode(kv["keep_alive"]),
            localFlareSolverrReachable = kv["fs_local"] == "1",
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
        )
    }

    /**
     * Extracts the JSON body wrapped between [JSON_BEGIN_MARKER] and [JSON_END_MARKER].
     */
    fun extractMarkedJsonPayload(rawOutput: String): String? {
        val cleaned = stripAnsi(rawOutput).replace("\r\n", "\n").replace("\r", "\n")
        val startIdx = cleaned.lastIndexOf(JSON_BEGIN_MARKER)
        if (startIdx < 0) return null
        val contentStart = startIdx + JSON_BEGIN_MARKER.length
        val endIdx = cleaned.indexOf(JSON_END_MARKER, contentStart)
        if (endIdx < 0) return null
        return cleaned.substring(contentStart, endIdx).trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Extracts and decompresses a GZIP + Base64 UTF-8 payload wrapped between [beginMarker] and
     * [endMarker] (emitted by [buildPullStatusScript] with `includePayloads = true`).
     */
    fun extractMarkedGzipBase64Text(
        rawOutput: String,
        beginMarker: String,
        endMarker: String,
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
                readBoundedStreamUtf8(gz, MAX_REMOTE_DECODED_BYTES)
            }
        }.getOrNull()
    }

    internal fun gzipAndWrapBase64(payloadBytes: ByteArray): String {
        val gzipped = ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { gz ->
                gz.write(payloadBytes)
            }
            baos.toByteArray()
        }
        return Base64.getEncoder()
            .encodeToString(gzipped)
            .chunked(BASE64_WRAP_COLUMNS)
            .joinToString("\n")
    }

    internal fun sha256Hex(payloadBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(payloadBytes)
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }

    private fun readBoundedStreamUtf8(input: InputStream, maxBytes: Int): String {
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

    /**
     * Parses [TEST_PUSH_MARKER_PREFIX] emitted by [buildTestPushCommand].
     */
    fun parseTestPushOutput(rawOutput: String): Pair<Boolean, String>? {
        val kv = parseMarkerKeyValues(rawOutput, TEST_PUSH_MARKER_PREFIX, pickLast = true) ?: return null
        return (kv["ok"] == "1") to kv["detail"].orEmpty()
    }

    internal fun stripAnsi(raw: String): String = ANSI_ESCAPE_REGEX.replace(raw, "")

    private fun parseKeepAliveMode(raw: String?): RemoteKeepAliveMode =
        when (raw?.trim()?.uppercase()) {
            "SYSTEMD_SYSTEM" -> RemoteKeepAliveMode.SYSTEMD_SYSTEM
            "SYSTEMD_USER" -> RemoteKeepAliveMode.SYSTEMD_USER
            "CRON_WATCHDOG" -> RemoteKeepAliveMode.CRON_WATCHDOG
            else -> RemoteKeepAliveMode.NONE
        }

    private fun parseMarkerKeyValues(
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

    private fun buildProbeEmitSnippet(emitFullProbe: Boolean): String {
        val lines = mutableListOf(
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """SCRIPT_VER=""""",
            """if [ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ]; then SCRIPT_VER=$(sed -n 's/^SCRIPT_VERSION = \([0-9][0-9]*\).*/\1/p' "${'$'}BASE/$REMOTE_SCRIPT_NAME" 2>/dev/null | head -n 1); fi""",
            """FS_LOCAL=0""",
            """if command -v python3 >/dev/null 2>&1; then python3 -c 'import urllib.request; r=urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:8191/v1", data=b"{\"cmd\":\"sessions.list\"}", headers={"Content-Type":"application/json"}), timeout=2); raise SystemExit(0 if r.status==200 else 1)' >/dev/null 2>&1 && FS_LOCAL=1 || true; """ +
                """elif command -v curl >/dev/null 2>&1; then curl -fsS -m 2 -H "Content-Type: application/json" -d '{"cmd":"sessions.list"}' http://127.0.0.1:8191/v1 >/dev/null 2>&1 && FS_LOCAL=1 || true; fi""",
            """KEEP_ALIVE="NONE"; RUNNING=0""",
            """if [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ]; then KEEP_ALIVE="SYSTEMD_SYSTEM"; if command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then RUNNING=1; fi; """ +
                """elif [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then KEEP_ALIVE="SYSTEMD_USER"; if command -v systemctl >/dev/null 2>&1 && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then RUNNING=1; fi; """ +
                """elif command -v crontab >/dev/null 2>&1 && crontab -l 2>/dev/null | grep -q 'anode-restock-watchdog'; then KEEP_ALIVE="CRON_WATCHDOG"; fi""",
            """if [ "${'$'}RUNNING" -eq 0 ] && [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then """ +
                """_pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); """ +
                """if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_pid" 2>/dev/null; then """ +
                """_cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); """ +
                """[ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); """ +
                """case "${'$'}_cmd" in *anode_restockd.py*) RUNNING=1 ;; esac; """ +
                """fi; """ +
                """fi""",
        )
        if (!emitFullProbe) {
            lines += """printf '%s\n' "${PULL_STATUS_MARKER_PREFIX}running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE|fs_local=${'$'}FS_LOCAL|script_ver=${'$'}SCRIPT_VER""""
            return lines.joinToString("\n")
        }
        lines += listOf(
            """PY_OK=0; PY_VER=""""",
            """if command -v python3 >/dev/null 2>&1; then """ +
                """PY_VER=$(python3 -c 'import sys; print("%d.%d.%d" % sys.version_info[:3])' 2>/dev/null || true); """ +
                """python3 -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1 && PY_OK=1 || true; """ +
                """fi""",
            """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1""",
            """SUDO_NP=0; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO_NP=1; fi""",
            """SUDO=""; [ "${'$'}IS_ROOT" -eq 0 ] && [ "${'$'}SUDO_NP" -eq 1 ] && SUDO="sudo -n"""",
            """HAS_SYSTEMD=0; if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then HAS_SYSTEMD=1; fi""",
            """HAS_USER_SYSTEMD=0; if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && systemctl --user show-environment >/dev/null 2>&1; then HAS_USER_SYSTEMD=1; fi""",
            """HAS_CRONTAB=0; command -v crontab >/dev/null 2>&1 && HAS_CRONTAB=1""",
            """HAS_DOCKER=0; DOCKER_READY=0; if command -v docker >/dev/null 2>&1; then HAS_DOCKER=1; if docker info >/dev/null 2>&1 || { [ -n "${'$'}SUDO" ] && ${'$'}SUDO docker info >/dev/null 2>&1; }; then DOCKER_READY=1; fi; fi""",
            """MEM_TOTAL=0; MEM_AVAIL=0; if [ -r /proc/meminfo ]; then """ +
                """MEM_TOTAL=$(awk '/^MemTotal:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); """ +
                """MEM_AVAIL=$(awk '/^MemAvailable:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); """ +
                """if [ -z "${'$'}MEM_AVAIL" ] || [ "${'$'}MEM_AVAIL" = "0" ]; then MEM_AVAIL=$(awk '/^MemFree:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); fi; """ +
                """fi""",
            """printf '%s\n' "${PROBE_MARKER_PREFIX}py_ok=${'$'}PY_OK|py_ver=${'$'}PY_VER|is_root=${'$'}IS_ROOT|sudo_np=${'$'}SUDO_NP|systemd=${'$'}HAS_SYSTEMD|user_systemd=${'$'}HAS_USER_SYSTEMD|crontab=${'$'}HAS_CRONTAB|docker=${'$'}HAS_DOCKER|docker_ready=${'$'}DOCKER_READY|mem_total=${'$'}MEM_TOTAL|mem_avail=${'$'}MEM_AVAIL|fs_local=${'$'}FS_LOCAL|script_ver=${'$'}SCRIPT_VER|running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE"""",
        )
        return lines.joinToString("\n")
    }

    private fun buildPullPayloadsPythonSnippet(afterEpochMillis: Long): String {
        val py = """
            import base64,gzip,json,os,sys
            base=sys.argv[1]
            after_ms=int(sys.argv[2])
            max_b=$MAX_REMOTE_PULL_READ_BYTES
            def emit(tag,data):
             if not data: return
             b=base64.b64encode(gzip.compress(data)).decode("ascii")
             print("__ANODE_RESTOCK_"+tag+"_B64_BEGIN__")
             for i in range(0,len(b),76):
              print(b[i:i+76])
             print("__ANODE_RESTOCK_"+tag+"_B64_END__")
            sp=os.path.join(base,"$REMOTE_STATE_NAME")
            if os.path.isfile(sp):
             try:
              with open(sp,"rb") as f:
               emit("STATE",f.read(max_b))
             except OSError:
              pass
            ep=os.path.join(base,"$REMOTE_EVENTS_NAME")
            if os.path.isfile(ep):
             try:
              with open(ep,"rb") as f:
               f.seek(0,os.SEEK_END)
               sz=f.tell()
               if sz>max_b: f.seek(sz-max_b)
               else: f.seek(0)
               raw=f.read(max_b).decode("utf-8","replace")
              kept=[]
              for ln in raw.splitlines():
               s=ln.strip()
               if not s: continue
               try:
                obj=json.loads(s)
                if isinstance(obj,dict) and int(obj.get("detectedAtEpochMillis") or 0)>after_ms:
                 kept.append(s)
               except Exception:
                continue
              if kept:
               emit("EVENTS",("\n".join(kept)).encode("utf-8"))
             except OSError:
              pass
        """.trimIndent()
        return """if command -v python3 >/dev/null 2>&1; then python3 -c '$py' "${'$'}BASE" '$afterEpochMillis' || true; fi"""
    }

    private val PYTHON_DAEMON_TEMPLATE: String = """#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# Anode Cloud-Hosted VPS Restock Monitor Daemon (Zero External Dependencies, Python 3.8+)
SCRIPT_VERSION = $CURRENT_SCRIPT_VERSION

import argparse
import base64
import datetime
import errno
import fcntl
import gzip
import hashlib
import hmac
import html.parser
import json
import os
import random
import re
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

MAX_BODY_BYTES = 1500000
MAX_FLARESOLVERR_BYTES = 2500000
MAX_EVENTS_HISTORY = 300
MIN_POLL_INTERVAL_SECONDS = 30
MAX_BACKOFF_INTERVAL_SECONDS = 1800
CF_HOST_CACHE_TTL_MILLIS = 6 * 60 * 60 * 1000
DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
)

PANEL_DISPLAY_NAMES = {
    "WHMCS": "WHMCS",
    "SOLUSVM": "SolusVM",
    "HOSTBILL": "HostBill",
    "VIRTFUSION": "VirtFusion",
    "GENERIC": "通用商城",
}

VOID_HTML_TAGS = {
    "area", "base", "br", "col", "embed", "hr", "img",
    "input", "link", "meta", "param", "source", "track", "wbr",
}
SKIP_TEXT_TAGS = {"script", "style", "noscript", "template", "svg"}
TRAILING_PUNCTUATION = set(".,;:!?)]}\"'，。；")
SPA_MAX_VISIBLE_TEXT_CHARS = 120
SPA_DYNAMIC_SHELL_SIGNAL = "前端动态渲染页面 (SPA)，静态 HTML 未包含库存信息，可配置自定义关键词或监控直出页面"
SPA_ROOT_IDS = {"app", "root", "__nuxt", "__next", "q-app", "svelte", "app-root"}

HTML_TITLE_RE = re.compile(r"<title\b[^>]*>(.*?)</title>", re.IGNORECASE | re.DOTALL)
HTML_BODY_RE = re.compile(r"<body\b[^>]*>(.*?)</body>", re.IGNORECASE | re.DOTALL)
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
NON_VISIBLE_BLOCK_RE = re.compile(
    r"<(script|style|noscript|template|svg)\b[^>]*>.*?</\1>",
    re.IGNORECASE | re.DOTALL,
)
HTML_TAG_RE = re.compile(r"<[^>]+>")
PASSIVE_CF_JSD_RE = re.compile(
    r"cdn-cgi/challenge-platform/(?:h/[a-z0-9_-]+/)?scripts/jsd(?:/[^\s\"'<>]*)?",
    re.IGNORECASE,
)
SPA_ROOT_ATTR_RE = re.compile(
    r"\bid\s*=\s*[\"'](?:app|root|__nuxt|__next|q-app|svelte|app-root)[\"']",
    re.IGNORECASE,
)

CUSTOM_KEYWORD_SPLIT_RE = re.compile(r"[,，;；\n\r]+")
PRICE_RE = re.compile(
    r"(?:([\$€£¥￥])\s*(\d{1,5}(?:\.\d{1,2})?)(?:\s*(USD|EUR|GBP|CNY|RMB|HKD|JPY|CAD|AUD))?"
    r"|(\d{1,5}(?:\.\d{1,2})?)\s*(USD|EUR|GBP|CNY|RMB|HKD|JPY|CAD|AUD))"
    r"(?:\s*(?:/|per\s+)?(annually|annual|yearly|year|yr|monthly|month|mo|quarterly|quarter|"
    r"semi-annually|biennially|triennially|年|月|季|半年))?",
    re.IGNORECASE,
)
LOGIN_URL_PATH_RE = re.compile(
    r"/(?:login|dologin\.php|signin|sign-in|auth/login|user/login)(?:[/?#]|${'$'})",
    re.IGNORECASE,
)
LOGIN_HEADING_RE = re.compile(
    r"\b(?:sign\s+in|log\s*in|client\s+login|member\s+login|authentication\s+required)\b|"
    r"会员登录|用户登录|账号登录|请先登录",
    re.IGNORECASE,
)
MAINTENANCE_RE = re.compile(
    r"\b(?:site\s+maintenance|under\s+maintenance|scheduled\s+maintenance|down\s+for\s+maintenance)\b|"
    r"系统维护中|站点维护中|正在维护",
    re.IGNORECASE,
)
DISCONTINUED_PRODUCT_RE = re.compile(
    r"\b(?:product\s+(?:is\s+)?(?:discontinued|unavailable|no\s+longer\s+available))\b|"
    r"商品已下架|产品已下架|已停售",
    re.IGNORECASE,
)
SOFT_NOT_FOUND_RE = re.compile(
    r"\b(?:404\s+not\s+found|page\s+not\s+found|product\s+not\s+found|invalid\s+product|"
    r"product\s+does\s+not\s+exist|we\s+couldn['’]t\s+find)\b|商品不存在|产品不存在|页面不存在",
    re.IGNORECASE,
)
WHMCS_PID_QUERY_RE = re.compile(r"[?&]pid=\d+", re.IGNORECASE)
EMPTY_CART_RE = re.compile(
    r"your\s+shopping\s+cart\s+is\s+empty|shopping\s+cart\s+is\s+empty|购物车为空|购物车是空的",
    re.IGNORECASE,
)

STOCK_COUNT_EN_RE = re.compile(
    r"(?<![/\d.])\b(\d+)\s*(?:available|in\s+stock|left\s+in\s+stock|units?\s+available)\b"
    r"(?!\s*(?:support|hours?|days?|months?|years?|ips?|ipv[46]|snapshots?|backups?|locations?|"
    r"regions?|zones?|gb|tb|mb|gbps|mbps|cores?|vcpu))",
    re.IGNORECASE,
)
STOCK_COUNT_LABEL_RE = re.compile(
    r"(?:available|stock|qty|quantity)\s*[:：]\s*(\d+)\b",
    re.IGNORECASE,
)
STOCK_COUNT_CN_PREFIX_RE = re.compile(
    r"(?:可用库存|剩余库存|库存|可售)\s*[:：]?\s*(\d+)"
    r"(?!\s*(?:天|日|小时|时|分|分钟|秒|周|月|年|元|块|刀|美元|美金|港币|港元|欧元|英镑|日元|"
    r"CNY|USD|EUR|GBP|GB|TB|MB|KB|GiB|TiB|MiB|G|M|T|%|次|张|折))\s*(?:台|件|个|份|席|名额)?",
    re.IGNORECASE,
)
STOCK_COUNT_CN_REMAINING_RE = re.compile(
    r"(?:剩余|仅剩)\s*[:：]?\s*(\d+)\s*(?:台|件|份|席|名额)(?!\s*(?:天|日|小时|元|GB|TB|MB|%|次|张))"
)
REMAINING_BAD_PREFIXES = (
    "余额", "优惠券", "折扣券", "代金券", "活动", "倒计时", "流量", "带宽", "时间", "天数", "免费备份",
)
STOCK_COUNT_CN_AVAIL_RE = re.compile(
    r"(?<![.\d%/])(\d+)\s*(?:台|件|个|份|席|名额)?\s*(?:可用|可售)"
    r"(?!\s*(?:区|区域|地区|ip|ipv4|ipv6|快照|备份|节点|机房|端口|内存|硬盘|带宽|流量|线|线路|地址|核心|cpu|gb|tb|mb))",
    re.IGNORECASE,
)

OUT_OF_STOCK_KEYWORDS = [
    "out of stock",
    "currently out of stock",
    "sold out",
    "0 available",
    "0 in stock",
    "no stock",
    "no nodes available",
    "currently unavailable",
    "temporarily unavailable",
    "out-of-stock",
    "sold-out",
    "notify me when available",
    "暂时缺货",
    "已售罄",
    "已售完",
    "已抢光",
    "已抢完",
    "库存不足",
    "库存为0",
    "库存为 0",
    "暂不可购买",
    "缺货",
    "售罄",
    "无货",
    "补货中",
    "到货通知",
]

NEGATED_OOS_PHRASES = [
    "不缺货",
    "非缺货",
    "无缺货",
    "never out of stock",
    "not out of stock",
]

IN_STOCK_KEYWORDS = [
    "in stock",
    "available now",
    "instant deployment",
    "现货",
    "有货",
    "库存充足",
]

PURCHASE_CTA_PHRASES = [
    "order now",
    "buy now",
    "add to cart",
    "configure",
    "checkout",
    "deploy now",
    "deploy server",
    "create server",
    "purchase",
    "立即购买",
    "立即订购",
    "立即抢购",
    "加入购物车",
    "立即下单",
    "去结账",
    "立即开通",
    "配置产品",
    "继续下单",
]

OOS_BUTTON_PHRASES = [
    "out of stock",
    "sold out",
    "unavailable",
    "缺货",
    "售罄",
    "无货",
    "已抢光",
    "已售完",
]

IGNORED_BUTTON_PHRASES = [
    "continue shopping",
    "back to store",
    "view cart",
    "继续购物",
    "返回商店",
    "登录",
    "sign in",
    "login",
    "register",
]

GENERIC_HEADINGS = {
    "shopping cart",
    "cart",
    "configure",
    "checkout",
    "out of stock",
    "client area",
    "order",
    "store",
    "购物车",
    "配置产品",
    "结账",
    "缺货",
    "产品列表",
}

TITLE_NOISE_SUFFIXES = [
    re.compile(r"\s*[-|·—]\s*Shopping Cart.*${'$'}", re.IGNORECASE),
    re.compile(r"\s*[-|·—]\s*Client Area.*${'$'}", re.IGNORECASE),
    re.compile(r"\s*[-|·—]\s*WHMCS.*${'$'}", re.IGNORECASE),
    re.compile(r"\s*[-|·—]\s*购物车.*${'$'}"),
    re.compile(r"^Shopping Cart\s*[-|·—]\s*", re.IGNORECASE),
]

RESERVED_WEBHOOK_HEADERS = {"content-type", "content-length", "host"}


def now_millis() -> int:
    return int(time.time() * 1000)


def ensure_base_dir(base_dir: str) -> str:
    expanded = os.path.abspath(os.path.expanduser(base_dir))
    parent = os.path.dirname(expanded)
    if parent and not os.path.exists(parent):
        os.makedirs(parent, mode=0o700, exist_ok=True)
    os.makedirs(expanded, mode=0o700, exist_ok=True)
    try:
        os.chmod(expanded, 0o700)
    except OSError:
        pass
    return expanded


def atomic_write_text(path: str, content: str, mode: int = 0o600) -> None:
    directory = os.path.dirname(os.path.abspath(path))
    os.makedirs(directory, mode=0o700, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".tmp_", dir=directory)
    try:
        os.chmod(tmp_path, mode)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(content)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_path, path)
        try:
            os.chmod(path, mode)
        except OSError:
            pass
    except Exception:
        try:
            if os.path.exists(tmp_path):
                os.unlink(tmp_path)
        except OSError:
            pass
        raise


def append_event_atomic(events_path: str, event_obj: Dict[str, Any]) -> None:
    lines: List[str] = []
    if os.path.isfile(events_path):
        try:
            with open(events_path, "r", encoding="utf-8") as fh:
                lines = [ln.strip() for ln in fh if ln.strip()]
        except OSError:
            lines = []
    lines.append(json.dumps(event_obj, ensure_ascii=False, separators=(",", ":")))
    if len(lines) > MAX_EVENTS_HISTORY:
        lines = lines[-MAX_EVENTS_HISTORY:]
    atomic_write_text(events_path, "\n".join(lines) + "\n", mode=0o600)


def load_json_file(path: str) -> Optional[Dict[str, Any]]:
    if not os.path.isfile(path):
        return None
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def log_line(base_dir: str, message: str) -> None:
    ts = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    line = "[%s] %s\n" % (ts, message)
    log_path = os.path.join(base_dir, "daemon.log")
    try:
        if os.path.isfile(log_path) and os.path.getsize(log_path) > 2 * 1024 * 1024:
            rotated = os.path.join(base_dir, "daemon.log.1")
            try:
                os.replace(log_path, rotated)
            except OSError:
                pass
        with open(log_path, "a", encoding="utf-8") as fh:
            fh.write(line)
        try:
            os.chmod(log_path, 0o600)
        except OSError:
            pass
    except OSError:
        pass


def clean_raw_url(raw: str) -> str:
    s = (raw or "").strip()
    while s and s[-1] in TRAILING_PUNCTUATION:
        if s[-1] == ")" and s.count("(") >= s.count(")"):
            break
        s = s[:-1]
    return s.strip()


def ensure_http_scheme(url: str) -> str:
    low = url.lower()
    if low.startswith("http://") or low.startswith("https://"):
        return url
    if url.startswith("//"):
        return "https:" + url
    if low.startswith("/jump?"):
        return "https://www.nodeseek.com" + url
    if "." in url and " " not in url:
        return "https://" + url
    return url


def unwrap_nodeseek_jump_url(raw_url: str) -> str:
    trimmed = (raw_url or "").strip()
    if "/jump?" not in trimmed.lower():
        return trimmed
    idx = trimmed.find("?")
    if idx < 0:
        return trimmed
    query_part = trimmed[idx + 1:]
    for param in query_part.split("&"):
        eq = param.find("=")
        if eq <= 0:
            continue
        key = param[:eq]
        if key.lower() == "to":
            decoded = urllib.parse.unquote_plus(param[eq + 1:]).strip()
            low = decoded.lower()
            if low.startswith("https://") or low.startswith("http://"):
                return decoded
    return trimmed


def resolve_order_url(raw_url: str) -> str:
    cleaned = clean_raw_url(raw_url)
    if not cleaned:
        return ""
    with_scheme = ensure_http_scheme(cleaned)
    unwrapped = unwrap_nodeseek_jump_url(with_scheme).strip()
    if unwrapped != with_scheme and "/jump?" in unwrapped.lower():
        unwrapped = unwrap_nodeseek_jump_url(unwrapped).strip()
    return clean_raw_url(unwrapped)


def infer_panel_type_from_url(url: str) -> str:
    lower = resolve_order_url(url).lower()
    if (
        "cart.php" in lower
        or "aff.php" in lower
        or "clientarea.php" in lower
        or "rp=/store" in lower
        or "a=confproduct" in lower
        or "whmcs" in lower
        or ("order.php" in lower and "pid=" in lower)
    ):
        return "WHMCS"
    if "cmd=cart" in lower or "index.php?/cart" in lower or "hostbill" in lower:
        return "HOSTBILL"
    if "virtfusion" in lower or "/order/package/" in lower:
        return "VIRTFUSION"
    if "solusvm" in lower or "solus.io" in lower or ":5656" in lower:
        return "SOLUSVM"
    return "GENERIC"


def detect_panel_from_urls(resolved_url: str, final_url: str) -> str:
    from_final = infer_panel_type_from_url(final_url)
    if from_final != "GENERIC":
        return from_final
    return infer_panel_type_from_url(resolved_url)


class DomNode:
    __slots__ = ("tag", "attrs", "children", "text_value", "parent", "_classes")

    def __init__(
        self,
        tag: str,
        attrs: Optional[Dict[str, str]] = None,
        parent: Optional["DomNode"] = None,
        text_value: str = "",
    ) -> None:
        self.tag = tag
        self.attrs: Dict[str, str] = attrs if attrs is not None else {}
        self.children: List["DomNode"] = []
        self.text_value = text_value
        self.parent = parent
        self._classes: Optional[Set[str]] = None

    def attr(self, name: str) -> str:
        return self.attrs.get(name.lower(), "")

    def has_attr(self, name: str) -> bool:
        return name.lower() in self.attrs

    def elem_id(self) -> str:
        return self.attrs.get("id", "").strip()

    def classes(self) -> Set[str]:
        if self._classes is None:
            raw = self.attrs.get("class", "")
            self._classes = {c.lower() for c in raw.split() if c} if raw else set()
        return self._classes

    def has_class(self, cls_name: str) -> bool:
        return cls_name.lower() in self.classes()

    def is_hidden(self) -> bool:
        cur: Optional[DomNode] = self
        depth = 0
        while cur is not None and depth < 16:
            if cur.tag != "#document" and cur.tag != "#text":
                if cur.has_attr("hidden"):
                    return True
                style = cur.attr("style").lower().replace(" ", "")
                if "display:none" in style or "visibility:hidden" in style:
                    return True
                clz = cur.classes()
                if "d-none" in clz or "hidden" in clz or "sr-only" in clz:
                    return True
            cur = cur.parent
            depth += 1
        return False

    def is_disabled(self) -> bool:
        if self.has_attr("disabled"):
            return True
        if self.attr("aria-disabled").lower() == "true":
            return True
        for cls in self.classes():
            if (
                cls == "disabled"
                or "btn-disabled" in cls
                or "unavailable" in cls
                or "out-of-stock" in cls
                or "sold-out" in cls
            ):
                return True
        return False

    def text(self, exclude_pred: Optional[Callable[["DomNode"], bool]] = None) -> str:
        parts: List[str] = []

        def walk(node: DomNode) -> None:
            if node.tag == "#text":
                if node.text_value:
                    parts.append(node.text_value)
                return
            if node.tag in SKIP_TEXT_TAGS:
                return
            if exclude_pred is not None and exclude_pred(node):
                return
            for child in node.children:
                walk(child)

        walk(self)
        return re.sub(r"\s+", " ", " ".join(parts)).strip()

    def iter_elements(
        self,
        exclude_pred: Optional[Callable[["DomNode"], bool]] = None,
    ) -> List["DomNode"]:
        out: List[DomNode] = []

        def walk(node: DomNode) -> None:
            if node.tag == "#text":
                return
            if node.tag in SKIP_TEXT_TAGS:
                return
            if exclude_pred is not None and exclude_pred(node):
                return
            if node.tag != "#document":
                out.append(node)
            for child in node.children:
                walk(child)

        walk(self)
        return out

    def find_first(
        self,
        pred: Callable[["DomNode"], bool],
        exclude_pred: Optional[Callable[["DomNode"], bool]] = None,
    ) -> Optional["DomNode"]:
        for el in self.iter_elements(exclude_pred=exclude_pred):
            if pred(el):
                return el
        return None

    def find_all(
        self,
        pred: Callable[["DomNode"], bool],
        exclude_pred: Optional[Callable[["DomNode"], bool]] = None,
    ) -> List["DomNode"]:
        return [el for el in self.iter_elements(exclude_pred=exclude_pred) if pred(el)]

    def iter_all_elements(self) -> List["DomNode"]:
        out: List[DomNode] = []

        def walk(node: DomNode) -> None:
            if node.tag == "#text":
                return
            if node.tag != "#document":
                out.append(node)
            for child in node.children:
                walk(child)

        walk(self)
        return out

    def raw_data(self) -> str:
        parts: List[str] = []
        for child in self.children:
            if child.tag == "#text" and child.text_value:
                parts.append(child.text_value)
        return "".join(parts)

    def collect_visible_text_with_input_values(
        self,
        exclude_pred: Optional[Callable[["DomNode"], bool]] = None,
    ) -> str:
        base = self.text(exclude_pred=exclude_pred)
        extras: List[str] = []
        for el in self.iter_elements(exclude_pred=exclude_pred):
            if el.tag == "input" and el.attr("type").lower() in ("submit", "button"):
                val = el.attr("value").strip()
                if val:
                    extras.append(val)
        if extras:
            return (base + " " + " ".join(extras)).strip()
        return base


class MiniDomParser(html.parser.HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.root = DomNode("#document")
        self.stack: List[DomNode] = [self.root]

    def handle_starttag(self, tag: str, attrs: List[Tuple[str, Optional[str]]]) -> None:
        tag_low = tag.lower()
        attr_map: Dict[str, str] = {}
        for k, v in attrs:
            if k:
                attr_map[k.lower()] = "" if v is None else v
        parent = self.stack[-1]
        node = DomNode(tag_low, attr_map, parent=parent)
        parent.children.append(node)
        if tag_low not in VOID_HTML_TAGS:
            self.stack.append(node)

    def handle_startendtag(self, tag: str, attrs: List[Tuple[str, Optional[str]]]) -> None:
        tag_low = tag.lower()
        attr_map: Dict[str, str] = {}
        for k, v in attrs:
            if k:
                attr_map[k.lower()] = "" if v is None else v
        parent = self.stack[-1]
        node = DomNode(tag_low, attr_map, parent=parent)
        parent.children.append(node)

    def handle_endtag(self, tag: str) -> None:
        tag_low = tag.lower()
        for idx in range(len(self.stack) - 1, 0, -1):
            if self.stack[idx].tag == tag_low:
                del self.stack[idx:]
                break

    def handle_data(self, data: str) -> None:
        if not data:
            return
        parent = self.stack[-1]
        parent.children.append(DomNode("#text", parent=parent, text_value=data))


def parse_html_dom(raw_html: str) -> DomNode:
    parser = MiniDomParser()
    try:
        parser.feed(raw_html or "")
        parser.close()
    except Exception:
        pass
    return parser.root


def get_doc_title(doc: DomNode) -> str:
    el = doc.find_first(lambda n: n.tag == "title")
    return el.text() if el is not None else ""


def get_doc_body(doc: DomNode) -> DomNode:
    body = doc.find_first(lambda n: n.tag == "body")
    return body if body is not None else doc


def is_chrome_layout_node(node: DomNode) -> bool:
    if node.tag in ("header", "nav", "footer"):
        return True
    clz = node.classes()
    return ("navbar" in clz) or ("site-header" in clz) or ("site-footer" in clz)


def has_ancestor(node: DomNode, pred: Callable[[DomNode], bool]) -> bool:
    cur = node.parent
    while cur is not None:
        if cur.tag != "#document" and pred(cur):
            return True
        cur = cur.parent
    return False


def extract_normalized_html_title(lower_html: str) -> str:
    m = HTML_TITLE_RE.search(lower_html or "")
    if m is None:
        return ""
    return re.sub(r"\s+", " ", m.group(1)).strip()


def extract_visible_body_text_for_challenge_check(lower_html: str) -> str:
    m = HTML_BODY_RE.search(lower_html or "")
    body_slice = m.group(1) if m is not None else (lower_html or "")
    no_comments = HTML_COMMENT_RE.sub(" ", body_slice)
    no_scripts = NON_VISIBLE_BLOCK_RE.sub(" ", no_comments)
    no_tags = HTML_TAG_RE.sub(" ", no_scripts)
    return re.sub(r"\s+", " ", no_tags).strip()


def is_cloudflare_challenge(status_code: int, cf_mitigated: str, body: str) -> bool:
    if (cf_mitigated or "").strip().lower() == "challenge":
        return True
    lower = (body or "").lower()
    title_text = extract_normalized_html_title(lower)

    has_platform_orchestration = "cdn-cgi/challenge-platform" in lower and (
        "orchestrate/chl_page" in lower
        or "orchestrate/managed" in lower
        or "orchestrate/jsch" in lower
        or "/turnstile/if/" in lower
    )
    has_strong_marker = (
        has_platform_orchestration
        or "attention required! | cloudflare" in lower
        or "<title>just a moment...</title>" in lower
        or "<title>请稍候…</title>" in lower
        or "<title>请稍候...</title>" in lower
        or title_text == "just a moment..."
        or title_text == "请稍候…"
        or title_text == "请稍候..."
        or "_cf_chl_opt" in lower
        or 'id="challenge-running"' in lower
        or "id='challenge-running'" in lower
        or 'id="cf-challenge-running"' in lower
        or "id='cf-challenge-running'" in lower
        or 'id="challenge-error-title"' in lower
        or "id='challenge-error-title'" in lower
        or "checking if the site connection is secure" in lower
        or "enable javascript and cookies to continue" in lower
        or ("ddos-guard" in lower and ("checking your browser" in lower or "check.ddos-guard.net" in lower))
    )

    has_turnstile_marker = ("cf-turnstile" in lower) or ("challenges.cloudflare.com/turnstile" in lower)
    has_order_form_markers = (
        "frmconfigureproduct" in lower
        or 'name="billingcycle"' in lower
        or "name='billingcycle'" in lower
        or "btn-order-now" in lower
    )
    has_challenge_title = (
        "just a moment" in title_text
        or "请稍候" in title_text
        or "attention required" in title_text
        or "security check" in title_text
        or "安全验证" in title_text
        or "verify you are human" in title_text
        or "cloudflare" in title_text
    )
    has_turnstile_phrase = (
        "verify you are human" in lower
        or "just a moment" in lower
        or "请稍候" in lower
        or "security check" in lower
        or "安全验证" in lower
        or "ray id" in lower
    )
    has_standalone_turnstile = False
    if has_turnstile_marker and not has_order_form_markers:
        if has_challenge_title and has_turnstile_phrase:
            has_standalone_turnstile = True
        elif "cf-turnstile" in lower:
            has_normal_app_chrome = (
                "<nav" in lower
                or 'type="password"' in lower
                or "type='password'" in lower
                or bool(SPA_ROOT_ATTR_RE.search(lower))
            )
            if not has_normal_app_chrome:
                visible_body = extract_visible_body_text_for_challenge_check(lower)
                if visible_body and len(visible_body) <= 400 and (
                    "verify you are human" in visible_body
                    or "just a moment" in visible_body
                    or "请稍候" in visible_body
                    or "checking if the site connection is secure" in visible_body
                    or "performing security verification" in visible_body
                    or "verify that you are not a robot" in visible_body
                ):
                    has_standalone_turnstile = True

    if status_code == 200:
        return has_strong_marker or has_standalone_turnstile
    if status_code not in (403, 503, 429):
        return False
    has_non_passive_platform = (
        "cdn-cgi/challenge-platform" in lower
        and "cdn-cgi/challenge-platform" in PASSIVE_CF_JSD_RE.sub("", lower)
    )
    return (
        has_strong_marker
        or has_standalone_turnstile
        or has_non_passive_platform
        or "just a moment..." in lower
        or "请稍候" in lower
        or "cf-turnstile" in lower
        or "verify you are human" in lower
    )


def strip_negated_oos_phrases(text: str) -> str:
    result = text
    for neg in NEGATED_OOS_PHRASES:
        result = re.compile(re.escape(neg), re.IGNORECASE).sub("", result)
    return result


def find_first_oos_keyword(text: str) -> Optional[str]:
    lower = text.lower()
    for kw in OUT_OF_STOCK_KEYWORDS:
        if kw.lower() in lower:
            return kw
    return None


def find_first_in_stock_keyword(text: str) -> Optional[str]:
    lower = text.lower()
    for kw in IN_STOCK_KEYWORDS:
        if kw.lower() in lower:
            return kw
    return None


def extract_explicit_stock_count(text: str) -> Optional[Tuple[int, str]]:
    first_positive: Optional[Tuple[int, str]] = None
    regexes = [
        (STOCK_COUNT_EN_RE, False),
        (STOCK_COUNT_LABEL_RE, False),
        (STOCK_COUNT_CN_PREFIX_RE, False),
        (STOCK_COUNT_CN_REMAINING_RE, True),
        (STOCK_COUNT_CN_AVAIL_RE, False),
    ]
    for pattern, check_prefix in regexes:
        for m in pattern.finditer(text):
            if check_prefix:
                prefix = text[max(0, m.start() - 10):m.start()]
                if any(prefix.endswith(bad) for bad in REMAINING_BAD_PREFIXES):
                    continue
            try:
                num = int(m.group(1))
            except (TypeError, ValueError):
                continue
            cand = (num, m.group(0).strip())
            if num == 0:
                return cand
            if first_positive is None:
                first_positive = cand
    return first_positive


def detect_panel_type(resolved_url: str, final_url: str, doc: DomNode, raw_html: str) -> str:
    url_panel = detect_panel_from_urls(resolved_url, final_url)
    if url_panel != "GENERIC":
        return url_panel
    html_lower = (raw_html or "").lower()
    gen_el = doc.find_first(lambda n: n.tag == "meta" and n.attr("name").lower() == "generator")
    generator = gen_el.attr("content").lower() if gen_el is not None else ""

    whmcs_ids = {"order-boxes", "order-standard_cart", "order-modern", "order-pure_comparison", "frmconfigureproduct"}
    if (
        doc.find_first(lambda n: n.elem_id().lower() in whmcs_ids) is not None
        or "whmcs" in html_lower
        or "templates/orderforms/" in html_lower
        or "cart.php?a=" in html_lower
        or "whmcs" in generator
    ):
        return "WHMCS"
    if (
        "virtfusion" in html_lower
        or doc.find_first(lambda n: n.has_class("vf-order") or n.has_class("vf-package") or n.has_attr("data-virtfusion")) is not None
        or "virtfusion" in generator
    ):
        return "VIRTFUSION"
    if (
        "hostbill" in html_lower
        or doc.find_first(lambda n: n.has_class("hb-order") or n.has_attr("data-hostbill")) is not None
        or "templates/orderpages/" in html_lower
    ):
        return "HOSTBILL"
    if "solusvm" in html_lower or "solus.io" in html_lower or "solusio" in html_lower or "solus" in generator:
        return "SOLUSVM"
    return "GENERIC"


def clean_title_candidate(raw: str) -> str:
    if not raw or not raw.strip():
        return ""
    cleaned = re.sub(r"\s+", " ", raw).strip()
    for pat in TITLE_NOISE_SUFFIXES:
        cleaned = pat.sub("", cleaned).strip()
    return cleaned.strip("-|·— ")


def is_generic_heading(text: str) -> bool:
    low = text.lower().strip()
    return (low in GENERIC_HEADINGS) or (len(low) <= 1)


def extract_product_title(doc: DomNode, url: str) -> str:
    def by_class_under(parent_cls: str, child_pred: Callable[[DomNode], bool]) -> Optional[DomNode]:
        return doc.find_first(lambda n: child_pred(n) and has_ancestor(n, lambda a: a.has_class(parent_cls)))

    candidates_preds: List[Callable[[], Optional[DomNode]]] = [
        lambda: by_class_under("product-info", lambda n: n.has_class("product-title")),
        lambda: by_class_under("product-info", lambda n: n.tag == "p" and n.has_class("product-title")),
        lambda: by_class_under("product-info", lambda n: n.tag == "strong"),
        lambda: by_class_under("order-summary", lambda n: n.has_class("product-name")),
        lambda: by_class_under("summary-container", lambda n: n.has_class("product-name")),
        lambda: doc.find_first(lambda n: n.has_class("product-title") and has_ancestor(n, lambda a: a.elem_id().lower() == "frmconfigureproduct")),
        lambda: doc.find_first(lambda n: n.has_class("product_title")),
        lambda: doc.find_first(lambda n: "product-title" in n.attr("class").lower()),
        lambda: doc.find_first(lambda n: "product-name" in n.attr("class").lower()),
        lambda: doc.find_first(lambda n: "plan-name" in n.attr("class").lower()),
        lambda: doc.find_first(lambda n: n.has_class("package-name")),
        lambda: doc.find_first(lambda n: n.tag == "h1"),
        lambda: doc.find_first(lambda n: n.tag == "h2"),
    ]
    for getter in candidates_preds:
        el = getter()
        if el is not None:
            cleaned = clean_title_candidate(el.text())
            if cleaned and not is_generic_heading(cleaned):
                return cleaned[:96]

    og = doc.find_first(lambda n: n.tag == "meta" and n.attr("property").lower() == "og:title")
    if og is not None:
        cleaned_og = clean_title_candidate(og.attr("content"))
        if cleaned_og and not is_generic_heading(cleaned_og):
            return cleaned_og[:96]

    cleaned_title = clean_title_candidate(get_doc_title(doc))
    if cleaned_title and not is_generic_heading(cleaned_title):
        return cleaned_title[:96]

    try:
        host = (urllib.parse.urlparse(url).hostname or "").strip()
        if host.lower().startswith("www."):
            host = host[4:]
        if host:
            return host + " VPS"
    except Exception:
        pass
    return "VPS 商品监控"


def match_price_in_text(text: str) -> Optional[str]:
    m = PRICE_RE.search(text or "")
    if m is None:
        return None
    symbol = (m.group(1) or "").strip()
    amount = (m.group(2) or "").strip() or (m.group(4) or "").strip()
    currency_code = (m.group(3) or "").strip() or (m.group(5) or "").strip()
    cycle_raw = (m.group(6) or "").strip().lower()
    if not amount:
        return None
    if symbol:
        prefix = "¥" if symbol == "￥" else symbol
    elif currency_code.upper() == "USD":
        prefix = "${'$'}"
    elif currency_code.upper() == "EUR":
        prefix = "€"
    elif currency_code.upper() == "GBP":
        prefix = "£"
    elif currency_code.upper() in ("CNY", "RMB"):
        prefix = "¥"
    elif currency_code:
        prefix = currency_code + " "
    else:
        prefix = ""

    if any(k in cycle_raw for k in ("annu", "year", "yr", "年")):
        suffix = "/年"
    elif any(k in cycle_raw for k in ("month", "mo", "月")):
        suffix = "/月"
    elif any(k in cycle_raw for k in ("quarter", "季")):
        suffix = "/季"
    elif any(k in cycle_raw for k in ("semi", "半年")):
        suffix = "/半年"
    elif "bienn" in cycle_raw:
        suffix = "/2年"
    elif "trienn" in cycle_raw:
        suffix = "/3年"
    else:
        suffix = ""

    code_suffix = (" " + currency_code.upper()) if (symbol and currency_code and not suffix) else ""
    return (prefix + amount + code_suffix + suffix).strip()


def extract_price_hint(doc: DomNode) -> str:
    selector_getters: List[Callable[[], List[DomNode]]] = [
        lambda: doc.find_all(lambda n: n.tag == "option" and n.has_attr("selected") and has_ancestor(n, lambda a: a.tag == "select" and a.attr("name").lower() == "billingcycle")),
        lambda: doc.find_all(lambda n: n.tag == "option" and has_ancestor(n, lambda a: a.tag == "select" and a.attr("name").lower() == "billingcycle")),
        lambda: doc.find_all(lambda n: n.has_class("amt") and has_ancestor(n, lambda a: a.elem_id().lower() == "producttotal")),
        lambda: doc.find_all(lambda n: n.elem_id().lower() == "producttotal"),
        lambda: doc.find_all(lambda n: n.has_class("amt") and has_ancestor(n, lambda a: a.has_class("total-due-today"))),
        lambda: doc.find_all(lambda n: n.has_class("product-pricing")),
        lambda: doc.find_all(lambda n: n.has_class("price")),
        lambda: doc.find_all(lambda n: "price" in n.attr("class").lower()),
        lambda: doc.find_all(lambda n: n.has_class("order-summary")),
    ]
    for getter in selector_getters:
        for el in getter():
            txt = el.text()
            if not txt or len(txt) > 180:
                continue
            matched = match_price_in_text(txt)
            if matched:
                return matched
    body_sample = get_doc_body(doc).text()[:3000]
    return match_price_in_text(body_sample) or ""


def select_focus_container(doc: DomNode, panel_type: str) -> Tuple[DomNode, Optional[Callable[[DomNode], bool]]]:
    if panel_type == "WHMCS":
        preds = [
            lambda n: n.elem_id() == "order-standard_cart",
            lambda n: n.elem_id() == "order-boxes",
            lambda n: n.elem_id() == "order-modern",
            lambda n: n.elem_id() == "order-pure_comparison",
            lambda n: n.elem_id() == "frmConfigureProduct",
            lambda n: n.elem_id() == "main-body",
            lambda n: n.tag == "main",
        ]
    elif panel_type == "HOSTBILL":
        preds = [
            lambda n: n.elem_id() == "orderpage",
            lambda n: n.has_class("hb-order"),
            lambda n: n.elem_id() == "cart",
            lambda n: n.tag == "main",
        ]
    elif panel_type == "VIRTFUSION":
        preds = [
            lambda n: n.has_class("vf-order"),
            lambda n: n.tag == "main" and has_ancestor(n, lambda a: a.elem_id() == "app"),
            lambda n: n.tag == "main",
        ]
    elif panel_type == "SOLUSVM":
        preds = [
            lambda n: n.has_class("solus-order"),
            lambda n: n.has_class("order-container"),
            lambda n: n.tag == "main",
        ]
    else:
        preds = [
            lambda n: n.tag == "main",
            lambda n: n.elem_id() == "main",
            lambda n: n.elem_id() == "main-body",
            lambda n: n.has_class("product-detail"),
            lambda n: n.has_class("product-page"),
            lambda n: n.has_class("order-container"),
            lambda n: n.elem_id() == "order-boxes",
        ]

    for pred in preds:
        found = doc.find_first(pred)
        if found is not None and len(found.text()) >= 8:
            return found, None

    body = get_doc_body(doc)
    stripped_text = body.text(exclude_pred=is_chrome_layout_node)
    if len(stripped_text) >= 8:
        return body, is_chrome_layout_node
    return body, None


def has_product_config_element(doc: DomNode) -> bool:
    return doc.find_first(
        lambda n: n.elem_id() in ("frmConfigureProduct", "inputBillingcycle", "btnCompleteProductConfig")
        or (n.tag == "select" and n.attr("name").lower() == "billingcycle")
    ) is not None


def detect_login_wall(final_url_lower: str, doc: DomNode) -> Optional[Dict[str, Any]]:
    if has_product_config_element(doc):
        return None
    try:
        path_lower = (urllib.parse.urlparse(final_url_lower).path or "").lower()
    except Exception:
        path_lower = final_url_lower
    is_login_path = bool(LOGIN_URL_PATH_RE.search(path_lower)) or (
        path_lower.endswith("/clientarea.php") and "action=product" not in final_url_lower
    )
    has_pw = doc.find_first(lambda n: n.tag == "input" and n.attr("type").lower() == "password") is not None
    headings = [get_doc_title(doc)]
    for h in doc.find_all(lambda n: n.tag in ("h1", "h2"))[:2]:
        headings.append(h.text())
    title_and_heading = " ".join(headings).lower()
    has_login_heading = bool(LOGIN_HEADING_RE.search(title_and_heading))
    if (is_login_path and (has_pw or has_login_heading)) or (has_pw and has_login_heading):
        return {
            "status": "CHECK_ERROR",
            "signal": "需要登录查看库存",
            "errorMessage": "商品页面已跳转至登录页，需要登录商家账号后方可查看库存",
            "isTransient": False,
        }
    return None


def detect_soft_not_found_or_maintenance(doc: DomNode) -> Optional[Dict[str, Any]]:
    if has_product_config_element(doc):
        return None
    chunks = [get_doc_title(doc)]
    els = doc.find_all(
        lambda n: n.tag in ("h1", "h2") or n.has_class("alert-danger") or n.has_class("errorbox")
    )[:4]
    for el in els:
        if not el.is_hidden():
            chunks.append(el.text())
    combined = "\n".join(chunks)
    if MAINTENANCE_RE.search(combined):
        return {
            "status": "CHECK_ERROR",
            "signal": "商家站点维护中",
            "errorMessage": "商家站点当前处于维护状态，稍后将自动重试",
            "isTransient": True,
        }
    if DISCONTINUED_PRODUCT_RE.search(combined):
        return {
            "status": "OUT_OF_STOCK",
            "signal": "商品已下架或停售",
            "errorMessage": None,
            "isTransient": False,
        }
    if SOFT_NOT_FOUND_RE.search(combined):
        return {
            "status": "CHECK_ERROR",
            "signal": "商品页面不存在 (404)",
            "errorMessage": "商品链接可能已失效或产品不存在，请核对监控链接",
            "isTransient": False,
        }
    return None


def detect_whmcs_redirect_away(
    panel_type: str,
    resolved_url: str,
    final_url: str,
    doc: DomNode,
    full_visible_text: str,
) -> Optional[Dict[str, Any]]:
    if panel_type != "WHMCS":
        return None
    res_low = resolved_url.lower()
    fin_low = final_url.lower()
    if not WHMCS_PID_QUERY_RE.search(res_low):
        return None
    if res_low == fin_low:
        return None
    if WHMCS_PID_QUERY_RE.search(fin_low) or "confproduct" in fin_low:
        return None
    has_cfg = doc.find_first(
        lambda n: n.elem_id() in ("frmConfigureProduct", "inputBillingcycle")
        or (n.tag == "select" and n.attr("name").lower() == "billingcycle")
        or (n.tag == "input" and n.attr("name").lower() == "pid")
    ) is not None
    if has_cfg:
        return None
    if EMPTY_CART_RE.search(full_visible_text):
        return {
            "status": "OUT_OF_STOCK",
            "signal": "WHMCS 跳转至空购物车（商品可能缺货或已下架）",
            "errorMessage": None,
            "isTransient": False,
        }
    if "/cart.php" in fin_low or "/store" in fin_low:
        return {
            "status": "CHECK_ERROR",
            "signal": "商品链接已跳转至目录页",
            "errorMessage": "原套餐链接已跳转至商家商品目录页，未定位到指定套餐，已拦截误报",
            "isTransient": False,
        }
    return None


def find_oos_element_signal(
    root: DomNode,
    exclude_pred: Optional[Callable[[DomNode], bool]],
) -> Optional[str]:
    oos_classes = {"out-of-stock", "outofstock", "sold-out", "soldout", "stock-empty"}
    explicit = root.find_all(
        lambda n: bool(n.classes() & oos_classes)
        or n.attr("data-stock") == "0"
        or n.attr("data-in-stock").lower() == "false",
        exclude_pred=exclude_pred,
    )
    for el in explicit:
        if el.is_hidden():
            continue
        txt = el.text()
        if txt:
            return "检测到缺货元素：" + txt[:40]
        if el.attr("data-stock") == "0" or el.attr("data-in-stock").lower() == "false":
            return "检测到库存属性为 0"

    alert_classes = {"alert-danger", "alert-warning", "errorbox", "qty", "stock-status", "availability", "product-status"}
    alerts = root.find_all(
        lambda n: bool(n.classes() & alert_classes),
        exclude_pred=exclude_pred,
    )
    for el in alerts:
        if el.is_hidden():
            continue
        txt = strip_negated_oos_phrases(el.text())
        kw = find_first_oos_keyword(txt)
        if kw:
            return "提示栏命中缺货：" + kw
        cnt = extract_explicit_stock_count(txt)
        if cnt is not None and cnt[0] == 0:
            return "库存提示为 0（%s）" % cnt[1]
    return None


def find_top_level_oos_banner_signal(body: DomNode) -> Optional[str]:
    banners = body.find_all(lambda n: n.has_class("alert-danger") or n.has_class("errorbox"))
    for el in banners:
        if el.is_hidden():
            continue
        txt = strip_negated_oos_phrases(el.text())
        if not txt or len(txt) > 300:
            continue
        kw = find_first_oos_keyword(txt)
        if kw:
            return "页面提示栏命中缺货：" + kw
        cnt = extract_explicit_stock_count(txt)
        if cnt is not None and cnt[0] == 0:
            return "库存提示为 0（%s）" % cnt[1]
    return None


def is_submit_inside_order_form(el: DomNode) -> bool:
    is_sub = (
        (el.tag == "button" and el.attr("type").lower() != "button")
        or el.attr("type").lower() == "submit"
    )
    if not is_sub:
        return False
    parent = el.parent
    while parent is not None:
        if parent.tag == "form":
            action = parent.attr("action").lower()
            fid = parent.elem_id().lower()
            if (
                any(k in fid for k in ("configure", "order", "cart"))
                or any(k in action for k in ("cart", "order", "checkout"))
                or parent.find_first(
                    lambda n: (n.tag == "select" and n.attr("name").lower() == "billingcycle")
                    or (n.tag == "input" and n.attr("name").lower() == "pid")
                ) is not None
            ):
                return True
        parent = parent.parent
    return False


def inspect_purchase_buttons(
    root: DomNode,
    exclude_pred: Optional[Callable[[DomNode], bool]],
) -> Tuple[List[str], List[str]]:
    enabled: List[str] = []
    disabled: List[str] = []

    def is_candidate(n: DomNode) -> bool:
        if n.tag == "button":
            return True
        if n.tag == "input" and n.attr("type").lower() in ("submit", "button"):
            return True
        if n.tag == "a":
            cls_raw = n.attr("class").lower()
            href = n.attr("href").lower()
            if "btn" in cls_raw or "button" in n.classes() or "cart.php?a=add" in href or "checkout" in href:
                return True
        if n.attr("role").lower() == "button":
            return True
        return False

    for el in root.find_all(is_candidate, exclude_pred=exclude_pred):
        if el.is_hidden():
            continue
        label = el.attr("value").strip() if el.tag == "input" else el.text()
        if not label:
            label = el.attr("aria-label").strip()
        if not label or len(label) > 60:
            continue
        lower = label.lower()
        if any(p in lower for p in IGNORED_BUTTON_PHRASES):
            continue
        is_oos_btn = any(p in lower for p in OOS_BUTTON_PHRASES)
        is_cta = (
            any(p in lower for p in PURCHASE_CTA_PHRASES)
            or el.elem_id().lower() in ("btncompleteproductconfig", "btncheckout")
            or el.has_class("btn-order-now")
            or el.has_class("order-button")
            or (lower == "continue" and is_submit_inside_order_form(el))
        )
        if is_oos_btn:
            disabled.append(label)
        elif is_cta:
            if el.is_disabled():
                disabled.append(label)
            else:
                enabled.append(label)
    return enabled, disabled


def has_active_order_form(
    root: DomNode,
    exclude_pred: Optional[Callable[[DomNode], bool]],
) -> bool:
    for form in root.find_all(lambda n: n.tag == "form", exclude_pred=exclude_pred):
        action = form.attr("action").lower()
        fid = form.elem_id().lower()
        is_order = (
            any(k in fid for k in ("configure", "order", "checkout"))
            or any(k in action for k in ("cart", "order", "checkout"))
            or form.find_first(
                lambda n: (n.tag == "select" and n.attr("name").lower() == "billingcycle")
                or (n.tag == "input" and n.attr("name").lower() in ("pid", "hostname"))
            ) is not None
        )
        if not is_order:
            continue
        sub = form.find_first(
            lambda n: (n.tag == "button" and n.attr("type").lower() in ("", "submit"))
            or (n.tag == "input" and n.attr("type").lower() == "submit")
        )
        if sub is not None and not sub.is_disabled():
            return True
    return False


def is_passive_telemetry_or_cf_script(lower_text: str) -> bool:
    return (
        "cdn-cgi/challenge-platform" in lower_text
        or "cloudflareinsights.com" in lower_text
        or "challenges.cloudflare.com/turnstile" in lower_text
        or "googletagmanager.com" in lower_text
        or "google-analytics.com" in lower_text
    )


def is_spa_bundle_script_src(lower_src: str) -> bool:
    clean_path = lower_src.split("?", 1)[0].split("#", 1)[0]
    return (
        clean_path.endswith(".js")
        or clean_path.endswith(".mjs")
        or clean_path.endswith(".ts")
        or clean_path.endswith(".tsx")
        or "/assets/" in clean_path
        or "/_nuxt/" in clean_path
        or "/_next/" in clean_path
        or "/static/js/" in clean_path
        or "/dist/" in clean_path
    )


def is_unrendered_spa_shell(doc: DomNode, full_visible_text: str) -> bool:
    if len((full_visible_text or "").strip()) >= SPA_MAX_VISIBLE_TEXT_CHARS:
        return False
    if doc.find_first(lambda n: n.tag == "form") is not None:
        return False
    has_spa_root = doc.find_first(
        lambda n: n.elem_id().lower() in SPA_ROOT_IDS or n.tag == "app-root"
    ) is not None
    if not has_spa_root:
        return False
    for el in doc.iter_all_elements():
        if el.tag != "script":
            continue
        stype = el.attr("type").strip().lower()
        src = el.attr("src").strip().lower()
        if src and is_passive_telemetry_or_cf_script(src):
            continue
        if stype == "module":
            return True
        if src and is_spa_bundle_script_src(src):
            return True
        inline = el.raw_data()
        if inline:
            inline_low = inline.lower()
            if not is_passive_telemetry_or_cf_script(inline_low) and (
                "__nuxt__" in inline_low
                or "__next_data__" in inline_low
                or "webpackchunk" in inline_low
                or "vite" in inline_low
            ):
                return True
    return False


def evaluate_stock_status(
    panel_type: str,
    resolved_url: str,
    final_url: str,
    doc: DomNode,
    custom_in_kw: str,
    custom_out_kw: str,
    http_status: int = 200,
) -> Dict[str, Any]:
    body = get_doc_body(doc)
    full_visible = body.collect_visible_text_with_input_values()
    full_lower = full_visible.lower()

    oos_terms = [t.strip() for t in CUSTOM_KEYWORD_SPLIT_RE.split(custom_out_kw or "") if t.strip()]
    in_terms = [t.strip() for t in CUSTOM_KEYWORD_SPLIT_RE.split(custom_in_kw or "") if t.strip()]

    if oos_terms:
        for term in oos_terms:
            if term.lower() in full_lower:
                return {"status": "OUT_OF_STOCK", "signal": "命中自定义缺货词：" + term, "errorMessage": None, "isTransient": False}

    if in_terms:
        for term in in_terms:
            if term.lower() in full_lower:
                return {"status": "IN_STOCK", "signal": "命中自定义有货词：" + term, "errorMessage": None, "isTransient": False}
        return {
            "status": "OUT_OF_STOCK",
            "signal": "未命中自定义有货词：" + " / ".join(in_terms),
            "errorMessage": None,
            "isTransient": False,
        }

    fin_low = final_url.lower()
    if "outofstock" in fin_low or "out-of-stock" in fin_low:
        return {"status": "OUT_OF_STOCK", "signal": "页面已跳转至缺货提示链接", "errorMessage": None, "isTransient": False}

    login_eval = detect_login_wall(fin_low, doc)
    if login_eval is not None:
        return login_eval

    soft_eval = detect_soft_not_found_or_maintenance(doc)
    if soft_eval is not None:
        return soft_eval

    whmcs_redir = detect_whmcs_redirect_away(panel_type, resolved_url, final_url, doc, full_visible)
    if whmcs_redir is not None:
        return whmcs_redir

    focus_root, exclude_pred = select_focus_container(doc, panel_type)
    focus_text = focus_root.collect_visible_text_with_input_values(exclude_pred=exclude_pred)
    sanitized_focus = strip_negated_oos_phrases(focus_text)

    oos_el_sig = find_oos_element_signal(focus_root, exclude_pred)
    if oos_el_sig is None and focus_root is not body:
        oos_el_sig = find_top_level_oos_banner_signal(body)
    if oos_el_sig is not None:
        return {"status": "OUT_OF_STOCK", "signal": oos_el_sig, "errorMessage": None, "isTransient": False}

    stock_count = extract_explicit_stock_count(sanitized_focus)
    if stock_count is not None and stock_count[0] == 0:
        return {
            "status": "OUT_OF_STOCK",
            "signal": "检测到库存为 0（%s）" % stock_count[1],
            "errorMessage": None,
            "isTransient": False,
        }

    oos_phrase = find_first_oos_keyword(sanitized_focus)
    if oos_phrase is not None:
        return {"status": "OUT_OF_STOCK", "signal": "命中缺货标识：" + oos_phrase, "errorMessage": None, "isTransient": False}

    enabled_btns, disabled_btns = inspect_purchase_buttons(focus_root, exclude_pred)
    if (enabled_btns or disabled_btns) and (not enabled_btns) and disabled_btns:
        return {"status": "OUT_OF_STOCK", "signal": "购买按钮已禁用：" + disabled_btns[0], "errorMessage": None, "isTransient": False}

    if panel_type == "WHMCS":
        whmcs_form = focus_root.find_first(
            lambda n: n.elem_id() in ("frmConfigureProduct", "btnCompleteProductConfig")
            or (n.tag == "form" and "cart.php" in n.attr("action").lower()),
            exclude_pred=exclude_pred,
        )
        has_cycle = focus_root.find_first(
            lambda n: (n.tag == "select" and n.attr("name").lower() == "billingcycle") or n.elem_id() == "inputBillingcycle",
            exclude_pred=exclude_pred,
        ) is not None
        complete_btn = focus_root.find_first(
            lambda n: n.elem_id() in ("btnCompleteProductConfig", "btnCheckout"),
            exclude_pred=exclude_pred,
        )
        if complete_btn is not None and complete_btn.is_disabled():
            return {"status": "OUT_OF_STOCK", "signal": "WHMCS 下单按钮不可用", "errorMessage": None, "isTransient": False}
        if (whmcs_form is not None and has_cycle) or (complete_btn is not None and not complete_btn.is_disabled()):
            return {"status": "IN_STOCK", "signal": "WHMCS 检测到可配置下单表单", "errorMessage": None, "isTransient": False}

    if stock_count is not None and stock_count[0] > 0:
        return {
            "status": "IN_STOCK",
            "signal": "检测到可用库存：" + stock_count[1],
            "errorMessage": None,
            "isTransient": False,
        }

    if enabled_btns:
        return {"status": "IN_STOCK", "signal": "检测到可点击下单按钮：" + enabled_btns[0], "errorMessage": None, "isTransient": False}

    if has_active_order_form(focus_root, exclude_pred):
        label = PANEL_DISPLAY_NAMES.get(panel_type, panel_type)
        return {"status": "IN_STOCK", "signal": "%s 检测到活跃订购表单" % label, "errorMessage": None, "isTransient": False}

    in_phrase = find_first_in_stock_keyword(sanitized_focus)
    if in_phrase is not None:
        return {"status": "IN_STOCK", "signal": "命中现货标识：" + in_phrase, "errorMessage": None, "isTransient": False}

    broader_oos = find_first_oos_keyword(strip_negated_oos_phrases(full_visible))
    if broader_oos is not None:
        return {"status": "OUT_OF_STOCK", "signal": "页面提示缺货：" + broader_oos, "errorMessage": None, "isTransient": False}

    if http_status == 200 and is_unrendered_spa_shell(doc, full_visible):
        return {"status": "UNKNOWN", "signal": SPA_DYNAMIC_SHELL_SIGNAL, "errorMessage": None, "isTransient": False}

    return {"status": "UNKNOWN", "signal": "未识别到明确库存标识，建议配置自定义关键词", "errorMessage": None, "isTransient": False}


def analyze_html(
    raw_url: str,
    resolved_order_url: str,
    final_url: str,
    raw_html: str,
    http_status: int,
    custom_in_kw: str = "",
    custom_out_kw: str = "",
    checked_at: Optional[int] = None,
) -> Dict[str, Any]:
    ts = checked_at if checked_at is not None else now_millis()
    if is_cloudflare_challenge(http_status, "", raw_html):
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_order_url,
            "finalUrl": final_url,
            "httpStatusCode": http_status,
            "panelType": detect_panel_from_urls(resolved_order_url, final_url),
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "触发 Cloudflare 安全验证",
            "errorMessage": "站点触发 Cloudflare 验证 (HTTP %d)，可在补货设置中配置 FlareSolverr 自动突破" % http_status,
            "isTransientNetworkError": False,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": ts,
            "_isBlock": True,
        }
    doc = parse_html_dom(raw_html)
    panel_type = detect_panel_type(resolved_order_url, final_url, doc, raw_html)
    title = extract_product_title(doc, final_url or resolved_order_url)
    price_hint = extract_price_hint(doc)
    ev = evaluate_stock_status(panel_type, resolved_order_url, final_url, doc, custom_in_kw, custom_out_kw, http_status)
    return {
        "rawUrl": raw_url,
        "resolvedOrderUrl": resolved_order_url,
        "finalUrl": final_url,
        "httpStatusCode": http_status,
        "panelType": panel_type,
        "stockStatus": ev["status"],
        "detectedTitle": title,
        "detectedPriceHint": price_hint,
        "matchedSignal": ev["signal"],
        "errorMessage": ev["errorMessage"],
        "isTransientNetworkError": bool(ev["isTransient"]),
        "usedFlareSolverr": False,
        "checkedAtEpochMillis": ts,
        "_isBlock": False,
    }


def validate_http_error_status(
    raw_url: str,
    resolved_url: str,
    final_url: str,
    status_code: int,
    checked_at: int,
) -> Optional[Dict[str, Any]]:
    panel = detect_panel_from_urls(resolved_url, final_url)
    if status_code == 429:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": final_url,
            "httpStatusCode": status_code,
            "panelType": panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "请求频率受限 (HTTP 429)",
            "errorMessage": "商家限流 (HTTP 429)，已自动启用退避降频",
            "isTransientNetworkError": True,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": True,
        }
    if 500 <= status_code <= 599:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": final_url,
            "httpStatusCode": status_code,
            "panelType": panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "商家服务器异常 (HTTP %d)" % status_code,
            "errorMessage": "目标服务器暂不可用 (HTTP %d)" % status_code,
            "isTransientNetworkError": True,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": False,
        }
    if status_code >= 400:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": final_url,
            "httpStatusCode": status_code,
            "panelType": panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "HTTP %d 错误" % status_code,
            "errorMessage": "页面访问失败 (HTTP %d)" % status_code,
            "isTransientNetworkError": False,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": (status_code == 403),
        }
    return None


def decode_http_bytes(raw_bytes: bytes, headers: Any) -> str:
    data = raw_bytes or b""
    encoding = ""
    content_type = ""
    if headers is not None:
        encoding = (headers.get("Content-Encoding") or "").lower()
        content_type = headers.get("Content-Type") or ""
    if "gzip" in encoding and data:
        try:
            data = gzip.decompress(data)
        except Exception:
            pass
    charset = "utf-8"
    m = re.search(r"charset=([A-Za-z0-9._-]+)", content_type, re.IGNORECASE)
    if m:
        charset = m.group(1).strip()
    try:
        return data.decode(charset, errors="replace")
    except LookupError:
        return data.decode("utf-8", errors="replace")


def normalize_flaresolverr_base(raw_base: str) -> str:
    s = (raw_base or "").strip()
    if not s:
        return ""
    if not s.lower().startswith("http://") and not s.lower().startswith("https://"):
        s = "http://" + s
    return s.rstrip("/")


def call_flaresolverr(fs_cfg: Dict[str, Any], target_url: str) -> Tuple[Optional[Dict[str, Any]], Optional[str], bool]:
    base = normalize_flaresolverr_base(str(fs_cfg.get("baseUrl", "")))
    if not base:
        return None, "FlareSolverr 地址未配置", False
    max_timeout_ms = int(fs_cfg.get("maxTimeoutMillis") or 60000)
    max_timeout_ms = max(15000, min(120000, max_timeout_ms))
    payload = json.dumps({
        "cmd": "request.get",
        "url": target_url,
        "maxTimeout": max_timeout_ms,
    }).encode("utf-8")
    req = urllib.request.Request(
        base + "/v1",
        data=payload,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
        },
    )
    timeout_sec = (max_timeout_ms / 1000.0) + 15.0
    try:
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            status_code = getattr(resp, "status", 200)
            body = decode_http_bytes(resp.read(MAX_FLARESOLVERR_BYTES), resp.headers)
    except urllib.error.HTTPError as err:
        return None, "FlareSolverr 服务响应 HTTP %d" % err.code, (500 <= err.code <= 599)
    except (urllib.error.URLError, socket.timeout, TimeoutError, OSError) as err:
        return None, "FlareSolverr 服务不可达：%s" % str(err)[:80], True
    except Exception as err:
        return None, "FlareSolverr 调用异常：%s" % str(err)[:80], False

    if status_code != 200:
        return None, "FlareSolverr 服务响应 HTTP %d" % status_code, (500 <= status_code <= 599)
    try:
        decoded = json.loads(body)
    except Exception:
        return None, "FlareSolverr 响应解析失败", True
    if str(decoded.get("status", "")).lower() != "ok":
        msg = str(decoded.get("message") or "FlareSolverr 未能解开验证")
        return None, "FlareSolverr：" + msg, False
    solution = decoded.get("solution")
    if not isinstance(solution, dict):
        return None, "FlareSolverr 响应缺少 solution", False
    html_resp = str(solution.get("response") or "")
    if not html_resp.strip():
        return None, "FlareSolverr 返回了空页面", False
    sol_status = int(solution.get("status") or 200)
    if sol_status <= 0:
        sol_status = 200
    return {
        "html": html_resp,
        "finalUrl": str(solution.get("url") or target_url),
        "httpStatusCode": sol_status,
    }, None, False


def analyze_via_flaresolverr(
    raw_url: str,
    resolved_url: str,
    target_url: str,
    http_status: int,
    panel_type: str,
    checked_at: int,
    custom_in_kw: str,
    custom_out_kw: str,
    fs_cfg: Dict[str, Any],
) -> Dict[str, Any]:
    solved, fail_reason, is_transient = call_flaresolverr(fs_cfg, target_url)
    if solved is None:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": target_url,
            "httpStatusCode": http_status,
            "panelType": panel_type,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "触发 Cloudflare 安全验证",
            "errorMessage": "Cloudflare 验证突破失败：" + (fail_reason or "未知错误"),
            "isTransientNetworkError": is_transient,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": True,
        }
    solved_url = solved["finalUrl"] or target_url
    solved_status = int(solved["httpStatusCode"])
    solved_html = solved["html"]
    if is_cloudflare_challenge(solved_status, "", solved_html):
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": solved_url,
            "httpStatusCode": solved_status,
            "panelType": detect_panel_from_urls(resolved_url, solved_url),
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "触发 Cloudflare 安全验证",
            "errorMessage": "Cloudflare 验证突破失败：解盾后页面仍停留在 Cloudflare 安全验证 (HTTP %d)" % solved_status,
            "isTransientNetworkError": False,
            "usedFlareSolverr": True,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": True,
        }
    err_res = validate_http_error_status(raw_url, resolved_url, solved_url, solved_status, checked_at)
    if err_res is not None:
        err_res["usedFlareSolverr"] = True
        return err_res
    analysis = analyze_html(
        raw_url=raw_url,
        resolved_order_url=resolved_url,
        final_url=solved_url,
        raw_html=solved_html,
        http_status=solved_status,
        custom_in_kw=custom_in_kw,
        custom_out_kw=custom_out_kw,
        checked_at=checked_at,
    )
    analysis["matchedSignal"] = "CF 盾已突破（FlareSolverr）· " + analysis["matchedSignal"]
    analysis["usedFlareSolverr"] = True
    return analysis


def analyze_url(
    raw_url: str,
    custom_in_kw: str = "",
    custom_out_kw: str = "",
    fs_cfg: Optional[Dict[str, Any]] = None,
    cf_cache: Optional[Dict[str, int]] = None,
) -> Dict[str, Any]:
    checked_at = now_millis()
    resolved_url = resolve_order_url(raw_url)
    initial_panel = infer_panel_type_from_url(resolved_url)
    low_res = resolved_url.lower()
    if not low_res.startswith("http://") and not low_res.startswith("https://"):
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": resolved_url,
            "httpStatusCode": 0,
            "panelType": initial_panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "链接格式无效",
            "errorMessage": "请输入有效的 http:// 或 https:// 商品链接",
            "isTransientNetworkError": False,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": False,
        }

    fs_enabled = bool(fs_cfg and fs_cfg.get("enabled") and normalize_flaresolverr_base(str(fs_cfg.get("baseUrl", ""))))
    try:
        target_host = (urllib.parse.urlparse(resolved_url).hostname or "").lower().strip()
    except Exception:
        target_host = ""

    if fs_enabled and cf_cache is not None and target_host:
        recorded_at = cf_cache.get(target_host)
        if isinstance(recorded_at, int) and 0 <= (checked_at - recorded_at) < CF_HOST_CACHE_TTL_MILLIS:
            return analyze_via_flaresolverr(
                raw_url, resolved_url, resolved_url, 0, initial_panel,
                checked_at, custom_in_kw, custom_out_kw, fs_cfg or {},
            )
        elif target_host in cf_cache:
            cf_cache.pop(target_host, None)

    req = urllib.request.Request(
        resolved_url,
        method="GET",
        headers={
            "User-Agent": DEFAULT_USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language": "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7",
            "Accept-Encoding": "gzip",
            "Cache-Control": "no-cache",
        },
    )
    status_code = 0
    final_url = resolved_url
    cf_mitigated = ""
    raw_body = ""
    try:
        with urllib.request.urlopen(req, timeout=15.0) as resp:
            status_code = getattr(resp, "status", 200)
            final_url = resp.geturl() or resolved_url
            cf_mitigated = resp.headers.get("cf-mitigated") or ""
            raw_body = decode_http_bytes(resp.read(MAX_BODY_BYTES), resp.headers)
    except urllib.error.HTTPError as err:
        status_code = int(err.code)
        final_url = err.geturl() or resolved_url
        cf_mitigated = (err.headers.get("cf-mitigated") if err.headers else "") or ""
        try:
            raw_body = decode_http_bytes(err.read(MAX_BODY_BYTES), err.headers)
        except Exception:
            raw_body = ""
    except (socket.timeout, TimeoutError):
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": resolved_url,
            "httpStatusCode": 0,
            "panelType": initial_panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "连接超时",
            "errorMessage": "请求超时，商家站点响应较慢",
            "isTransientNetworkError": True,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": False,
        }
    except (urllib.error.URLError, OSError) as err:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": resolved_url,
            "httpStatusCode": 0,
            "panelType": initial_panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "网络异常",
            "errorMessage": str(getattr(err, "reason", err))[:120] or "网络连接失败",
            "isTransientNetworkError": True,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": False,
        }
    except Exception as err:
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": resolved_url,
            "httpStatusCode": 0,
            "panelType": initial_panel,
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "检测失败",
            "errorMessage": str(err)[:120] or "页面解析异常",
            "isTransientNetworkError": False,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": False,
        }

    if is_cloudflare_challenge(status_code, cf_mitigated, raw_body):
        if cf_cache is not None and target_host:
            cf_cache[target_host] = checked_at
        if fs_enabled:
            return analyze_via_flaresolverr(
                raw_url, resolved_url, final_url, status_code,
                detect_panel_from_urls(resolved_url, final_url),
                checked_at, custom_in_kw, custom_out_kw, fs_cfg or {},
            )
        return {
            "rawUrl": raw_url,
            "resolvedOrderUrl": resolved_url,
            "finalUrl": final_url,
            "httpStatusCode": status_code,
            "panelType": detect_panel_from_urls(resolved_url, final_url),
            "stockStatus": "CHECK_ERROR",
            "detectedTitle": "",
            "detectedPriceHint": "",
            "matchedSignal": "触发 Cloudflare 安全验证",
            "errorMessage": "站点触发 Cloudflare 验证 (HTTP %d)，可在补货设置中配置 FlareSolverr 自动突破" % status_code,
            "isTransientNetworkError": False,
            "usedFlareSolverr": False,
            "checkedAtEpochMillis": checked_at,
            "_isBlock": True,
        }

    err_res = validate_http_error_status(raw_url, resolved_url, final_url, status_code, checked_at)
    if err_res is not None:
        return err_res

    return analyze_html(
        raw_url=raw_url,
        resolved_order_url=resolved_url,
        final_url=final_url,
        raw_html=raw_body,
        http_status=status_code,
        custom_in_kw=custom_in_kw,
        custom_out_kw=custom_out_kw,
        checked_at=checked_at,
    )


def http_post_json(url: str, body_dict: Dict[str, Any], headers: Optional[Dict[str, str]] = None, timeout: float = 15.0) -> Tuple[int, str]:
    raw_body = json.dumps(body_dict, ensure_ascii=False).encode("utf-8")
    req_headers = {"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, data=raw_body, method="POST", headers=req_headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return getattr(resp, "status", 200), decode_http_bytes(resp.read(65536), resp.headers)
    except urllib.error.HTTPError as err:
        try:
            err_body = decode_http_bytes(err.read(65536), err.headers)
        except Exception:
            err_body = str(err)
        return int(err.code), err_body


def send_telegram_message(tg_cfg: Dict[str, Any], title: str, message: str, checkout_url: Optional[str]) -> Tuple[bool, str]:
    token = str(tg_cfg.get("botToken") or "").strip()
    chat_id = str(tg_cfg.get("chatId") or "").strip()
    if not token or not chat_id:
        return False, "Telegram Bot Token 或 Chat ID 为空"
    api_base = str(tg_cfg.get("apiBaseUrl") or "https://api.telegram.org").strip().rstrip("/")
    if not api_base.lower().startswith("http://") and not api_base.lower().startswith("https://"):
        api_base = "https://" + api_base
    url = "%s/bot%s/sendMessage" % (api_base, token)
    text = (title + ("\n\n" + message if message else ""))[:4096]
    payload: Dict[str, Any] = {
        "chat_id": chat_id,
        "text": text,
        "disable_web_page_preview": True,
        "disable_notification": bool(tg_cfg.get("disableNotification", False)),
    }
    thread_id = tg_cfg.get("messageThreadId")
    if isinstance(thread_id, int) and thread_id > 0:
        payload["message_thread_id"] = thread_id
    if checkout_url and (checkout_url.lower().startswith("http://") or checkout_url.lower().startswith("https://")):
        payload["reply_markup"] = {
            "inline_keyboard": [[{"text": "🚀 立即直达下单", "url": checkout_url}]]
        }
    try:
        code, body = http_post_json(url, payload)
    except Exception as err:
        return False, "Telegram 请求异常: %s" % str(err)[:120]
    if code != 200:
        return False, "Telegram HTTP %d: %s" % (code, body[:120])
    try:
        parsed = json.loads(body)
        if parsed.get("ok") is False:
            return False, "Telegram API 错误: %s" % str(parsed.get("description") or body[:120])
    except Exception:
        pass
    return True, "ok"


def send_bark_message(bark_cfg: Dict[str, Any], title: str, message: str, checkout_url: Optional[str]) -> Tuple[bool, str]:
    server_url = str(bark_cfg.get("serverUrl") or "https://api.day.app").strip().rstrip("/")
    if server_url.lower().endswith("/push"):
        server_url = server_url[:-5].rstrip("/")
    device_key = str(bark_cfg.get("deviceKey") or "").strip()
    if not server_url or not device_key:
        return False, "Bark 服务地址或 Device Key 为空"
    payload: Dict[str, Any] = {
        "device_key": device_key,
        "title": title[:256],
        "body": (message or title)[:3500],
        "group": str(bark_cfg.get("group") or "Anode").strip() or "Anode",
        "isArchive": 1 if bark_cfg.get("isArchive", True) else 0,
    }
    sound = str(bark_cfg.get("sound") or "").strip()
    if sound:
        payload["sound"] = sound
    if checkout_url and (checkout_url.lower().startswith("http://") or checkout_url.lower().startswith("https://")):
        payload["url"] = checkout_url
    try:
        code, body = http_post_json(server_url + "/push", payload)
    except Exception as err:
        return False, "Bark 请求异常: %s" % str(err)[:120]
    if code != 200:
        return False, "Bark HTTP %d: %s" % (code, body[:120])
    try:
        parsed = json.loads(body)
        bark_code = parsed.get("code")
        if isinstance(bark_code, int) and bark_code != 200:
            return False, "Bark API 错误 (%d): %s" % (bark_code, str(parsed.get("message") or body[:120]))
    except Exception:
        pass
    return True, "ok"


def send_webhook_message(
    wh_cfg: Dict[str, Any],
    event_key: str,
    title: str,
    message: str,
    checkout_url: Optional[str],
    details: Dict[str, Any],
    server_alias: str,
) -> Tuple[bool, str]:
    url = str(wh_cfg.get("url") or "").strip()
    if not url:
        return False, "Webhook URL 为空"
    payload: Dict[str, Any] = {
        "event": event_key,
        "category": "RESTOCK_AVAILABLE",
        "title": title,
        "message": message,
        "timestamp": now_millis(),
        "serverAlias": server_alias,
        "details": details,
    }
    if checkout_url and (checkout_url.lower().startswith("http://") or checkout_url.lower().startswith("https://")):
        payload["url"] = checkout_url
    raw_json = json.dumps(payload, ensure_ascii=False)
    headers: Dict[str, str] = {"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"}
    custom_headers = wh_cfg.get("customHeaders")
    if isinstance(custom_headers, dict):
        for k, v in custom_headers.items():
            ck = str(k).replace("\r", "").replace("\n", "").strip()
            cv = str(v).replace("\r", "").replace("\n", "").strip()
            if ck and cv and ck.lower() not in RESERVED_WEBHOOK_HEADERS:
                headers[ck] = cv
    secret_val = str(wh_cfg.get("secretValue") or "").replace("\r", "").replace("\n", "").strip()
    if secret_val:
        sec_hdr = str(wh_cfg.get("secretHeaderName") or "X-Anode-Secret").replace("\r", "").replace("\n", "").strip()
        if not sec_hdr or sec_hdr.lower() in RESERVED_WEBHOOK_HEADERS or sec_hdr.lower() == "x-anode-signature":
            sec_hdr = "X-Anode-Secret"
        headers[sec_hdr] = secret_val
        sig = hmac.new(secret_val.encode("utf-8"), raw_json.encode("utf-8"), hashlib.sha256).hexdigest()
        headers["X-Anode-Signature"] = "sha256=" + sig
    req = urllib.request.Request(url, data=raw_json.encode("utf-8"), method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=15.0) as resp:
            code = getattr(resp, "status", 200)
            body = decode_http_bytes(resp.read(65536), resp.headers)
    except urllib.error.HTTPError as err:
        return False, "Webhook HTTP %d" % err.code
    except Exception as err:
        return False, "Webhook 请求异常: %s" % str(err)[:120]
    if 200 <= code < 300:
        return True, "ok"
    return False, "Webhook HTTP %d: %s" % (code, body[:120])


def dispatch_push_all(
    config: Dict[str, Any],
    event_key: str,
    title: str,
    message: str,
    checkout_url: Optional[str],
    details: Dict[str, Any],
) -> Tuple[int, List[str]]:
    channels = config.get("pushChannels") or {}
    alias = str(config.get("serverAlias") or "").strip()
    attempted = 0
    errors: List[str] = []

    tg = channels.get("telegram") or {}
    if tg.get("enabled"):
        attempted += 1
        ok, info = send_telegram_message(tg, title, message, checkout_url)
        if not ok:
            errors.append(info)

    bark = channels.get("bark") or {}
    if bark.get("enabled"):
        attempted += 1
        ok, info = send_bark_message(bark, title, message, checkout_url)
        if not ok:
            errors.append(info)

    wh = channels.get("webhook") or {}
    if wh.get("enabled"):
        attempted += 1
        ok, info = send_webhook_message(wh, event_key, title, message, checkout_url, details, alias)
        if not ok:
            errors.append(info)

    return attempted, errors


def build_default_state(existing: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    now = now_millis()
    base = dict(existing) if isinstance(existing, dict) else {}
    watches = base.get("watches")
    if not isinstance(watches, dict):
        watches = {}
    cf_cache = base.get("_cfProtectedHosts")
    if not isinstance(cf_cache, dict):
        cf_cache = {}
    return {
        "scriptVersion": SCRIPT_VERSION,
        "daemonPid": base.get("daemonPid"),
        "startedAtEpochMillis": int(base.get("startedAtEpochMillis") or now),
        "lastHeartbeatEpochMillis": int(base.get("lastHeartbeatEpochMillis") or now),
        "totalChecksCount": int(base.get("totalChecksCount") or 0),
        "watches": watches,
        "_cfProtectedHosts": cf_cache,
        "_lastDigestSentEpochMillis": int(base.get("_lastDigestSentEpochMillis") or now),
    }


def save_state(state_path: str, state: Dict[str, Any]) -> None:
    state["scriptVersion"] = SCRIPT_VERSION
    state["lastHeartbeatEpochMillis"] = now_millis()
    atomic_write_text(state_path, json.dumps(state, ensure_ascii=False, indent=2), mode=0o600)


def check_single_watch(
    base_dir: str,
    config: Dict[str, Any],
    state: Dict[str, Any],
    watch: Dict[str, Any],
) -> Tuple[float, bool]:
    watch_id = str(watch.get("id") or "")
    title = str(watch.get("title") or "").strip()
    raw_url = str(watch.get("rawUrl") or "")
    resolved_order_url = str(watch.get("resolvedOrderUrl") or resolve_order_url(raw_url))
    custom_in = str(watch.get("customInStockKeyword") or "")
    custom_out = str(watch.get("customOutOfStockKeyword") or "")
    base_interval = max(MIN_POLL_INTERVAL_SECONDS, int(watch.get("pollIntervalSeconds") or 60))
    jitter_ratio = max(0.0, min(0.5, float(config.get("jitterRatio", 0.15))))
    max_backoff = max(1, int(config.get("maxBackoffMultiplier") or 16))
    block_threshold = max(0, int(config.get("consecutiveBlockAlertThreshold", 5)))
    alias = str(config.get("serverAlias") or "").strip()

    cf_cache = state.setdefault("_cfProtectedHosts", {})
    analysis = analyze_url(
        raw_url=raw_url,
        custom_in_kw=custom_in,
        custom_out_kw=custom_out,
        fs_cfg=config.get("flareSolverr") or {},
        cf_cache=cf_cache,
    )

    watches_map = state.setdefault("watches", {})
    prev = watches_map.get(watch_id)
    if not isinstance(prev, dict):
        prev = {}

    prev_status = str(prev.get("stockStatus") or "UNKNOWN")
    new_status = str(analysis["stockStatus"])
    checked_at = int(analysis["checkedAtEpochMillis"])
    was_armed = bool(prev.get("alertWaveArmed", False)) or (prev_status == "OUT_OF_STOCK")
    is_new_wave = (new_status == "IN_STOCK") and was_armed

    if new_status == "OUT_OF_STOCK":
        next_armed = True
    elif new_status == "IN_STOCK":
        next_armed = False
    else:
        next_armed = was_armed

    is_block = bool(analysis.get("_isBlock", False))
    prev_errors = int(prev.get("consecutiveErrors") or 0)
    prev_blocks = int(prev.get("consecutiveBlocks") or 0)
    prev_block_alerted = bool(prev.get("_blockAlertSent", False))

    if new_status == "CHECK_ERROR":
        next_errors = prev_errors + 1
    else:
        next_errors = 0

    if is_block:
        next_blocks = prev_blocks + 1
        next_backoff = min(max_backoff, 2 ** min(next_blocks, 10))
        next_block_alerted = prev_block_alerted
    elif new_status != "CHECK_ERROR":
        next_blocks = 0
        next_backoff = 1
        next_block_alerted = False
    else:
        next_blocks = prev_blocks
        next_backoff = max(1, int(prev.get("currentBackoffMultiplier") or 1))
        next_block_alerted = prev_block_alerted

    effective_title = title or str(analysis.get("detectedTitle") or "VPS 商品监控")
    effective_panel = str(analysis.get("panelType") or watch.get("panelType") or "GENERIC")
    if effective_panel == "GENERIC" and watch.get("panelType") and watch.get("panelType") != "GENERIC":
        effective_panel = str(watch.get("panelType"))
    effective_price = str(watch.get("priceHint") or "").strip() or str(analysis.get("detectedPriceHint") or "")
    last_restocked = checked_at if is_new_wave else int(prev.get("lastRestockedEpochMillis") or 0)
    err_msg = (analysis.get("errorMessage") or analysis.get("matchedSignal")) if new_status == "CHECK_ERROR" else None

    if is_new_wave:
        event_obj = {
            "id": str(uuid.uuid4()),
            "watchItemId": watch_id,
            "watchTitle": effective_title,
            "resolvedOrderUrl": resolved_order_url,
            "panelType": effective_panel,
            "priceHint": effective_price,
            "evidenceSummary": str(analysis.get("matchedSignal") or ""),
            "detectedAtEpochMillis": checked_at,
            "sourceTopicId": watch.get("sourceTopicId"),
        }
        append_event_atomic(os.path.join(base_dir, "events.jsonl"), event_obj)
        panel_label = PANEL_DISPLAY_NAMES.get(effective_panel, effective_panel)
        msg_lines = []
        if alias:
            msg_lines.append("托管主机：%s" % alias)
        if panel_label:
            msg_lines.append("面板类型：%s" % panel_label)
        if effective_price:
            msg_lines.append("参考价格：%s" % effective_price)
        if analysis.get("matchedSignal"):
            msg_lines.append("信号：%s" % analysis["matchedSignal"])
        if resolved_order_url:
            msg_lines.append("下单链接：%s" % resolved_order_url)
        _, push_errs = dispatch_push_all(
            config=config,
            event_key="restock_available",
            title="🛒 补货有货：%s" % effective_title,
            message="\n".join(msg_lines),
            checkout_url=resolved_order_url,
            details=event_obj,
        )
        if push_errs:
            log_line(base_dir, "push errors for %s: %s" % (watch_id, "; ".join(push_errs)))

    if is_block and block_threshold > 0 and next_blocks == block_threshold and not next_block_alerted:
        next_block_alerted = True
        eff_wait = min(MAX_BACKOFF_INTERVAL_SECONDS, base_interval * next_backoff)
        block_msg_lines = []
        if alias:
            block_msg_lines.append("托管主机：%s" % alias)
        block_msg_lines.append("监控商品：%s" % effective_title)
        block_msg_lines.append("连续拦截次数：%d 次（已自动退避至约 %d 秒）" % (next_blocks, eff_wait))
        if err_msg:
            block_msg_lines.append("最近错误：%s" % err_msg)
        block_msg_lines.append("建议：适当调大轮询间隔或在托管配置中启用本机回环 FlareSolverr。")
        dispatch_push_all(
            config=config,
            event_key="restock_block_alert",
            title="⚠️ 补货监控触发防封退避：%s" % effective_title,
            message="\n".join(block_msg_lines),
            checkout_url=resolved_order_url,
            details={
                "watchId": watch_id,
                "watchTitle": effective_title,
                "consecutiveBlocks": next_blocks,
                "backoffMultiplier": next_backoff,
                "lastError": err_msg,
            },
        )

    watches_map[watch_id] = {
        "watchId": watch_id,
        "stockStatus": new_status,
        "alertWaveArmed": next_armed,
        "lastCheckedEpochMillis": checked_at,
        "lastRestockedEpochMillis": last_restocked,
        "consecutiveErrors": next_errors,
        "consecutiveBlocks": next_blocks,
        "currentBackoffMultiplier": next_backoff,
        "lastErrorMessage": err_msg,
        "lastEvidenceSummary": str(analysis.get("matchedSignal") or ""),
        "_blockAlertSent": next_block_alerted,
    }
    state["totalChecksCount"] = int(state.get("totalChecksCount") or 0) + 1

    eff_interval = min(MAX_BACKOFF_INTERVAL_SECONDS, base_interval * next_backoff)
    jitter_factor = random.uniform(1.0 - jitter_ratio, 1.0 + jitter_ratio)
    next_delay = max(1.0, eff_interval * jitter_factor)
    return next_delay, is_new_wave


def maybe_send_heartbeat_digest(base_dir: str, config: Dict[str, Any], state: Dict[str, Any]) -> None:
    mode = str(config.get("heartbeatMode") or "OFF").upper()
    if mode not in ("DAILY", "WEEKLY"):
        return
    interval_ms = (24 * 3600 * 1000) if mode == "DAILY" else (7 * 24 * 3600 * 1000)
    now = now_millis()
    last_sent = int(state.get("_lastDigestSentEpochMillis") or state.get("startedAtEpochMillis") or now)
    if (now - last_sent) < interval_ms:
        return
    watches_cfg = [w for w in (config.get("watches") or []) if isinstance(w, dict) and w.get("isEnabled", True)]
    w_states = state.get("watches") or {}
    in_stock = sum(1 for w in watches_cfg if (w_states.get(w.get("id")) or {}).get("stockStatus") == "IN_STOCK")
    oos = sum(1 for w in watches_cfg if (w_states.get(w.get("id")) or {}).get("stockStatus") == "OUT_OF_STOCK")
    errs = sum(1 for w in watches_cfg if (w_states.get(w.get("id")) or {}).get("stockStatus") == "CHECK_ERROR")
    alias = str(config.get("serverAlias") or "VPS").strip()
    label = "每日存活日报" if mode == "DAILY" else "每周存活周报"
    msg = (
        "托管主机：%s\n"
        "启用监控：%d 项（有货 %d · 缺货蹲守 %d · 异常 %d）\n"
        "累计巡检：%d 次"
    ) % (alias, len(watches_cfg), in_stock, oos, errs, int(state.get("totalChecksCount") or 0))
    dispatch_push_all(
        config=config,
        event_key="restock_heartbeat",
        title="💓 Anode 云端补货%s" % label,
        message=msg,
        checkout_url=None,
        details={
            "mode": mode,
            "enabledWatches": len(watches_cfg),
            "inStock": in_stock,
            "outOfStock": oos,
            "errors": errs,
            "totalChecksCount": int(state.get("totalChecksCount") or 0),
        },
    )
    state["_lastDigestSentEpochMillis"] = now
    log_line(base_dir, "sent heartbeat digest (%s)" % mode)


def is_our_daemon_pid(pid: int) -> bool:
    if pid <= 1:
        return False
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        pass
    except OSError:
        return False

    proc_cmd = "/proc/%d/cmdline" % pid
    proc_stat = "/proc/%d/stat" % pid
    if os.path.exists("/proc"):
        try:
            if os.path.isfile(proc_stat):
                with open(proc_stat, "r", encoding="utf-8", errors="ignore") as fh:
                    raw_stat = fh.read()
                rp = raw_stat.rfind(")")
                if rp >= 0:
                    fields = raw_stat[rp + 1:].strip().split()
                    if fields and fields[0] in ("Z", "X", "x"):
                        return False
            if os.path.isfile(proc_cmd):
                with open(proc_cmd, "rb") as fh:
                    cmd = fh.read().replace(b"\x00", b" ").decode("utf-8", errors="ignore")
                return "anode_restockd.py" in cmd
        except OSError:
            return False
    try:
        res = subprocess.run(
            ["ps", "-p", str(pid), "-o", "stat=,args="],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=3,
            check=False,
        )
        out = res.stdout.decode("utf-8", errors="ignore").strip()
        if not out:
            return False
        first_tok = out.split()[0]
        if first_tok.startswith("Z") or first_tok.startswith("X"):
            return False
        return "anode_restockd.py" in out
    except Exception:
        return False


def run_watchdog(base_dir: str) -> int:
    pid_path = os.path.join(base_dir, "daemon.pid")
    state_path = os.path.join(base_dir, "state.json")
    candidate_pids: List[int] = []
    if os.path.isfile(pid_path):
        try:
            with open(pid_path, "r", encoding="utf-8") as fh:
                raw = fh.read().strip()
            if raw.isdigit():
                candidate_pids.append(int(raw))
        except OSError:
            pass
    st = load_json_file(state_path)
    if st and isinstance(st.get("daemonPid"), int):
        candidate_pids.append(int(st["daemonPid"]))

    for pid in candidate_pids:
        if is_our_daemon_pid(pid):
            return 0

    log_path = os.path.join(base_dir, "daemon.log")
    with open(log_path, "a", encoding="utf-8") as log_fh:
        try:
            os.chmod(log_path, 0o600)
        except OSError:
            pass
        proc = subprocess.Popen(
            [sys.executable, os.path.abspath(__file__), "--dir", base_dir, "--daemon"],
            stdin=subprocess.DEVNULL,
            stdout=log_fh,
            stderr=log_fh,
            start_new_session=True,
            close_fds=True,
        )
    time.sleep(0.25)
    if proc.poll() is not None and proc.returncode != 0:
        return int(proc.returncode)
    return 0


def run_once(base_dir: str, config_path: str) -> int:
    config = load_json_file(config_path)
    if config is None:
        sys.stderr.write("config.json not found or invalid: %s\n" % config_path)
        return 1
    state_path = os.path.join(base_dir, "state.json")
    state = build_default_state(load_json_file(state_path))
    watches = [w for w in (config.get("watches") or []) if isinstance(w, dict) and w.get("isEnabled", True)]
    for watch in watches:
        try:
            check_single_watch(base_dir, config, state, watch)
        except Exception as err:
            log_line(base_dir, "once check error: %s" % err)
    maybe_send_heartbeat_digest(base_dir, config, state)
    save_state(state_path, state)
    return 0


def run_daemon(base_dir: str, config_path: str) -> int:
    lock_path = os.path.join(base_dir, "daemon.lock")
    lock_fh = open(lock_path, "w")
    try:
        os.chmod(lock_path, 0o600)
    except OSError:
        pass
    try:
        fcntl.flock(lock_fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except (BlockingIOError, OSError):
        lock_fh.close()
        return 0

    pid_path = os.path.join(base_dir, "daemon.pid")
    state_path = os.path.join(base_dir, "state.json")
    atomic_write_text(pid_path, "%d\n" % os.getpid(), mode=0o600)

    stop_flag = [False]
    reload_flag = [True]

    def on_stop(_sig: int, _frame: Any) -> None:
        stop_flag[0] = True

    def on_reload(_sig: int, _frame: Any) -> None:
        reload_flag[0] = True

    signal.signal(signal.SIGTERM, on_stop)
    signal.signal(signal.SIGINT, on_stop)
    if hasattr(signal, "SIGHUP"):
        signal.signal(signal.SIGHUP, on_reload)

    state = build_default_state(load_json_file(state_path))
    state["daemonPid"] = os.getpid()
    state["startedAtEpochMillis"] = now_millis()
    save_state(state_path, state)

    config: Dict[str, Any] = {}
    last_cfg_sig: Optional[Tuple[int, int]] = None
    next_due_mono: Dict[str, float] = {}
    watch_cfg_sigs: Dict[str, Tuple[Any, ...]] = {}
    last_heartbeat_mono = time.monotonic()

    log_line(base_dir, "daemon started (pid=%d, version=%d)" % (os.getpid(), SCRIPT_VERSION))

    try:
        while not stop_flag[0]:
            try:
                st_cfg = os.stat(config_path)
                cfg_sig = (getattr(st_cfg, "st_mtime_ns", int(st_cfg.st_mtime * 1e9)), st_cfg.st_size)
            except OSError:
                cfg_sig = None

            if reload_flag[0] or (cfg_sig is not None and cfg_sig != last_cfg_sig):
                reload_flag[0] = False
                loaded = load_json_file(config_path)
                if loaded is not None:
                    config = loaded
                    last_cfg_sig = cfg_sig
                    try:
                        os.chmod(config_path, 0o600)
                    except OSError:
                        pass
                    active_ids: Set[str] = set()
                    for w in (config.get("watches") or []):
                        if not isinstance(w, dict) or not w.get("id"):
                            continue
                        wid = str(w.get("id"))
                        active_ids.add(wid)
                        sig = (
                            w.get("rawUrl"),
                            w.get("pollIntervalSeconds"),
                            w.get("customInStockKeyword"),
                            w.get("customOutOfStockKeyword"),
                            w.get("isEnabled", True),
                        )
                        if watch_cfg_sigs.get(wid) != sig:
                            watch_cfg_sigs[wid] = sig
                            next_due_mono[wid] = 0.0
                    for stale_id in list(next_due_mono.keys()):
                        if stale_id not in active_ids:
                            next_due_mono.pop(stale_id, None)
                            watch_cfg_sigs.pop(stale_id, None)
                    log_line(base_dir, "loaded config (%d watches)" % len(active_ids))

            now_m = time.monotonic()
            watches = [w for w in (config.get("watches") or []) if isinstance(w, dict) and w.get("isEnabled", True)]
            state_dirty = False
            for watch in watches:
                if stop_flag[0]:
                    break
                wid = str(watch.get("id") or "")
                if not wid:
                    continue
                due = next_due_mono.get(wid, 0.0)
                if now_m >= due:
                    try:
                        delay_sec, _ = check_single_watch(base_dir, config, state, watch)
                        next_due_mono[wid] = time.monotonic() + delay_sec
                        state_dirty = True
                    except Exception as err:
                        log_line(base_dir, "check failed for %s: %s" % (wid, err))
                        next_due_mono[wid] = time.monotonic() + 30.0

            maybe_send_heartbeat_digest(base_dir, config, state)
            if state_dirty or (time.monotonic() - last_heartbeat_mono) >= 15.0:
                state["daemonPid"] = os.getpid()
                save_state(state_path, state)
                last_heartbeat_mono = time.monotonic()

            for _ in range(5):
                if stop_flag[0] or reload_flag[0]:
                    break
                time.sleep(0.2)
    finally:
        state["daemonPid"] = None
        try:
            save_state(state_path, state)
        except Exception:
            pass
        try:
            if os.path.isfile(pid_path):
                with open(pid_path, "r", encoding="utf-8") as fh:
                    if fh.read().strip() == str(os.getpid()):
                        os.unlink(pid_path)
        except OSError:
            pass
        try:
            fcntl.flock(lock_fh.fileno(), fcntl.LOCK_UN)
            lock_fh.close()
        except OSError:
            pass
        log_line(base_dir, "daemon stopped cleanly")
    return 0


def run_probe_url(b64_payload: str) -> int:
    try:
        raw_json = base64.b64decode(b64_payload.encode("ascii")).decode("utf-8")
        req = json.loads(raw_json)
        if not isinstance(req, dict):
            raise ValueError("probe payload must be a JSON object")
    except Exception as err:
        sys.stderr.write("Invalid --probe-url payload: %s\n" % err)
        return 2

    res = analyze_url(
        raw_url=str(req.get("rawUrl") or ""),
        custom_in_kw=str(req.get("customInStockKeyword") or ""),
        custom_out_kw=str(req.get("customOutOfStockKeyword") or ""),
        fs_cfg=req.get("flareSolverr") if isinstance(req.get("flareSolverr"), dict) else None,
        cf_cache=None,
    )
    public_res = {k: v for k, v in res.items() if not k.startswith("_")}
    sys.stdout.write(json.dumps(public_res, ensure_ascii=False))
    sys.stdout.flush()
    return 0


def run_test_push(config_path: str) -> int:
    config = load_json_file(config_path)
    if config is None:
        sys.stdout.write("配置文件不存在或格式无效")
        return 1
    alias = str(config.get("serverAlias") or "云端 VPS").strip()
    watches_count = len([w for w in (config.get("watches") or []) if isinstance(w, dict) and w.get("isEnabled", True)])
    ts_str = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")
    attempted, errors = dispatch_push_all(
        config=config,
        event_key="restock_test",
        title="🧪 Anode 云端补货监控测试推送",
        message="托管主机：%s\n当前启用监控：%d 项\n测试时间：%s\n如果您看到这条消息，说明云端小鸡直推通道工作正常！" % (alias, watches_count, ts_str),
        checkout_url="https://www.nodeseek.com",
        details={"serverAlias": alias, "enabledWatches": watches_count, "test": True},
    )
    if attempted == 0:
        sys.stdout.write("未启用任何推送通道（Telegram / Bark / Webhook）")
        return 1
    if errors:
        sys.stdout.write("部分推送通道失败：" + "；".join(errors))
        return 1
    sys.stdout.write("已成功向 %d 个推送通道发送测试消息" % attempted)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Anode VPS Cloud Restock Monitor Daemon")
    parser.add_argument("--dir", dest="base_dir", default=os.environ.get("ANODE_RESTOCK_DIR", "~/.anode/restock"))
    parser.add_argument("--config", dest="config_path", default=None)
    parser.add_argument("--version", action="store_true")
    parser.add_argument("--daemon", action="store_true")
    parser.add_argument("--watchdog", action="store_true")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--probe-url", dest="probe_url", default=None)
    parser.add_argument("--test-push", action="store_true")
    args = parser.parse_args()

    if args.version:
        sys.stdout.write("%d\n" % SCRIPT_VERSION)
        return 0

    if args.probe_url is not None:
        return run_probe_url(args.probe_url)

    base_dir = ensure_base_dir(args.base_dir)
    config_path = args.config_path or os.path.join(base_dir, "config.json")

    if args.test_push:
        return run_test_push(config_path)
    if args.watchdog:
        return run_watchdog(base_dir)
    if args.once:
        return run_once(base_dir, config_path)
    if args.daemon:
        return run_daemon(base_dir, config_path)

    parser.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
"""
}
