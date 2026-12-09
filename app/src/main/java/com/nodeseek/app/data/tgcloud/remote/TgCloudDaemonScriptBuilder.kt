package com.nodeseek.app.data.tgcloud.remote

import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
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
 * Generates the zero-dependency Python 3.8+ 24/7 VPS Telegram Cloud Monitor daemon
 * (`~/.anode/tg_monitor/anode_tg_monitord.py`) and POSIX-compatible shell scripts for
 * environment probing, `systemd`/`crontab` keep-alive installation, atomic config reload,
 * remote push testing, state/event pulling, and complete uninstall + credential wipe.
 *
 * Isolation & security guarantees:
 * - Strictly isolated under `~/.anode/tg_monitor/` with `anode-tg-monitor.service` and
 *   `# anode-tg-monitor-watchdog`, never colliding with `~/.anode/restock/` (`anode_restockd.py`).
 * - Python 3.8+ standard library ONLY, zero pip packages, zero inbound listening ports.
 * - Remote directory `~/.anode/tg_monitor` is `0700`; staged files (`config.json`, `state.json`,
 *   `events.jsonl`) are `0600` written atomically via temp file + `fsync` + `os.replace`.
 * - Non-SFTP staging uses GZIP + 76-col Base64 via single-quoted heredoc + SHA-256 verification
 *   with zero shell command-line secret interpolation.
 * - Strict non-bypass on NodeSeek: never uses FlareSolverr or challenge solvers; HTTP 401/403
 *   Cloudflare challenges trip module-level circuit breakers for `INBOX`/`RADAR_TRACKED` only.
 */
object TgCloudDaemonScriptBuilder {

    const val CURRENT_SCRIPT_VERSION: Int = 1

    const val REMOTE_BASE_DIR_REL: String = ".anode/tg_monitor"
    const val REMOTE_SCRIPT_NAME: String = "anode_tg_monitord.py"
    const val REMOTE_CONFIG_NAME: String = "config.json"
    const val REMOTE_STATE_NAME: String = "state.json"
    const val REMOTE_EVENTS_NAME: String = "events.jsonl"
    const val REMOTE_PID_NAME: String = "daemon.pid"
    const val REMOTE_TEST_CONFIG_NAME: String = ".test_push_config.json"

    const val SYSTEMD_SERVICE_NAME: String = "anode-tg-monitor.service"
    const val CRON_WATCHDOG_MARKER: String = "# anode-tg-monitor-watchdog"

    internal const val PROBE_MARKER_PREFIX: String = "__ANODE_TGCLOUD_PROBE__|"
    internal const val PREP_MARKER_PREFIX: String = "__ANODE_TGCLOUD_PREP__|"
    internal const val PULL_STATUS_MARKER_PREFIX: String = "__ANODE_TGCLOUD_PULL__|"
    internal const val STATE_B64_BEGIN_MARKER: String = "__ANODE_TGCLOUD_STATE_B64_BEGIN__"
    internal const val STATE_B64_END_MARKER: String = "__ANODE_TGCLOUD_STATE_B64_END__"
    internal const val EVENTS_B64_BEGIN_MARKER: String = "__ANODE_TGCLOUD_EVENTS_B64_BEGIN__"
    internal const val EVENTS_B64_END_MARKER: String = "__ANODE_TGCLOUD_EVENTS_B64_END__"
    internal const val PAYLOAD_HEREDOC_DELIMITER: String = "__ANODE_TGCLOUD_PAYLOAD__"
    internal const val TEST_PUSH_MARKER_PREFIX: String = "__ANODE_TGCLOUD_TEST_PUSH__|"

    private const val MAX_REMOTE_PULL_READ_BYTES: Int = 1024 * 1024
    private const val MAX_REMOTE_DECODED_BYTES: Int = 2 * 1024 * 1024
    private const val BASE64_WRAP_COLUMNS: Int = 76
    private val SAFE_STAGED_FILENAME_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
    private val SAFE_OCTAL_MODE_REGEX = Regex("""^[0-7]{3,4}$""")
    private val ANSI_ESCAPE_REGEX =
        Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[@-Z\\-_])""")

    private const val STOP_VERIFIED_PID_SHELL: String =
        """kill -TERM "${'$'}_pid" 2>/dev/null || true; _w=0; while [ "${'$'}_w" -lt 20 ] && kill -0 "${'$'}_pid" 2>/dev/null; do sleep 0.2 2>/dev/null || sleep 1; _w=$((_w + 1)); done; if kill -0 "${'$'}_pid" 2>/dev/null; then kill -KILL "${'$'}_pid" 2>/dev/null || true; sleep 0.2 2>/dev/null || sleep 1; fi"""

    class StagedRemoteFile(
        val fileName: String,
        val payloadBytes: ByteArray,
        val modeOctal: String = "600",
    )

    data class PullStatus(
        val daemonRunning: Boolean,
        val keepAliveModeLabel: String,
        val installedScriptVersion: Int? = null,
    )

    /**
     * Returns the complete Python 3.8+ standard-library-only `anode_tg_monitord.py` source.
     */
    fun buildPythonDaemonScript(): String = PYTHON_DAEMON_TEMPLATE

    /**
     * POSIX sh script probing Python 3.8+, privilege/sudo, systemd/user-systemd/crontab, curl,
     * RAM capacity, installed `anode_tg_monitord.py` version, live daemon status, and keep-alive mode.
     */
    fun buildEnvironmentProbeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
        buildProbeEmitSnippet(emitFullProbe = true),
    ).joinToString("\n")

    /**
     * POSIX sh status check executed during `pullStateAndEvents`.
     * When [includePayloads] is `true` (Panel Terminal / SFTP-less mode), also emits GZIP+Base64
     * `state.json` and incremental `events.jsonl` (`occurredAtEpochMillis > afterEpochMillis`).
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
     * Stages one or more files into `~/.anode/tg_monitor/` (`0700` dir, `0600` staged files) via
     * GZIP + 76-col Base64 single-quoted heredoc + SHA-256 verification + atomic `os.replace`.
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
            fd,tmp=tempfile.mkstemp(prefix=".anode_tg_stage_",dir=os.path.dirname(dst))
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
     * Ensures `~/.anode/tg_monitor` exists with `0700` permissions before SFTP uploads and emits
     * currently installed `SCRIPT_VERSION`.
     */
    fun buildPrepareDirectoryScript(): String = listOf(
        """mkdir -p "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL" && chmod 700 "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """_sv=""; if [ -f "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" ]; then _sv=$(sed -n 's/^SCRIPT_VERSION = \([0-9][0-9]*\).*/\1/p' "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" 2>/dev/null | head -n 1); fi""",
        """printf '%s\n' "${PREP_MARKER_PREFIX}script_ver=${'$'}_sv"""",
    ).joinToString("\n")

    fun parsePrepareScriptVersion(rawOutput: String): Int? {
        val kv = parseMarkerKeyValues(rawOutput, PREP_MARKER_PREFIX, pickLast = true) ?: return null
        return kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 }
    }

    /**
     * Atomically promotes staged `.tmp` files (`0700`/`0600`), configures `anode-tg-monitor.service`
     * (system or user systemd) or `# anode-tg-monitor-watchdog` crontab keep-alive, starts/restarts
     * `anode_tg_monitord.py`, and emits a fresh probe marker.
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
        parts += """remove_tg_monitor_cron() { if [ "${'$'}HAS_CRONTAB" -eq 1 ]; then _cur=$(crontab -l 2>/dev/null || true); _flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-tg-monitor-watchdog' || true); if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; fi; }"""
        parts += """stop_standalone_daemon() { if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null; then _cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); [ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); case "${'$'}_cmd" in *$REMOTE_SCRIPT_NAME*) $STOP_VERIFIED_PID_SHELL ;; esac; fi; fi; }"""
        parts += """INSTALLED_MODE="NONE""""
        // 1. System-level systemd service
        parts += """if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && { [ "${'$'}IS_ROOT" -eq 1 ] || [ "${'$'}SUDO_NP" -eq 1 ]; }; then """ +
            """stop_standalone_daemon; """ +
            """remove_tg_monitor_cron; """ +
            """UNIT_TMP="${'$'}BASE/.$SYSTEMD_SERVICE_NAME.tmp"; """ +
            """cat <<EOF > "${'$'}UNIT_TMP"
[Unit]
Description=Anode 24/7 Telegram Cloud Monitor Daemon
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
        // 2. User-level systemd service
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_USER_SYSTEMD" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """remove_tg_monitor_cron; """ +
            """mkdir -p "${'$'}HOME/.config/systemd/user"; """ +
            """cat <<EOF > "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME"
[Unit]
Description=Anode 24/7 Telegram Cloud Monitor Daemon (User)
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
        // 3. Crontab watchdog fallback
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_CRONTAB" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """_cur=$(crontab -l 2>/dev/null | grep -v 'anode-tg-monitor-watchdog' || true); """ +
            """_line1="@reboot ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """_line2="* * * * * ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """{ [ -n "${'$'}_cur" ] && printf '%s\n' "${'$'}_cur"; printf '%s\n%s\n' "${'$'}_line1" "${'$'}_line2"; } | crontab -; """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """INSTALLED_MODE="CRON_WATCHDOG"; """ +
            """fi"""
        // 4. Last-resort direct detached watchdog start
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ]; then """ +
            """stop_standalone_daemon; """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        parts += """sleep 0.4 2>/dev/null || sleep 1"""
        parts += buildProbeEmitSnippet(emitFullProbe = true)
        return parts.joinToString("\n")
    }

    /**
     * Atomically promotes staged `.config.json.tmp` -> `config.json` (`0600`), optionally promotes
     * upgraded `anode_tg_monitord.py`, and signals SIGHUP reload or clean restart.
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
            """case "${'$'}_cmd" in *$REMOTE_SCRIPT_NAME*) $nonSystemdPidAction ;; esac; """ +
            """fi; """ +
            """fi"""
        parts += """if [ "${'$'}RELOADED" -eq 0 ] && [ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] && command -v python3 >/dev/null 2>&1; then """ +
            """python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        return parts.joinToString("\n")
    }

    /**
     * Runs `--test-push` using a temporary `0600` config file and ALWAYS cleans up the temp file
     * via `trap` so credentials never linger on disk.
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
     * Completely stops and uninstalls ONLY `anode-tg-monitor.service`, strips ONLY
     * `# anode-tg-monitor-watchdog` crontab entries, terminates ONLY verified `anode_tg_monitord.py`
     * PIDs, and wipes ONLY `~/.anode/tg_monitor` (never touching `~/.anode/restock`).
     */
    fun buildUninstallAndWipeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        """export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u 2>/dev/null || echo 0)}"""",
        """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1""",
        """SUDO=""; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO="sudo -n"; fi""",
        """if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """${'$'}SUDO systemctl disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; """ +
            """${'$'}SUDO rm -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; """ +
            """${'$'}SUDO systemctl daemon-reload >/dev/null 2>&1 || true; """ +
            """fi""",
        """if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then """ +
            """systemctl --user disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; """ +
            """rm -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; """ +
            """systemctl --user daemon-reload >/dev/null 2>&1 || true; """ +
            """fi""",
        """if command -v crontab >/dev/null 2>&1; then """ +
            """_cur=$(crontab -l 2>/dev/null || true); """ +
            """if printf '%s\n' "${'$'}_cur" | grep -q 'anode-tg-monitor-watchdog'; then """ +
            """_flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-tg-monitor-watchdog' || true); """ +
            """if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; """ +
            """fi; """ +
            """fi""",
        """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then """ +
            """_pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); """ +
            """if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null; then """ +
            """_cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); """ +
            """[ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); """ +
            """case "${'$'}_cmd" in *$REMOTE_SCRIPT_NAME*) $STOP_VERIFIED_PID_SHELL ;; esac; """ +
            """fi; """ +
            """fi""",
        """rm -rf "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """rmdir "${'$'}HOME/.anode" 2>/dev/null || true""",
    ).joinToString("\n")

    fun parseEnvironmentProbeOutput(
        rawOutput: String,
        transportLabel: String = "",
    ): TgCloudEnvProbe? {
        val kv = parseMarkerKeyValues(rawOutput, PROBE_MARKER_PREFIX, pickLast = true) ?: return null
        return TgCloudEnvProbe(
            python3Available = kv["py_ok"] == "1",
            pythonVersion = kv["py_ver"].orEmpty().trim(),
            isRoot = kv["is_root"] == "1",
            hasSudoNoPasswd = kv["sudo_np"] == "1",
            hasSystemd = kv["systemd"] == "1",
            hasUserSystemd = kv["user_systemd"] == "1",
            hasCrontab = kv["crontab"] == "1",
            hasCurl = kv["curl"] == "1",
            totalMemoryMb = kv["mem_total"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            availableMemoryMb = kv["mem_avail"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
            isDaemonRunning = kv["running"] == "1",
            keepAliveModeLabel = formatKeepAliveBadge(kv["keep_alive"]),
            transportLabel = transportLabel,
        )
    }

    fun parsePullStatusOutput(rawOutput: String): PullStatus? {
        val kv = parseMarkerKeyValues(rawOutput, PULL_STATUS_MARKER_PREFIX, pickLast = true) ?: return null
        return PullStatus(
            daemonRunning = kv["running"] == "1",
            keepAliveModeLabel = formatKeepAliveBadge(kv["keep_alive"]),
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
        )
    }

    fun parseTestPushOutput(rawOutput: String): Pair<Boolean, String>? {
        val kv = parseMarkerKeyValues(rawOutput, TEST_PUSH_MARKER_PREFIX, pickLast = true) ?: return null
        return (kv["ok"] == "1") to kv["detail"].orEmpty()
    }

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

    internal fun stripAnsi(raw: String): String = ANSI_ESCAPE_REGEX.replace(raw, "")

    internal fun formatKeepAliveBadge(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
        "SYSTEMD_SYSTEM" -> "systemd"
        "SYSTEMD_USER" -> "systemd --user"
        "CRON_WATCHDOG" -> "cron"
        else -> ""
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
            """KEEP_ALIVE="NONE"; RUNNING=0""",
            """if [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ]; then KEEP_ALIVE="SYSTEMD_SYSTEM"; if command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then RUNNING=1; fi; """ +
                """elif [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then KEEP_ALIVE="SYSTEMD_USER"; if command -v systemctl >/dev/null 2>&1 && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then RUNNING=1; fi; """ +
                """elif command -v crontab >/dev/null 2>&1 && crontab -l 2>/dev/null | grep -q 'anode-tg-monitor-watchdog'; then KEEP_ALIVE="CRON_WATCHDOG"; fi""",
            """if [ "${'$'}RUNNING" -eq 0 ] && [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then """ +
                """_pid=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); """ +
                """if [ -n "${'$'}_pid" ] && [ "${'$'}_pid" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_pid" 2>/dev/null; then """ +
                """_cmd=""; [ -r "/proc/${'$'}_pid/cmdline" ] && _cmd=$(tr '\000' ' ' < "/proc/${'$'}_pid/cmdline" 2>/dev/null || true); """ +
                """[ -z "${'$'}_cmd" ] && command -v ps >/dev/null 2>&1 && _cmd=$(ps -p "${'$'}_pid" -o args= 2>/dev/null || true); """ +
                """case "${'$'}_cmd" in *$REMOTE_SCRIPT_NAME*) RUNNING=1 ;; esac; """ +
                """fi; """ +
                """fi""",
        )
        if (!emitFullProbe) {
            lines += """printf '%s\n' "${PULL_STATUS_MARKER_PREFIX}running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE|script_ver=${'$'}SCRIPT_VER""""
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
            """HAS_SYSTEMD=0; if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then HAS_SYSTEMD=1; fi""",
            """HAS_USER_SYSTEMD=0; if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && systemctl --user show-environment >/dev/null 2>&1; then HAS_USER_SYSTEMD=1; fi""",
            """HAS_CRONTAB=0; command -v crontab >/dev/null 2>&1 && HAS_CRONTAB=1""",
            """HAS_CURL=0; command -v curl >/dev/null 2>&1 && HAS_CURL=1""",
            """MEM_TOTAL=0; MEM_AVAIL=0; if [ -r /proc/meminfo ]; then """ +
                """MEM_TOTAL=$(awk '/^MemTotal:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); """ +
                """MEM_AVAIL=$(awk '/^MemAvailable:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); """ +
                """if [ -z "${'$'}MEM_AVAIL" ] || [ "${'$'}MEM_AVAIL" = "0" ]; then MEM_AVAIL=$(awk '/^MemFree:/ {print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 0); fi; """ +
                """fi""",
            """printf '%s\n' "${PROBE_MARKER_PREFIX}py_ok=${'$'}PY_OK|py_ver=${'$'}PY_VER|is_root=${'$'}IS_ROOT|sudo_np=${'$'}SUDO_NP|systemd=${'$'}HAS_SYSTEMD|user_systemd=${'$'}HAS_USER_SYSTEMD|crontab=${'$'}HAS_CRONTAB|curl=${'$'}HAS_CURL|mem_total=${'$'}MEM_TOTAL|mem_avail=${'$'}MEM_AVAIL|script_ver=${'$'}SCRIPT_VER|running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE"""",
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
             print("__ANODE_TGCLOUD_"+tag+"_B64_BEGIN__")
             for i in range(0,len(b),76):
              print(b[i:i+76])
             print("__ANODE_TGCLOUD_"+tag+"_B64_END__")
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
                if isinstance(obj,dict) and int(obj.get("occurredAtEpochMillis") or 0)>after_ms:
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
# Anode 24/7 VPS Telegram Cloud Monitor Daemon (Python 3.8+ Stdlib Only, Zero Inbound Ports)
SCRIPT_VERSION = $CURRENT_SCRIPT_VERSION

import argparse
import base64
import calendar
import datetime
import email.utils
import fcntl
import gzip
import hashlib
import hmac
import html
import http.client
import json
import os
import random
import re
import signal
import socket
import ssl
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from typing import Any, Dict, List, Optional, Set, Tuple

MAX_BODY_BYTES = 1500000
MAX_EVENTS_HISTORY = 500
MAX_REGEX_LENGTH = 160
MAX_REGEX_SCAN_CHARS = 2500
DEFAULT_HTTP_TIMEOUT = 15.0
PROBE_OFFLINE_THRESHOLD_MS = 180000
TRAFFIC_ALERT_THRESHOLD_RATIO = 0.80
TRAFFIC_ALERT_REARM_RATIO = 0.70
CN_TZ = datetime.timezone(datetime.timedelta(hours=8))

DEFAULT_USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
)

RESERVED_WEBHOOK_HEADERS = {"content-type", "content-length", "host"}

POLLING_TIERS: Dict[str, Dict[str, int]] = {
    "fast": {
        "INBOX": 25,
        "RADAR_KEYWORD": 15,
        "RADAR_TRACKED": 90,
        "FLEET_PROBE": 15,
        "ASSET_RENEWAL": 21600,
        "OVERSEAS_PROMO": 150,
        "COMMUNITY_ACTIVITY": 150,
        "SEEK_MAIL_OTP": 10,
    },
    "standard": {
        "INBOX": 45,
        "RADAR_KEYWORD": 30,
        "RADAR_TRACKED": 180,
        "FLEET_PROBE": 30,
        "ASSET_RENEWAL": 43200,
        "OVERSEAS_PROMO": 300,
        "COMMUNITY_ACTIVITY": 300,
        "SEEK_MAIL_OTP": 15,
    },
    "eco": {
        "INBOX": 90,
        "RADAR_KEYWORD": 60,
        "RADAR_TRACKED": 360,
        "FLEET_PROBE": 60,
        "ASSET_RENEWAL": 86400,
        "OVERSEAS_PROMO": 600,
        "COMMUNITY_ACTIVITY": 600,
        "SEEK_MAIL_OTP": 30,
    },
}

TIER_LABELS = {
    "fast": "极速模式",
    "standard": "标准均衡",
    "eco": "省流低频",
}

MODULE_ORDER = [
    "INBOX",
    "RADAR_KEYWORD",
    "RADAR_TRACKED",
    "FLEET_PROBE",
    "ASSET_RENEWAL",
    "OVERSEAS_PROMO",
    "COMMUNITY_ACTIVITY",
    "SEEK_MAIL_OTP",
]

MODULE_DISPLAY_NAMES = {
    "INBOX": "站内回复/@提及/私信",
    "RADAR_KEYWORD": "关键词雷达(RSS)",
    "RADAR_TRACKED": "关注帖追更",
    "FLEET_PROBE": "探针离线/恢复/流量",
    "ASSET_RENEWAL": "续费/RDAP/TLS证书",
    "OVERSEAS_PROMO": "海外促销情报(LET)",
    "COMMUNITY_ACTIVITY": "社区抽奖活动",
    "SEEK_MAIL_OTP": "Seek 邮箱验证码",
}

MODULE_STATUS_LABELS = {
    "DISABLED": "⚪ 未启用",
    "HEALTHY": "🟢 正常",
    "PAUSED_AUTH_EXPIRED": "🔴 Cookie过期暂停",
    "PAUSED_CF_CHALLENGE": "🟡 触发验证暂停",
    "ERROR_BACKOFF": "🟠 异常退避中",
}

DEFAULT_CATEGORY_NAMES = {
    "": "全部",
    "daily": "日常",
    "tech": "技术",
    "info": "情报",
    "review": "测评",
    "trade": "交易",
    "carpool": "拼车",
    "promotion": "推广",
    "life": "生活",
    "dev": "Dev",
    "photo-share": "贴图",
    "expose": "曝光",
    "inside": "内版",
    "meaningless": "无意义",
    "sandbox": "沙盒",
}
CATEGORY_NAME_TO_KEY = {v.lower(): k for k, v in DEFAULT_CATEGORY_NAMES.items() if k}

# ── Regex patterns ────────────────────────────────────────────────────────────
HTML_TAG_RE = re.compile(r"<[^>]+>")
WS_RE = re.compile(r"\s+")
POST_ID_RE = re.compile(r"/post-(\d+)(?:-\d+)?", re.IGNORECASE)
TEMP_SCRIPT_RE = re.compile(
    r"<script\b[^>]*\bid\s*=\s*[\"']temp-script[\"'][^>]*>(.*?)</script>",
    re.IGNORECASE | re.DOTALL,
)
EXCLUDE_SPLIT_RE = re.compile(r"[,，;；\n\r]+")
QUANTIFIED_BACKREF_RE = re.compile(
    r"(?<!\\)(?:\\\\)*\\[1-9]\d*\s*(?:[+*]|\{\s*\d+\s*(?:,\s*\d*)?\})"
)
UNBOUNDED_WILDCARD_RE = re.compile(r"(?<!\\)(?:\\\\)*\.\s*[+*]")
CF_CHALLENGE_MARKERS = (
    "just a moment",
    "cf-browser-verification",
    "challenges.cloudflare.com",
    "cf-turnstile",
    "checking your browser",
    "attention required! | cloudflare",
    "safeline",
    "sl-challenge",
)
AUTH_EXPIRED_MARKERS = (
    "未登录",
    "请先登录",
    "请登录",
    "unauthorized",
    "not logged in",
    "login required",
    "sign in required",
)

# ── Overseas (LET) quality filter regexes (mirroring OverseasOfferQualityFilter.kt) ──
LET_GENERIC_SUMMARY_RE = re.compile(
    r"^(?:来自\s+.+?\s+的\s+)?LowEndTalk\s+海外服务器与\s*VPS\s*促销情报"
)
LET_BUZZ_SPAM_RE = re.compile(
    r"(?:99\.9\d*%\s*uptime|high[\s\-]+powered\s+(?:cloud|dedicated|vps|servers?)|"
    r"\d+\+\s*locations?\s+world\s*wide|\b3\s*day\s+trial\b|instant\s+activation\s+24/7)",
    re.IGNORECASE,
)
LET_NON_SERVER_AD_RE = re.compile(
    r"(?:crypto\s+payment\s+gateway|conversion\s+to\s+usdt|nobody\s+needs\s+another\s+ssh\s+client|"
    r"web\s+hosting\s+control\s+panel|\bcontrol\s+panel\b.*\bfree\s+up\s+to\b|"
    r"unlock\s+netflix.*via\s+dns|\bjoin\s+the\s+reseller\s+program\b|"
    r"^\s*(?:\[?(?:wtb|help|question|req|request|outage|down)\]?(?:\s*[:：\]-])?\s|"
    r"looking\s+for\s+(?:a\s+)?(?:cheap\s+|reliable\s+)?vps\b|need\s+help\b|anyone\s+else\s+down\b))",
    re.IGNORECASE,
)
LET_PRICE_OR_DISCOUNT_RE = re.compile(
    r"(?:[\$€£¥]\s*\d|\d+(?:[.,]\d+)?\s*(?:€|[\$£]|usd|eur|gbp|rmb|元)|"
    r"/\s*(?:mo|yr|year|month|hour|hr)\b|\b\d+%\s*off\b|\bsave\s+\d+%|\b\d+%\s*(?:recurring|discount))",
    re.IGNORECASE,
)
LET_CONCRETE_SPEC_RE = re.compile(
    r"(?:\b\d+\s*(?:v?cpu|cores?|gb\s*(?:ram|ddr\d?|ssd|nvme|hdd)|tb\s*(?:ssd|hdd|nvme|bw|bandwidth|traffic)|"
    r"gbps|gbit|mbps)\b|\b\d+c\s*/?\s*\d+g\b|\bddr[45]\b|\bryzen\s*\d|\bepyc\s*\d|"
    r"\bxeon\s*(?:e\d|gold|silver)|\bv100\b|\bmi250\b)",
    re.IGNORECASE,
)
LET_HOSTING_IDENTITY_RE = re.compile(
    r"(?:\bvps\b|\bkvm\b|\blxc\b|\bdedicated(?:\s+server)?\b|\bbare\s+metal\b|\bcolocation\b|"
    r"\bcolos?\b|\bhosting\b|\bcloud\b|\bserver|\bipv[46]\b|\bepyc\b|\bryzen\b|\bxeon\b|"
    r"\bi[3579]\b|\bgpu\b|\bnvme\b|\bssd\b|\bstorage\b|\bunmetered\b|\bdeals?\b|"
    r"\bspecial\s*offers?\b|\boffers?\b|\bspecial\b|\bpromo\b|\bsales?\b|\bflash\s*sales?\b|"
    r"\bblack\s*friday\b|\bcyber\s*monday\b|\bgiveaways?\b|\brestock\b|独服|云主机|促销|特惠|大促|闪购|补货|优惠)",
    re.IGNORECASE,
)

# ── Community activity / lottery classifier (mirroring ActivityLotteryClassifier.kt) ──
URL_EXTRACT_RE = re.compile(
    r"https?://[^\s<>\"'\]\[()`*~\u3000-\u303F\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uFF00-\uFFEF]+",
    re.IGNORECASE,
)
TRAILING_URL_PUNCT = set(".,;:!?)]}>\"'*~。，；：！？、）】》")
FORUM_PRIMARY_HOSTS = {"nodeseek.com", "www.nodeseek.com", "m.nodeseek.com", "linux.do", "www.linux.do"}
FORUM_LOTTERY_PREFIXES = {"lucky", "lottery", "raffle"}
LOTTERY_SUBDOMAIN_LABELS = {"lucky", "lottery", "raffle", "choujiang"}
LOTTERY_PLATFORM_HOSTS = {
    "gleam.io", "www.gleam.io", "choujiang.org", "www.choujiang.org", "m.choujiang.org",
    "sweepwidget.com", "www.sweepwidget.com", "kingsumo.com", "www.kingsumo.com",
    "rafflecopter.com", "www.rafflecopter.com", "raffall.com", "www.raffall.com",
    "randompicker.com", "www.randompicker.com",
}
DRAW_TIME_QUERY_KEYS = (
    "time", "draw_time", "drawtime", "draw_at", "drawat", "end_time", "endtime", "end", "deadline",
)
TRACKING_QUERY_KEYS = {"ref", "from", "spm", "fbclid", "gclid", "share", "source"}
GIVEAWAY_ACTIVITY_RE = re.compile(
    r"(?:抽奖|抽送|免费送|送鸡|送小鸡|送一台|福利活动|楼层奖|白嫖|送出|giveaway|raffle|官方活动)",
    re.IGNORECASE,
)
ENDED_ACTIVITY_TITLE_RE = re.compile(r"(?:已开奖|已结束|已送出|抽奖结束|活动结束)", re.IGNORECASE)

# ── SeekMail OTP extractor (mirroring VerificationCodeExtractor.kt) ──
OTP_URL_RE = re.compile(r"(?:https?|ftp)://\S+|www\.\S+", re.IGNORECASE)
OTP_EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
OTP_HTML_ENTITY_RE = re.compile(r"&#x?[0-9A-Fa-f]+;")
OTP_HEX_COLOR_RE = re.compile(r"#[0-9A-Fa-f]{3,8}\b")
OTP_HEX_LIT_RE = re.compile(r"\b0x[0-9A-Fa-f]{4,16}\b", re.IGNORECASE)
OTP_UUID_RE = re.compile(r"\b[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\b")
OTP_IPV4_RE = re.compile(r"(?<![0-9.])(?:\d{1,3}\.){3}\d{1,3}(?:/\d{1,2})?(?::\d{1,5})?(?![0-9.])")
OTP_DATE_RE = re.compile(r"\b(?:\d{4}[-/.]\d{1,2}[-/.]\d{1,2}|\d{1,2}[-/.]\d{1,2}[-/.]\d{4})\b")
OTP_TIME_RE = re.compile(r"\b\d{1,2}:\d{2}(?::\d{2})?\b")
OTP_PHONE_RE = re.compile(r"(?<!\w)(?:\+\d{1,3}[-\s])?\d{3,4}-\d{4}(?!\w)")
OTP_KEYWORD_RE = re.compile(
    r"(?:验证码|校验码|动态码|安全码|登录码|确认码|一次性密码|认证码"
    r"|(?:verification|security|login|sign[\s-]?in|auth|authentication|confirmation|confirm|verify|activation|reset|access)\s+code"
    r"|pass\s?code|one[-\s]?time(?:\s+(?:password|passcode|code|pin))?"
    r"|\botp\b|\b2fa\b|\bpin\b|\bcode\s+is\b|\bcode\s*[:：=])",
    re.IGNORECASE,
)
OTP_CANDIDATE_RE = re.compile(r"(?:^|[^A-Za-z0-9#])([A-Z0-9]{4,8})(?=\Z|[^A-Za-z0-9])")
OTP_DIRECT_PREFIX_RE = re.compile(
    r"(?:验证码|校验码|动态码|安全码|登录码|确认码|一次性密码|认证码"
    r"|(?:verification|security|login|sign[\s-]?in|auth|authentication|confirmation|confirm|verify|activation|reset|access)\s+code"
    r"|pass\s?code|one[-\s]?time(?:\s+(?:password|passcode|code|pin))?|\botp\b|\b2fa\b|\bpin\b|\bcode)"
    r"(?:\s*(?:is|are|为|是|如下|[:：=]))*\s*[\[\]【】「」『』\"'“”‘’（(]*\s*\Z",
    re.IGNORECASE,
)
OTP_DIRECT_SUFFIX_RE = re.compile(
    r"^\s*(?:(?:is|are)\s+(?:your|the)(?:\s+(?:one[-\s]?time|verification|security|login|confirmation|2fa|otp))?\s*(?:code|pass\s?code|otp|pin)"
    r"|(?:是|为)(?:您的|你的)?\s*(?:验证码|校验码|动态码|安全码|登录码|确认码|一次性密码|认证码)"
    r"|[(（【\[]\s*(?:验证码|code|otp|2fa|pin)\s*[)）】\]])",
    re.IGNORECASE,
)
OTP_UNIT_SUFFIX_RE = re.compile(
    r"^\s*(?:秒|分钟|小时|天|年|月|日|元|块|刀|美元|美金|欧元|英镑|%|"
    r"(?:px|pt|em|rem|ms|kb|mb|gb|tb|gib|tib|mbps|gbps|seconds?|minutes?|hours?|days?|usd|eur|gbp|cny|rmb)\b)",
    re.IGNORECASE,
)
OTP_CURRENCY_PREFIX_RE = re.compile(
    r"(?:(?:HK|CA|AU|NT|US)[\$]|[\$€£¥￥₩₽]|(?:\b(?:USD|EUR|GBP|CNY|RMB|HKD|JPY)\s+))\s*\Z",
    re.IGNORECASE,
)
OTP_NON_REF_PREFIX_RE = re.compile(
    r"(?:\b(?:port|order|invoice|ticket|ref(?:erence)?|case|transaction|receipt|account|member|uid|user\s*id|pid|id|tel|phone|zip|http|status|error)"
    r"|端口(?:号)?|订单(?:号|编号)?|账单(?:号|编号)?|工单(?:号|编号)?|流水(?:号)?|编号|金额|价格)\s*(?:no\.?|number|id|#)?\s*[:：=#-]?\s*\Z",
    re.IGNORECASE,
)
OTP_SEGMENTED_RE = re.compile(
    r"(?:^|[^A-Za-z0-9#-])(?:[A-Z]-(\d{5,6})|(\d{3})[-\s](\d{3})|(\d{4})-(\d{4}))(?=\Z|[^A-Za-z0-9-])"
)
OTP_BLOCKED_TOKENS = {
    "UTF8", "UTF16", "UTF32", "BASE64", "SHA1", "SHA256", "SHA384", "SHA512", "MD5",
    "HTTP2", "HTTP3", "HTML4", "HTML5", "CSS3", "IPV4", "IPV6", "TLS1", "TLS12", "TLS13",
    "POP3", "IMAP4", "RFC822", "X509", "PKCS7", "PKCS8", "WIN32", "WIN64", "ARM64", "AMD64",
}

# ── Utilities & Atomic Storage ────────────────────────────────────────────────

def now_millis() -> int:
    return int(time.time() * 1000)


def today_cn_date() -> datetime.date:
    return datetime.datetime.now(CN_TZ).date()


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


_ACTIVE_REDACT_SECRETS: List[str] = []
_TG_BOT_TOKEN_URL_RE = re.compile(r"/bot\d+:[A-Za-z0-9_-]{8,}/")
_PROXY_USERINFO_RE = re.compile(r"://[^/\s:@]+:[^/\s@]+@")
_BEARER_TOKEN_RE = re.compile(r"(?i)\bBearer\s+\S+")


def _collect_secret_values(
    config: Optional[Dict[str, Any]] = None,
    state: Optional[Dict[str, Any]] = None,
) -> List[str]:
    vals: Set[str] = set()
    if isinstance(config, dict):
        ch = config.get("pushChannels") if isinstance(config.get("pushChannels"), dict) else {}
        tg = ch.get("telegram") if isinstance(ch.get("telegram"), dict) else {}
        bark = ch.get("bark") if isinstance(ch.get("bark"), dict) else {}
        wh = ch.get("webhook") if isinstance(ch.get("webhook"), dict) else {}
        for s in (
            tg.get("botToken"),
            bark.get("deviceKey"),
            wh.get("secretValue"),
        ):
            cs = str(s or "").strip()
            if len(cs) >= 4:
                vals.add(cs)
        wh_hdrs = wh.get("customHeaders")
        if isinstance(wh_hdrs, dict):
            for hv in wh_hdrs.values():
                cs = str(hv or "").strip()
                if len(cs) >= 4:
                    vals.add(cs)
        otp = config.get("seekMailOtpConfig") if isinstance(config.get("seekMailOtpConfig"), dict) else {}
        ok = str(otp.get("apiKey") or "").strip()
        if len(ok) >= 4:
            vals.add(ok)
        auth = config.get("nodeSeekAuth") if isinstance(config.get("nodeSeekAuth"), dict) else {}
        chdr = str(auth.get("cookieHeader") or "").strip()
        if len(chdr) >= 4:
            vals.add(chdr)
            for cv in parse_cookie_header_str(chdr).values():
                if len(cv) >= 4:
                    vals.add(cv)
        if isinstance(auth.get("cookies"), dict):
            for cv in auth["cookies"].values():
                cs = str(cv or "").strip()
                if len(cs) >= 4:
                    vals.add(cs)
        for panel in (config.get("probePanels") or []):
            if isinstance(panel, dict):
                pt = str(panel.get("apiToken") or "").strip()
                if len(pt) >= 4:
                    vals.add(pt)
        proxy = str(config.get("outboundProxyUrl") or "").strip()
        if proxy:
            try:
                pu = urllib.parse.urlparse(proxy)
                for ppart in (pu.username, pu.password):
                    if ppart:
                        for cand in (ppart, urllib.parse.unquote(ppart)):
                            if len(cand) >= 4:
                                vals.add(cand)
            except Exception:
                pass
    if isinstance(state, dict):
        rot = state.get("_rotatedNodeSeekCookies")
        if isinstance(rot, dict):
            for cv in rot.values():
                cs = str(cv or "").strip()
                if len(cs) >= 4:
                    vals.add(cs)
    return sorted(vals, key=len, reverse=True)


def set_active_redaction_context(
    config: Optional[Dict[str, Any]] = None,
    state: Optional[Dict[str, Any]] = None,
) -> None:
    global _ACTIVE_REDACT_SECRETS
    _ACTIVE_REDACT_SECRETS = _collect_secret_values(config, state)


def redact_secrets(
    text: Any,
    config: Optional[Dict[str, Any]] = None,
    state: Optional[Dict[str, Any]] = None,
) -> str:
    s = str(text or "")
    if not s:
        return ""
    s = _TG_BOT_TOKEN_URL_RE.sub("/bot[REDACTED]/", s)
    s = _PROXY_USERINFO_RE.sub("://[REDACTED]@", s)
    s = _BEARER_TOKEN_RE.sub("Bearer [REDACTED]", s)
    secrets = _collect_secret_values(config, state) if (config is not None or state is not None) else _ACTIVE_REDACT_SECRETS
    for sec in secrets:
        if sec and sec in s:
            s = s.replace(sec, "[REDACTED]")
    return s


def log_line(base_dir: str, message: str) -> None:
    ts = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    line = "[%s] %s\n" % (ts, redact_secrets(message))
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


def strip_html_to_text(raw: str, max_len: int = 240) -> str:
    if not raw:
        return ""
    cleaned = HTML_TAG_RE.sub(" ", raw)
    cleaned = html.unescape(cleaned)
    cleaned = WS_RE.sub(" ", cleaned).strip()
    if len(cleaned) > max_len:
        return cleaned[: max_len - 1] + "…"
    return cleaned


def page_for_floor(floor: int) -> int:
    if floor <= 10:
        return 1
    return ((floor - 1) // 10) + 1


def country_code_to_flag(code: str) -> str:
    c = (code or "").strip().upper()
    if len(c) != 2 or not c.isalpha():
        return ""
    return chr(0x1F1E6 + ord(c[0]) - ord("A")) + chr(0x1F1E6 + ord(c[1]) - ord("A"))


def format_gib(byte_count: int) -> str:
    gb = max(0, int(byte_count)) / float(1024 ** 3)
    if gb >= 1024.0:
        return "%.2f TiB" % (gb / 1024.0)
    return "%.2f GiB" % gb


def parse_int_lenient(val: Any, default: int = 0) -> int:
    if val is None or isinstance(val, bool):
        return (1 if val else 0) if isinstance(val, bool) else default
    if isinstance(val, int):
        return val
    if isinstance(val, float):
        return int(val)
    try:
        return int(str(val).replace(",", "").strip())
    except Exception:
        return default


def parse_float_lenient(val: Any, default: float = 0.0) -> float:
    if val is None or isinstance(val, bool):
        return default
    try:
        return float(str(val).replace(",", "").strip())
    except Exception:
        return default


def parse_bool_optional(val: Any) -> Optional[bool]:
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        if int(val) == 1:
            return True
        if int(val) == 0:
            return False
        return None
    if isinstance(val, str):
        low = val.strip().lower()
        if low in ("true", "1", "yes"):
            return True
        if low in ("false", "0", "no"):
            return False
    return None


def endpoint_nodeseek_origin(config: Dict[str, Any]) -> str:
    ep = config.get("endpoints") if isinstance(config.get("endpoints"), dict) else {}
    return str(
        ep.get("nodeSeekOrigin")
        or os.environ.get("ANODE_TGCLOUD_NODESEEK_ORIGIN")
        or "https://www.nodeseek.com"
    ).strip().rstrip("/")


def endpoint_nodeseek_rss(config: Dict[str, Any]) -> str:
    ep = config.get("endpoints") if isinstance(config.get("endpoints"), dict) else {}
    return str(
        ep.get("nodeSeekRssUrl")
        or os.environ.get("ANODE_TGCLOUD_NODESEEK_RSS_URL")
        or "https://rss.nodeseek.com/"
    ).strip()


def endpoint_let_rss(config: Dict[str, Any]) -> str:
    ep = config.get("endpoints") if isinstance(config.get("endpoints"), dict) else {}
    return str(
        ep.get("letRssUrl")
        or os.environ.get("ANODE_TGCLOUD_LET_RSS_URL")
        or "https://lowendtalk.com/categories/offers/feed.rss"
    ).strip()


def endpoint_rdap_base(config: Dict[str, Any]) -> str:
    ep = config.get("endpoints") if isinstance(config.get("endpoints"), dict) else {}
    base = str(
        ep.get("rdapBaseUrl")
        or os.environ.get("ANODE_TGCLOUD_RDAP_BASE_URL")
        or "https://rdap.org/domain/"
    ).strip()
    return base if base.endswith("/") else base + "/"


# ── Minimal Stdlib SOCKS5 & HTTP Transport ────────────────────────────────────

def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise OSError("SOCKS5 proxy closed connection unexpectedly")
        buf.extend(chunk)
    return bytes(buf)


def open_socks5_tunnel(
    proxy_url: str,
    dest_host: str,
    dest_port: int,
    timeout: float = DEFAULT_HTTP_TIMEOUT,
) -> socket.socket:
    parsed = urllib.parse.urlparse(proxy_url)
    scheme = (parsed.scheme or "").lower()
    proxy_host = parsed.hostname
    proxy_port = parsed.port or 1080
    if not proxy_host:
        raise ValueError("Invalid SOCKS5 proxy host")
    username = urllib.parse.unquote(parsed.username) if parsed.username else None
    password = urllib.parse.unquote(parsed.password) if parsed.password else None
    remote_dns = scheme == "socks5h"

    sock = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    sock.settimeout(timeout)
    try:
        methods = [0x00, 0x02] if username is not None else [0x00]
        sock.sendall(bytes([0x05, len(methods)] + methods))
        ver, chosen = _recv_exact(sock, 2)
        if ver != 0x05 or chosen == 0xFF:
            raise OSError("SOCKS5 authentication negotiation failed")
        if chosen == 0x02:
            u_b = (username or "").encode("utf-8")
            p_b = (password or "").encode("utf-8")
            sock.sendall(bytes([0x01, len(u_b)]) + u_b + bytes([len(p_b)]) + p_b)
            aver, astatus = _recv_exact(sock, 2)
            if aver != 0x01 or astatus != 0x00:
                raise OSError("SOCKS5 username/password authentication failed")

        addr_payload = b""
        if not remote_dns:
            try:
                packed4 = socket.inet_pton(socket.AF_INET, dest_host)
                addr_payload = bytes([0x01]) + packed4
            except OSError:
                try:
                    packed6 = socket.inet_pton(socket.AF_INET6, dest_host)
                    addr_payload = bytes([0x04]) + packed6
                except OSError:
                    addr_payload = b""
        if not addr_payload:
            host_bytes = dest_host.encode("idna")
            if len(host_bytes) > 255:
                raise ValueError("SOCKS5 target hostname too long")
            addr_payload = bytes([0x03, len(host_bytes)]) + host_bytes

        sock.sendall(bytes([0x05, 0x01, 0x00]) + addr_payload + struct.pack("!H", int(dest_port)))
        rep_hdr = _recv_exact(sock, 4)
        if rep_hdr[0] != 0x05 or rep_hdr[1] != 0x00:
            raise OSError("SOCKS5 connect failed (code=%d)" % rep_hdr[1])
        atyp = rep_hdr[3]
        if atyp == 0x01:
            _recv_exact(sock, 6)
        elif atyp == 0x04:
            _recv_exact(sock, 18)
        elif atyp == 0x03:
            alen = _recv_exact(sock, 1)[0]
            _recv_exact(sock, alen + 2)
        else:
            raise OSError("SOCKS5 unknown address type %d" % atyp)
        return sock
    except Exception:
        try:
            sock.close()
        except OSError:
            pass
        raise


class _Socks5HTTPConnection(http.client.HTTPConnection):
    def __init__(self, host: str, port: Optional[int] = None, timeout: float = DEFAULT_HTTP_TIMEOUT, proxy_url: str = "", **kwargs: Any) -> None:
        super().__init__(host, port=port, timeout=timeout, **kwargs)
        self._proxy_url = proxy_url

    def connect(self) -> None:
        self.sock = open_socks5_tunnel(self._proxy_url, self.host, self.port or 80, timeout=self.timeout or DEFAULT_HTTP_TIMEOUT)


class _Socks5HTTPSConnection(http.client.HTTPSConnection):
    def __init__(self, host: str, port: Optional[int] = None, timeout: float = DEFAULT_HTTP_TIMEOUT, context: Optional[ssl.SSLContext] = None, proxy_url: str = "", **kwargs: Any) -> None:
        super().__init__(host, port=port, timeout=timeout, context=context, **kwargs)
        self._proxy_url = proxy_url

    def connect(self) -> None:
        raw_sock = open_socks5_tunnel(self._proxy_url, self.host, self.port or 443, timeout=self.timeout or DEFAULT_HTTP_TIMEOUT)
        ctx = self._context if hasattr(self, "_context") and self._context is not None else ssl.create_default_context()
        self.sock = ctx.wrap_socket(raw_sock, server_hostname=self.host)


class _Socks5HTTPHandler(urllib.request.HTTPHandler):
    def __init__(self, proxy_url: str) -> None:
        super().__init__()
        self._proxy_url = proxy_url

    def http_open(self, req: urllib.request.Request) -> Any:
        return self.do_open(lambda host, **kw: _Socks5HTTPConnection(host, proxy_url=self._proxy_url, **kw), req)


class _Socks5HTTPSHandler(urllib.request.HTTPSHandler):
    def __init__(self, proxy_url: str) -> None:
        super().__init__(context=ssl.create_default_context())
        self._proxy_url = proxy_url

    def https_open(self, req: urllib.request.Request) -> Any:
        return self.do_open(lambda host, **kw: _Socks5HTTPSConnection(host, proxy_url=self._proxy_url, **kw), req)


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req: Any, fp: Any, code: int, msg: str, headers: Any, newurl: str) -> None:
        return None


def decode_http_bytes(raw: bytes, headers: Any) -> str:
    encoding = ""
    if headers is not None:
        try:
            encoding = str(headers.get("Content-Encoding") or "").lower()
        except Exception:
            encoding = ""
    data = raw
    if "gzip" in encoding:
        try:
            data = gzip.decompress(raw)
        except Exception:
            data = raw
    return data.decode("utf-8", errors="replace")


def http_request(
    url: str,
    method: str = "GET",
    headers: Optional[Dict[str, str]] = None,
    body_bytes: Optional[bytes] = None,
    timeout: float = DEFAULT_HTTP_TIMEOUT,
    proxy_url: str = "",
    follow_redirects: bool = False,
) -> Tuple[int, Dict[str, str], List[str], str]:
    req_headers: Dict[str, str] = {"Accept-Encoding": "gzip"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, data=body_bytes, method=method, headers=req_headers)
    handlers: List[Any] = []
    clean_proxy = (proxy_url or "").strip()
    low_proxy = clean_proxy.lower()
    if low_proxy.startswith("socks5://") or low_proxy.startswith("socks5h://"):
        handlers.append(_Socks5HTTPHandler(clean_proxy))
        handlers.append(_Socks5HTTPSHandler(clean_proxy))
    elif low_proxy.startswith("http://") or low_proxy.startswith("https://"):
        handlers.append(urllib.request.ProxyHandler({"http": clean_proxy, "https": clean_proxy}))
    if not follow_redirects:
        handlers.append(_NoRedirectHandler())
    opener = urllib.request.build_opener(*handlers)
    try:
        with opener.open(req, timeout=timeout) as resp:
            status = int(getattr(resp, "status", 200))
            raw = resp.read(MAX_BODY_BYTES)
            hdr_dict = {k.lower(): v for k, v in resp.headers.items()}
            set_cookies = resp.headers.get_all("Set-Cookie") or []
            return status, hdr_dict, list(set_cookies), decode_http_bytes(raw, resp.headers)
    except urllib.error.HTTPError as err:
        try:
            raw = err.read(MAX_BODY_BYTES)
            err_body = decode_http_bytes(raw, err.headers)
        except Exception:
            err_body = str(err)
        hdr_dict = {k.lower(): v for k, v in (err.headers.items() if err.headers else [])}
        set_cookies = (err.headers.get_all("Set-Cookie") or []) if err.headers else []
        return int(err.code), hdr_dict, list(set_cookies), err_body


# ── NodeSeek Cookie Management & Circuit Breaker ──────────────────────────────

def parse_cookie_header_str(header: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for seg in (header or "").split(";"):
        if "=" not in seg:
            continue
        k, v = seg.split("=", 1)
        ck = k.strip()
        cv = v.strip()
        if ck and cv:
            out[ck] = cv
    return out


def compute_nodeseek_auth_fingerprint(config: Dict[str, Any]) -> str:
    auth = config.get("nodeSeekAuth") or {}
    payload = {
        "cookies": auth.get("cookies") if isinstance(auth.get("cookies"), dict) else {},
        "cookieHeader": str(auth.get("cookieHeader") or "").strip(),
        "userAgent": str(auth.get("userAgent") or "").strip(),
        "boundUid": auth.get("boundUid"),
        "outboundProxyUrl": str(config.get("outboundProxyUrl") or "").strip(),
    }
    raw = json.dumps(payload, sort_keys=True, ensure_ascii=False).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def sync_nodeseek_cookies_from_config(config: Dict[str, Any], state: Dict[str, Any]) -> None:
    fp = compute_nodeseek_auth_fingerprint(config)
    if state.get("_nodeSeekAuthFingerprint") == fp:
        return
    auth = config.get("nodeSeekAuth") or {}
    merged: Dict[str, str] = {}
    if isinstance(auth.get("cookies"), dict):
        for k, v in auth["cookies"].items():
            ck, cv = str(k).strip(), str(v).strip()
            if ck and cv:
                merged[ck] = cv
    hdr_map = parse_cookie_header_str(str(auth.get("cookieHeader") or ""))
    merged.update(hdr_map)
    state["_rotatedNodeSeekCookies"] = merged
    state["_nodeSeekAuthFingerprint"] = fp
    # Config/cookie/proxy refreshed: clear NodeSeek circuit breakers so modules retry cleanly.
    modules = state.setdefault("modules", {})
    for mod_key in ("INBOX", "RADAR_TRACKED"):
        m = modules.get(mod_key)
        if isinstance(m, dict) and m.get("status") in ("PAUSED_AUTH_EXPIRED", "PAUSED_CF_CHALLENGE"):
            m["status"] = "HEALTHY"
            m["consecutiveErrors"] = 0
            m["lastErrorMessage"] = None
            m["_pauseAlertSent"] = False


def get_nodeseek_cookie_header(state: Dict[str, Any]) -> str:
    jar = state.get("_rotatedNodeSeekCookies")
    if not isinstance(jar, dict) or not jar:
        return ""
    return "; ".join("%s=%s" % (k, v) for k, v in jar.items() if k and v)


def apply_set_cookie_rotation(state: Dict[str, Any], set_cookie_headers: List[str]) -> bool:
    if not set_cookie_headers:
        return False
    jar = state.setdefault("_rotatedNodeSeekCookies", {})
    if not isinstance(jar, dict):
        jar = {}
        state["_rotatedNodeSeekCookies"] = jar
    changed = False
    for raw_hdr in set_cookie_headers:
        parts = [p.strip() for p in str(raw_hdr).split(";") if p.strip()]
        if not parts or "=" not in parts[0]:
            continue
        name, value = parts[0].split("=", 1)
        name = name.strip()
        value = value.strip()
        if not name:
            continue
        expired = False
        for attr in parts[1:]:
            al = attr.lower()
            if al == "max-age=0" or al.startswith("max-age=-"):
                expired = True
        if expired or value == "" or value.lower() == "deleted":
            if name in jar:
                del jar[name]
                changed = True
        elif jar.get(name) != value:
            jar[name] = value
            changed = True
    return changed


def detect_nodeseek_block_or_auth(
    status: int,
    headers: Dict[str, str],
    body: str,
    expect_temp_script: bool = False,
) -> Optional[Tuple[str, str]]:
    if status == 401:
        return ("PAUSED_AUTH_EXPIRED", "NodeSeek 返回 HTTP 401，会话 Cookie 已过期或失效")
    if status in (301, 302, 303, 307, 308):
        loc = str(headers.get("location") or "").lower()
        if "/signin" in loc or "/login" in loc:
            return ("PAUSED_AUTH_EXPIRED", "NodeSeek 重定向至登录页，会话 Cookie 已过期")
    cf_mit = str(headers.get("cf-mitigated") or "").lower()
    low_body = (body or "")[:8000].lower()
    if "challenge" in cf_mit or status == 403:
        return ("PAUSED_CF_CHALLENGE", "NodeSeek 触发安全验证 (HTTP %d)，遵循合规策略已暂停" % status)
    if status == 503 and any(m in low_body for m in CF_CHALLENGE_MARKERS):
        return ("PAUSED_CF_CHALLENGE", "NodeSeek 触发 Cloudflare 安全验证 (HTTP 503)，已暂停")
    if any(m in low_body for m in CF_CHALLENGE_MARKERS):
        return ("PAUSED_CF_CHALLENGE", "页面命中 Cloudflare / SafeLine 安全验证，已暂停")
    if expect_temp_script and status == 200 and not TEMP_SCRIPT_RE.search(body or ""):
        return ("PAUSED_CF_CHALLENGE", "帖子页面缺少 temp-script 数据（疑似安全验证拦截），已暂停")
    return None


def get_module_state(state: Dict[str, Any], mod_id: str) -> Dict[str, Any]:
    modules = state.setdefault("modules", {})
    m = modules.get(mod_id)
    if not isinstance(m, dict):
        m = {
            "moduleId": mod_id,
            "status": "DISABLED",
            "lastCheckedEpochMillis": 0,
            "lastHitEpochMillis": 0,
            "totalHitsCount": 0,
            "totalChecksCount": 0,
            "consecutiveErrors": 0,
            "lastErrorMessage": None,
            "_pauseAlertSent": False,
        }
        modules[mod_id] = m
    return m


def mark_module_healthy(state: Dict[str, Any], mod_id: str, hits_added: int = 0) -> None:
    now = now_millis()
    m = get_module_state(state, mod_id)
    m["status"] = "HEALTHY"
    m["lastCheckedEpochMillis"] = now
    m["totalChecksCount"] = int(m.get("totalChecksCount") or 0) + 1
    m["consecutiveErrors"] = 0
    m["lastErrorMessage"] = None
    m["_pauseAlertSent"] = False
    if hits_added > 0:
        m["lastHitEpochMillis"] = now
        m["totalHitsCount"] = int(m.get("totalHitsCount") or 0) + hits_added


def mark_module_error_backoff(state: Dict[str, Any], mod_id: str, reason: str) -> None:
    now = now_millis()
    m = get_module_state(state, mod_id)
    m["status"] = "ERROR_BACKOFF"
    m["lastCheckedEpochMillis"] = now
    m["totalChecksCount"] = int(m.get("totalChecksCount") or 0) + 1
    m["consecutiveErrors"] = int(m.get("consecutiveErrors") or 0) + 1
    m["lastErrorMessage"] = redact_secrets(reason)[:240]


def trip_module_circuit_breaker(
    base_dir: str,
    config: Dict[str, Any],
    state: Dict[str, Any],
    mod_id: str,
    pause_status: str,
    reason: str,
) -> None:
    now = now_millis()
    safe_reason = redact_secrets(reason, config, state)[:240]
    m = get_module_state(state, mod_id)
    m["status"] = pause_status
    m["lastCheckedEpochMillis"] = now
    m["totalChecksCount"] = int(m.get("totalChecksCount") or 0) + 1
    m["consecutiveErrors"] = int(m.get("consecutiveErrors") or 0) + 1
    m["lastErrorMessage"] = safe_reason
    if not m.get("_pauseAlertSent"):
        m["_pauseAlertSent"] = True
        mod_label = MODULE_DISPLAY_NAMES.get(mod_id, mod_id)
        alias = str(config.get("serverAlias") or "云端 VPS").strip()
        if pause_status == "PAUSED_AUTH_EXPIRED":
            title = "⚠️ 云端监控会话已过期（%s）" % mod_label
            msg = (
                "托管主机：%s\n"
                "暂停模块：%s\n"
                "原因：%s\n"
                "说明：公开 RSS 雷达、探针、续费与海外情报等其余模块仍继续 7×24 运行。\n"
                "处理：请在 Anode App 重新登录或更新手动 Cookie 并同步配置即可恢复。"
            ) % (alias, mod_label, safe_reason)
        else:
            title = "🛡️ 云端节点触发安全验证已暂停（%s）" % mod_label
            msg = (
                "托管主机：%s\n"
                "暂停模块：%s\n"
                "原因：%s\n"
                "说明：本守护进程严格遵循合规策略，不绕过站点安全验证。公开 RSS 雷达、探针、续费与海外情报等其余模块仍继续 7×24 运行。\n"
                "建议：可在 Anode 中配置出口代理、切换托管 VPS，或由手机端自动兜底。"
            ) % (alias, mod_label, safe_reason)
        dispatch_push_all(
            config=config,
            event_key="tgcloud_circuit_breaker",
            category="SYSTEM_ALERT",
            title=title,
            message=msg,
            target_url=None,
            details={"moduleId": mod_id, "status": pause_status, "reason": safe_reason},
        )
        log_line(base_dir, "circuit breaker tripped for %s: %s (%s)" % (mod_id, pause_status, safe_reason))


# ── Outbound Push Formatting & Dispatch (7x24 Immediate, Zero Quiet Hours) ───

def send_telegram_message(
    tg_cfg: Dict[str, Any],
    title: str,
    message: str,
    target_url: Optional[str],
    proxy_url: str = "",
) -> Tuple[bool, str]:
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
    if target_url and (target_url.lower().startswith("http://") or target_url.lower().startswith("https://")):
        payload["reply_markup"] = {
            "inline_keyboard": [[{"text": "🔗 查看详情", "url": target_url}]]
        }
    try:
        code, _, _, body = http_request(
            url=url,
            method="POST",
            headers={"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"},
            body_bytes=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            timeout=15.0,
            proxy_url=proxy_url,
        )
    except Exception as err:
        return False, "Telegram 请求异常: %s" % redact_secrets(err)[:120]
    if code != 200:
        return False, "Telegram HTTP %d: %s" % (code, redact_secrets(body)[:120])
    try:
        parsed = json.loads(body)
        if parsed.get("ok") is False:
            return False, "Telegram API 错误: %s" % redact_secrets(parsed.get("description") or body)[:120]
    except Exception:
        pass
    return True, "ok"


def send_bark_message(
    bark_cfg: Dict[str, Any],
    title: str,
    message: str,
    target_url: Optional[str],
    proxy_url: str = "",
) -> Tuple[bool, str]:
    server_url = str(bark_cfg.get("serverUrl") or "https://api.day.app").strip().rstrip("/")
    if server_url.lower().endswith("/push"):
        server_url = server_url[:-5].rstrip("/")
    device_key = str(bark_cfg.get("deviceKey") or "").strip()
    if not server_url or not device_key:
        return False, "Bark 配置为空"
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
    if target_url and (target_url.lower().startswith("http://") or target_url.lower().startswith("https://")):
        payload["url"] = target_url
    try:
        code, _, _, body = http_request(
            url=server_url + "/push",
            method="POST",
            headers={"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"},
            body_bytes=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            timeout=15.0,
            proxy_url=proxy_url,
        )
    except Exception as err:
        return False, "Bark 请求异常: %s" % redact_secrets(err)[:120]
    if code != 200:
        return False, "Bark HTTP %d: %s" % (code, redact_secrets(body)[:120])
    return True, "ok"


def send_webhook_message(
    wh_cfg: Dict[str, Any],
    event_key: str,
    category: str,
    title: str,
    message: str,
    target_url: Optional[str],
    details: Dict[str, Any],
    server_alias: str,
    proxy_url: str = "",
) -> Tuple[bool, str]:
    url = str(wh_cfg.get("url") or "").strip()
    if not url:
        return False, "Webhook URL 为空"
    payload: Dict[str, Any] = {
        "event": event_key,
        "category": category,
        "title": title,
        "message": message,
        "timestamp": now_millis(),
        "serverAlias": server_alias,
        "details": details,
    }
    if target_url and (target_url.lower().startswith("http://") or target_url.lower().startswith("https://")):
        payload["url"] = target_url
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
    try:
        code, _, _, body = http_request(
            url=url,
            method="POST",
            headers=headers,
            body_bytes=raw_json.encode("utf-8"),
            timeout=15.0,
            proxy_url=proxy_url,
        )
    except Exception as err:
        return False, "Webhook 请求异常: %s" % redact_secrets(err)[:120]
    if 200 <= code < 300:
        return True, "ok"
    return False, "Webhook HTTP %d: %s" % (code, redact_secrets(body)[:120])


def dispatch_push_all(
    config: Dict[str, Any],
    event_key: str,
    category: str,
    title: str,
    message: str,
    target_url: Optional[str],
    details: Dict[str, Any],
) -> Tuple[int, List[str]]:
    channels = config.get("pushChannels") or {}
    alias = str(config.get("serverAlias") or "").strip()
    proxy_url = str(config.get("outboundProxyUrl") or "").strip()
    attempted = 0
    errors: List[str] = []

    tg = channels.get("telegram") or {}
    if tg.get("enabled"):
        attempted += 1
        ok, info = send_telegram_message(tg, title, message, target_url, proxy_url=proxy_url)
        if not ok:
            errors.append(info)

    bark = channels.get("bark") or {}
    if bark.get("enabled"):
        attempted += 1
        ok, info = send_bark_message(bark, title, message, target_url, proxy_url=proxy_url)
        if not ok:
            errors.append(info)

    wh = channels.get("webhook") or {}
    if wh.get("enabled"):
        attempted += 1
        ok, info = send_webhook_message(
            wh, event_key, category, title, message, target_url, details, alias, proxy_url=proxy_url
        )
        if not ok:
            errors.append(info)

    return attempted, errors


def emit_cloud_hit(
    base_dir: str,
    config: Dict[str, Any],
    telegram_type: str,
    dedup_key: str,
    title: str,
    message: str,
    summary: str = "",
    target_url: str = "",
    topic_id: int = 0,
    target_floor: int = 0,
    matched_keyword: str = "",
    actor_name: str = "",
    category_name: str = "",
    metadata: Optional[Dict[str, str]] = None,
) -> None:
    now = now_millis()
    event_obj = {
        "id": str(uuid.uuid4()),
        "telegramType": telegram_type,
        "dedupKey": dedup_key,
        "title": title,
        "summary": summary,
        "targetUrl": target_url,
        "topicId": int(topic_id or 0),
        "targetFloor": int(target_floor or 0),
        "matchedKeyword": matched_keyword,
        "actorName": actor_name,
        "categoryName": category_name,
        "occurredAtEpochMillis": now,
        "metadata": {str(k): str(v) for k, v in (metadata or {}).items()},
    }
    append_event_atomic(os.path.join(base_dir, "events.jsonl"), event_obj)
    _, errs = dispatch_push_all(
        config=config,
        event_key=telegram_type.lower(),
        category=telegram_type,
        title=title,
        message=message,
        target_url=target_url or None,
        details=event_obj,
    )
    if errs:
        log_line(base_dir, "push error (%s): %s" % (telegram_type, "; ".join(errs)))


# ── Module 1: INBOX (FORUM_REPLY, FORUM_MENTION, DIRECT_MESSAGE) ──────────────

def _parse_unread_counts(data: Any) -> Dict[str, int]:
    if not isinstance(data, dict):
        return {"all": 0, "reply": 0, "at": 0, "message": 0}
    nested = data.get("unreadCount") or data.get("unViewedCount") or data.get("data")
    def _pick(obj: Any, keys: Tuple[str, ...]) -> int:
        if not isinstance(obj, dict):
            return 0
        for k in keys:
            if k in obj and obj[k] is not None:
                return max(0, parse_int_lenient(obj[k], 0))
        return 0
    reply = max(
        _pick(nested, ("reply", "replys", "replies", "replyCount", "reply_count")),
        _pick(data, ("reply", "replys", "replies", "replyCount", "reply_count")),
    )
    at = max(
        _pick(nested, ("at", "atMe", "at_me", "mention", "mentions", "atCount", "at_count")),
        _pick(data, ("at", "atMe", "at_me", "mention", "mentions", "atCount", "at_count")),
    )
    msg = max(
        _pick(nested, ("message", "messages", "pm", "dm", "messageCount", "message_count", "msg", "msgCount")),
        _pick(data, ("message", "messages", "pm", "dm", "messageCount", "message_count", "msg", "msgCount")),
    )
    total = max(
        _pick(nested, ("all", "total", "count")),
        _pick(data, ("all", "total", "count")),
        reply + at + msg,
    )
    if isinstance(nested, int):
        total = max(total, nested)
    return {"all": total, "reply": reply, "at": at, "message": msg}


def _nodeseek_api_get_json(
    config: Dict[str, Any],
    state: Dict[str, Any],
    path: str,
) -> Tuple[Optional[Dict[str, Any]], Optional[Tuple[str, str]], Optional[str]]:
    origin = endpoint_nodeseek_origin(config)
    cookie_hdr = get_nodeseek_cookie_header(state)
    ua = str((config.get("nodeSeekAuth") or {}).get("userAgent") or DEFAULT_USER_AGENT).strip() or DEFAULT_USER_AGENT
    headers = {
        "Accept": "application/json, text/plain, */*",
        "User-Agent": ua,
        "Referer": origin + "/notification",
        "X-Requested-With": "XMLHttpRequest",
    }
    if cookie_hdr:
        headers["Cookie"] = cookie_hdr
    status, resp_hdrs, set_cookies, body = http_request(
        url=origin + path,
        method="GET",
        headers=headers,
        timeout=DEFAULT_HTTP_TIMEOUT,
        proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
        follow_redirects=False,
    )
    if apply_set_cookie_rotation(state, set_cookies):
        set_active_redaction_context(config, state)
    blocked = detect_nodeseek_block_or_auth(status, resp_hdrs, body, expect_temp_script=False)
    if blocked is not None:
        return None, blocked, None
    if status != 200:
        return None, None, "HTTP %d on %s" % (status, path)
    try:
        parsed = json.loads(body)
    except Exception:
        return None, ("PAUSED_CF_CHALLENGE", "NodeSeek API 返回非 JSON 响应（疑似安全验证）"), None
    if isinstance(parsed, dict) and parsed.get("success") is False:
        msg = str(parsed.get("message") or parsed.get("error") or "").strip()
        if any(mk in msg.lower() for mk in AUTH_EXPIRED_MARKERS):
            return None, ("PAUSED_AUTH_EXPIRED", "NodeSeek 会话未登录或已失效：%s" % msg), None
        return None, None, msg or "NodeSeek API success=false"
    return parsed if isinstance(parsed, dict) else {"data": parsed}, None, None


def run_module_inbox(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    want_reply = "FORUM_REPLY" in selected_types
    want_mention = "FORUM_MENTION" in selected_types
    want_dm = "DIRECT_MESSAGE" in selected_types
    if not (want_reply or want_mention or want_dm):
        get_module_state(state, "INBOX")["status"] = "DISABLED"
        return

    mod = get_module_state(state, "INBOX")
    if mod.get("status") in ("PAUSED_AUTH_EXPIRED", "PAUSED_CF_CHALLENGE"):
        return

    if not get_nodeseek_cookie_header(state):
        trip_module_circuit_breaker(
            base_dir, config, state, "INBOX", "PAUSED_AUTH_EXPIRED", "尚未配置或同步 NodeSeek 会话 Cookie"
        )
        return

    unread_json, blocked, err = _nodeseek_api_get_json(config, state, "/api/notification/unread-count")
    if blocked is not None:
        trip_module_circuit_breaker(base_dir, config, state, "INBOX", blocked[0], blocked[1])
        return
    if err is not None or unread_json is None:
        mark_module_error_backoff(state, "INBOX", err or "unread-count 响应异常")
        return

    counts = _parse_unread_counts(unread_json)
    wm = state.setdefault("watermarks", {})
    seeded = bool(state.get("_inboxBaselineSeeded", False))
    sweep_counter = int(state.get("_inboxSweepCounter") or 0) + 1
    state["_inboxSweepCounter"] = sweep_counter
    periodic_sweep = (sweep_counter % 5 == 0)

    seen_tf_list: List[str] = list(state.get("_seenTopicFloorKeys") or [])
    seen_tf_set: Set[str] = set(seen_tf_list)
    origin = endpoint_nodeseek_origin(config)
    bound_uid = parse_int_lenient((config.get("nodeSeekAuth") or {}).get("boundUid"), 0)
    hits = 0

    # 1. Replies
    if want_reply and (not seeded or counts["reply"] > 0 or counts["all"] > 0 or periodic_sweep):
        r_json, r_blk, r_err = _nodeseek_api_get_json(config, state, "/api/notification/reply-to-me/list")
        if r_blk is not None:
            trip_module_circuit_breaker(base_dir, config, state, "INBOX", r_blk[0], r_blk[1])
            return
        if r_err is not None:
            mark_module_error_backoff(state, "INBOX", r_err)
            return
        rows = (r_json or {}).get("data") or []
        if isinstance(rows, list):
            last_reply_id = parse_int_lenient(wm.get("lastNotifiedReplyId"), 0)
            if not seeded and last_reply_id == 0:
                max_id = max([parse_int_lenient(r.get("id"), 0) for r in rows if isinstance(r, dict)] or [0])
                wm["lastNotifiedReplyId"] = max_id
            else:
                new_rows = [
                    r for r in rows
                    if isinstance(r, dict)
                    and parse_int_lenient(r.get("id"), 0) > last_reply_id
                    and not bool(parse_bool_optional(r.get("viewed")) is True)
                ]
                new_rows.sort(key=lambda r: parse_int_lenient(r.get("id"), 0))
                max_seen = last_reply_id
                for r in new_rows:
                    nid = parse_int_lenient(r.get("id"), 0)
                    max_seen = max(max_seen, nid)
                    post_id = parse_int_lenient(r.get("post_id") if "post_id" in r else r.get("postId"), 0)
                    floor_id = parse_int_lenient(r.get("floor_id") if "floor_id" in r else (r.get("floorId") or r.get("floor")), 0)
                    sender = str(r.get("commenter_name") or r.get("commenterName") or "未知").strip()
                    title_txt = str(r.get("title") or ("主题 #%d" % post_id)).strip()
                    excerpt = strip_html_to_text(str(r.get("content") or r.get("text") or ""), 200)
                    topic_url = (
                        "%s/post-%d-%d#%d" % (origin, post_id, page_for_floor(floor_id), floor_id)
                        if post_id > 0 and floor_id > 0
                        else ("%s/post-%d-1" % (origin, post_id) if post_id > 0 else origin)
                    )
                    if post_id > 0 and floor_id > 0:
                        tf_key = "%d:%d" % (post_id, floor_id)
                        if tf_key not in seen_tf_set:
                            seen_tf_set.add(tf_key)
                            seen_tf_list.append(tf_key)
                    msg_lines = ["回复人：%s%s" % (sender, (" · #%d 楼" % floor_id) if floor_id > 0 else "")]
                    if excerpt:
                        msg_lines.append("内容：%s" % excerpt)
                    if topic_url:
                        msg_lines.append("链接：%s" % topic_url)
                    emit_cloud_hit(
                        base_dir=base_dir,
                        config=config,
                        telegram_type="FORUM_REPLY",
                        dedup_key="reply:%d" % nid,
                        title="💬 帖子新回复：%s" % title_txt,
                        message="\n".join(msg_lines),
                        summary=excerpt,
                        target_url=topic_url,
                        topic_id=post_id,
                        target_floor=floor_id,
                        actor_name=sender,
                        metadata={"notificationId": str(nid)},
                    )
                    hits += 1
                wm["lastNotifiedReplyId"] = max_seen

    # 2. Mentions (cross-deduped against Reply by (topicId, floor))
    if want_mention and (not seeded or counts["at"] > 0 or counts["all"] > 0 or periodic_sweep):
        m_json, m_blk, m_err = _nodeseek_api_get_json(config, state, "/api/notification/at-me/list")
        if m_blk is not None:
            trip_module_circuit_breaker(base_dir, config, state, "INBOX", m_blk[0], m_blk[1])
            return
        if m_err is not None:
            mark_module_error_backoff(state, "INBOX", m_err)
            return
        rows = (m_json or {}).get("data") or []
        if isinstance(rows, list):
            last_mention_id = parse_int_lenient(wm.get("lastNotifiedMentionId"), 0)
            if not seeded and last_mention_id == 0:
                max_id = max([parse_int_lenient(r.get("id"), 0) for r in rows if isinstance(r, dict)] or [0])
                wm["lastNotifiedMentionId"] = max_id
            else:
                new_rows = [
                    r for r in rows
                    if isinstance(r, dict)
                    and parse_int_lenient(r.get("id"), 0) > last_mention_id
                    and not bool(parse_bool_optional(r.get("viewed")) is True)
                ]
                new_rows.sort(key=lambda r: parse_int_lenient(r.get("id"), 0))
                max_seen = last_mention_id
                for r in new_rows:
                    nid = parse_int_lenient(r.get("id"), 0)
                    max_seen = max(max_seen, nid)
                    post_id = parse_int_lenient(r.get("post_id") if "post_id" in r else r.get("postId"), 0)
                    floor_id = parse_int_lenient(r.get("floor_id") if "floor_id" in r else (r.get("floorId") or r.get("floor")), 0)
                    if post_id > 0 and floor_id > 0:
                        tf_key = "%d:%d" % (post_id, floor_id)
                        if tf_key in seen_tf_set:
                            continue
                        seen_tf_set.add(tf_key)
                        seen_tf_list.append(tf_key)
                    sender = str(r.get("commenter_name") or r.get("commenterName") or "未知").strip()
                    title_txt = str(r.get("title") or ("主题 #%d" % post_id)).strip()
                    excerpt = strip_html_to_text(str(r.get("content") or r.get("text") or ""), 200)
                    topic_url = (
                        "%s/post-%d-%d#%d" % (origin, post_id, page_for_floor(floor_id), floor_id)
                        if post_id > 0 and floor_id > 0
                        else ("%s/post-%d-1" % (origin, post_id) if post_id > 0 else origin)
                    )
                    msg_lines = ["提及人：%s%s" % (sender, (" · #%d 楼" % floor_id) if floor_id > 0 else "")]
                    if excerpt:
                        msg_lines.append("内容：%s" % excerpt)
                    if topic_url:
                        msg_lines.append("链接：%s" % topic_url)
                    emit_cloud_hit(
                        base_dir=base_dir,
                        config=config,
                        telegram_type="FORUM_MENTION",
                        dedup_key="mention:%d" % nid,
                        title="🔔 @提及通知：%s" % title_txt,
                        message="\n".join(msg_lines),
                        summary=excerpt,
                        target_url=topic_url,
                        topic_id=post_id,
                        target_floor=floor_id,
                        actor_name=sender,
                        metadata={"notificationId": str(nid)},
                    )
                    hits += 1
                wm["lastNotifiedMentionId"] = max_seen

    # 3. Direct Messages
    if want_dm and (not seeded or counts["message"] > 0 or counts["all"] > 0 or periodic_sweep):
        d_json, d_blk, d_err = _nodeseek_api_get_json(config, state, "/api/notification/message/list")
        if d_blk is not None:
            trip_module_circuit_breaker(base_dir, config, state, "INBOX", d_blk[0], d_blk[1])
            return
        if d_err is not None:
            mark_module_error_backoff(state, "INBOX", d_err)
            return
        d_obj = d_json if isinstance(d_json, dict) else {}
        raw_dm = None
        for dm_key in ("msgArray", "data", "messages"):
            cand = d_obj.get(dm_key)
            if isinstance(cand, list) and len(cand) > 0:
                raw_dm = cand
                break
        if raw_dm is None:
            for dm_key in ("msgArray", "data", "messages"):
                cand = d_obj.get(dm_key)
                if isinstance(cand, list):
                    raw_dm = cand
                    break
        if raw_dm is None:
            raw_dm = []

        def _is_system_dm(row: Dict[str, Any]) -> bool:
            for flag_key in ("is_system", "isSystem", "sys", "system"):
                if parse_bool_optional(row.get(flag_key)) is True:
                    return True
            sname = str(row.get("sender_name") or row.get("senderName") or "").strip().lower()
            if sname in ("system", "sys", "系统", "系统消息", "系统通知", "官方通知", "通知中心"):
                return True
            return False

        dm_map = wm.setdefault("lastNotifiedDmIdByPeer", {})
        if not isinstance(dm_map, dict):
            dm_map = {}
            wm["lastNotifiedDmIdByPeer"] = dm_map
        if isinstance(raw_dm, list):
            if not seeded and not dm_map:
                for item in raw_dm:
                    if not isinstance(item, dict) or _is_system_dm(item):
                        continue
                    mid = parse_int_lenient(item.get("id") or item.get("msg_id") or item.get("message_id"), 0)
                    sid = parse_int_lenient(item.get("sender_id") or item.get("senderId") or item.get("from_id"), 0)
                    rid = parse_int_lenient(item.get("receiver_id") or item.get("receiverId") or item.get("to_id"), 0)
                    peer = rid if (bound_uid > 0 and sid == bound_uid) else sid
                    if peer > 0 and mid > 0:
                        pk = str(peer)
                        dm_map[pk] = max(parse_int_lenient(dm_map.get(pk), 0), mid)
            else:
                sorted_dm = sorted(
                    [x for x in raw_dm if isinstance(x, dict) and not _is_system_dm(x)],
                    key=lambda x: parse_int_lenient(x.get("id") or x.get("msg_id") or x.get("message_id"), 0),
                )
                for item in sorted_dm:
                    mid = parse_int_lenient(item.get("id") or item.get("msg_id") or item.get("message_id"), 0)
                    sid = parse_int_lenient(item.get("sender_id") or item.get("senderId") or item.get("from_id"), 0)
                    if mid <= 0:
                        continue
                    if bound_uid > 0 and sid == bound_uid:
                        continue
                    if bool(parse_bool_optional(item.get("viewed") or item.get("is_viewed")) is True):
                        continue
                    if sid <= 0:
                        continue
                    pk = str(sid)
                    prev_mid = parse_int_lenient(dm_map.get(pk), 0)
                    if mid <= prev_mid:
                        continue
                    dm_map[pk] = mid
                    peer_name = str(item.get("sender_name") or item.get("senderName") or ("用户 #%d" % sid)).strip()
                    preview = strip_html_to_text(
                        str(item.get("content") or item.get("message") or item.get("text") or ""), 240
                    )
                    msg_lines = ["发件人：%s (UID: %d)" % (peer_name, sid)]
                    if preview:
                        msg_lines.append("消息：%s" % preview)
                    emit_cloud_hit(
                        base_dir=base_dir,
                        config=config,
                        telegram_type="DIRECT_MESSAGE",
                        dedup_key="dm:%d:%d" % (sid, mid),
                        title="✉️ 新私信：%s" % peer_name,
                        message="\n".join(msg_lines),
                        summary=preview,
                        target_url="%s/notification#/message?talkTo=%d" % (origin, sid),
                        actor_name=peer_name,
                        metadata={"peerUid": str(sid), "messageId": str(mid)},
                    )
                    hits += 1

    state["_inboxBaselineSeeded"] = True
    state["_seenTopicFloorKeys"] = seen_tf_list[-200:]
    mark_module_healthy(state, "INBOX", hits_added=hits)


# ── Shared NodeSeek RSS Fetcher & Safe Regex Matcher ──────────────────────────

def _scan_quantifier_at(pattern: str, start: int) -> Optional[Tuple[int, bool]]:
    i = start
    n = len(pattern)
    while i < n and pattern[i].isspace():
        i += 1
    if i >= n:
        return None
    ch = pattern[i]
    if ch in ("*", "+"):
        end = i + 1
        if end < n and pattern[end] in ("?", "+"):
            end += 1
        return end, True
    if ch == "?":
        end = i + 1
        if end < n and pattern[end] in ("?", "+"):
            end += 1
        return end, False
    if ch == "{":
        close = pattern.find("}", i + 1)
        if close < 0:
            return None
        body = pattern[i + 1 : close].strip()
        m = re.match(r"^(\d+)(?:\s*,\s*(\d*))?\Z", body)
        if not m:
            return None
        min_c = int(m.group(1))
        has_comma = "," in body
        max_c = int(m.group(2)) if m.group(2) else None
        is_rep = True if (has_comma and max_c is None) else (max_c >= 2 if has_comma and max_c is not None else min_c >= 2)
        end = close + 1
        if end < n and pattern[end] in ("?", "+"):
            end += 1
        return end, is_rep
    return None


def is_potentially_unsafe_regex(pattern: str) -> bool:
    if len(pattern) > MAX_REGEX_LENGTH:
        return True
    if QUANTIFIED_BACKREF_RE.search(pattern):
        return True
    if len(UNBOUNDED_WILDCARD_RE.findall(pattern)) >= 4:
        return True
    stack: List[Dict[str, Any]] = []
    in_cc = False
    i = 0
    n = len(pattern)
    while i < n:
        ch = pattern[i]
        if ch == "\\":
            if not in_cc and stack:
                stack[-1]["branches"][-1] += pattern[i : i + 2]
            i += 2
            continue
        if in_cc:
            if ch == "]":
                in_cc = False
            i += 1
            continue
        if ch == "[":
            in_cc = True
            if stack:
                stack[-1]["branches"][-1] += "["
            i += 1
            if i < n and pattern[i] == "^":
                i += 1
            if i < n and pattern[i] == "]":
                i += 1
        elif ch == "(":
            stack.append({"has_q": False, "branches": [""]})
            i += 1
            if i < n and pattern[i] == "?":
                i += 1
                if i < n:
                    if pattern[i] in (":", "=", "!", ">"):
                        i += 1
                    elif pattern[i] == "<":
                        i += 1
                        if i < n and pattern[i] in ("=", "!"):
                            i += 1
                        else:
                            gt = pattern.find(">", i)
                            if gt > i:
                                i = gt + 1
                    elif pattern[i] == "P":
                        gt = pattern.find(">", i)
                        if gt > i:
                            i = gt + 1
                    else:
                        while i < n and (pattern[i].isalpha() or pattern[i] == "-"):
                            i += 1
                        if i < n and pattern[i] == ":":
                            i += 1
        elif ch == "|":
            if stack:
                stack[-1]["branches"].append("")
            i += 1
        elif ch == ")":
            i += 1
            closed = stack.pop() if stack else None
            q = _scan_quantifier_at(pattern, i)
            if q is not None:
                end_idx, is_rep = q
                if closed is not None and is_rep:
                    if closed["has_q"]:
                        return True
                    branches = [b.strip() for b in closed["branches"]]
                    if len(branches) >= 2:
                        if any(not b for b in branches):
                            return True
                        leads: Set[str] = set()
                        for b in branches:
                            if b.startswith((".", "\\w", "\\d", "\\s", "[")):
                                return True
                            lead = b[:2].lower() if b.startswith("\\") and len(b) >= 2 else b[:1].lower()
                            if lead in leads:
                                return True
                            leads.add(lead)
                if stack:
                    stack[-1]["has_q"] = True
                i = end_idx
            elif closed is not None and closed["has_q"] and stack:
                stack[-1]["has_q"] = True
        elif ch in ("*", "+", "?", "{"):
            q = _scan_quantifier_at(pattern, i)
            if q is not None:
                if stack:
                    stack[-1]["has_q"] = True
                i = q[0]
            else:
                if stack:
                    stack[-1]["branches"][-1] += ch
                i += 1
        else:
            if stack:
                stack[-1]["branches"][-1] += ch
            i += 1
    return False


def _rss_child_text(item: ET.Element, *names: str) -> str:
    for child in item:
        tag = child.tag.split("}")[-1].lower()
        if tag in names and child.text:
            return child.text.strip()
    return ""


def parse_nodeseek_rss(xml_text: str) -> List[Dict[str, Any]]:
    if not xml_text or not xml_text.strip():
        return []
    try:
        root = ET.fromstring(xml_text.strip())
    except Exception:
        return []
    items: List[Dict[str, Any]] = []
    seen: Set[int] = set()
    for elem in root.iter():
        if elem.tag.split("}")[-1].lower() != "item":
            continue
        title = _rss_child_text(elem, "title")
        if not title:
            continue
        link = _rss_child_text(elem, "link")
        guid = _rss_child_text(elem, "guid")
        m = POST_ID_RE.search(link) or POST_ID_RE.search(guid)
        post_id = int(m.group(1)) if m else (int(guid) if guid.isdigit() else 0)
        if post_id <= 0 or post_id in seen:
            continue
        seen.add(post_id)
        raw_cat = _rss_child_text(elem, "category")
        low_cat = raw_cat.lower()
        cat_key = low_cat if low_cat in DEFAULT_CATEGORY_NAMES else CATEGORY_NAME_TO_KEY.get(low_cat, low_cat)
        cat_name = DEFAULT_CATEGORY_NAMES.get(cat_key, raw_cat)
        author = _rss_child_text(elem, "creator", "author")
        raw_desc = _rss_child_text(elem, "description", "encoded")
        excerpt = strip_html_to_text(raw_desc, 300)
        items.append({
            "postId": post_id,
            "title": title,
            "link": link or ("https://www.nodeseek.com/post-%d-1" % post_id),
            "categoryKey": cat_key,
            "categoryName": cat_name,
            "author": author,
            "rawDescription": raw_desc,
            "excerpt": excerpt,
        })
    return items


def fetch_nodeseek_rss_cached(
    config: Dict[str, Any],
    state: Dict[str, Any],
    cache_slot: Dict[str, Any],
    etag_prefix: str = "_kwRss",
    max_age_sec: float = 5.0,
) -> Tuple[Optional[List[Dict[str, Any]]], bool, Optional[str]]:
    now_m = time.monotonic()
    if cache_slot.get("items") is not None and (now_m - float(cache_slot.get("fetchedAt", 0.0))) <= max_age_sec:
        return cache_slot["items"], False, None
    rss_url = endpoint_nodeseek_rss(config)
    headers = {
        "Accept": "application/rss+xml, application/xml, text/xml, */*",
        "User-Agent": DEFAULT_USER_AGENT,
    }
    etag_key = etag_prefix + "Etag"
    lastmod_key = etag_prefix + "LastMod"
    etag = str(state.get(etag_key) or "").strip()
    lastmod = str(state.get(lastmod_key) or "").strip()
    if etag:
        headers["If-None-Match"] = etag
    if lastmod:
        headers["If-Modified-Since"] = lastmod
    try:
        status, resp_hdrs, _, body = http_request(
            url=rss_url,
            method="GET",
            headers=headers,
            timeout=DEFAULT_HTTP_TIMEOUT,
            proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
            follow_redirects=True,
        )
    except Exception as err:
        return None, False, str(err)[:160]
    if status == 304:
        return cache_slot.get("items") or [], True, None
    if status != 200:
        return None, False, "NodeSeek RSS HTTP %d" % status
    if resp_hdrs.get("etag"):
        state[etag_key] = resp_hdrs["etag"]
    if resp_hdrs.get("last-modified"):
        state[lastmod_key] = resp_hdrs["last-modified"]
    parsed = parse_nodeseek_rss(body)
    cache_slot["items"] = parsed
    cache_slot["fetchedAt"] = now_m
    return parsed, False, None


# ── Module 2: RADAR_KEYWORD (RADAR_KEYWORD_HIT) ───────────────────────────────

def _rule_matches_topic(topic: Dict[str, Any], rule: Dict[str, Any]) -> bool:
    if not rule.get("isEnabled", True):
        return False
    req_slug = str(rule.get("categorySlug") or "").strip().lower()
    if req_slug:
        tk = str(topic.get("categoryKey") or "").strip().lower()
        tn = str(topic.get("categoryName") or "").strip().lower()
        mapped = DEFAULT_CATEGORY_NAMES.get(req_slug, "").lower()
        if tk != req_slug and tn != req_slug and (not mapped or tn != mapped):
            return False
    title = str(topic.get("title") or "")
    excerpt = str(topic.get("excerpt") or "")
    searchable = (title + "\n" + excerpt) if excerpt else title
    searchable_low = searchable.lower()
    excl_raw = str(rule.get("excludeWords") or "").strip()
    if excl_raw:
        for term in EXCLUDE_SPLIT_RE.split(excl_raw):
            t = term.strip().lower()
            if t and t in searchable_low:
                return False
    kw = str(rule.get("keyword") or "").strip()
    if not kw:
        return False
    mode = str(rule.get("matchMode") or "CONTAINS").strip().upper()
    if mode == "REGEX":
        if is_potentially_unsafe_regex(kw):
            return False
        try:
            rx = re.compile(kw, re.IGNORECASE)
            return bool(rx.search(title[:MAX_REGEX_SCAN_CHARS]) or (excerpt and rx.search(excerpt[:MAX_REGEX_SCAN_CHARS])))
        except re.error:
            return False
    kw_low = kw.lower()
    return (kw_low in title.lower()) or (bool(excerpt) and kw_low in excerpt.lower())


def run_module_radar_keyword(
    base_dir: str,
    config: Dict[str, Any],
    state: Dict[str, Any],
    selected_types: Set[str],
    rss_cache: Dict[str, Any],
) -> None:
    rules = [r for r in (config.get("keywordRules") or []) if isinstance(r, dict) and r.get("isEnabled", True)]
    if "RADAR_KEYWORD_HIT" not in selected_types or not rules:
        get_module_state(state, "RADAR_KEYWORD")["status"] = "DISABLED"
        return

    items, not_modified, err = fetch_nodeseek_rss_cached(config, state, rss_cache, etag_prefix="_kwRss")
    if err is not None:
        mark_module_error_backoff(state, "RADAR_KEYWORD", err)
        return
    if not_modified or not items:
        mark_module_healthy(state, "RADAR_KEYWORD", hits_added=0)
        return

    wm = state.setdefault("watermarks", {})
    last_post_id = parse_int_lenient(wm.get("lastKeywordRssPostId"), 0)
    if last_post_id == 0 and not state.get("_kwRssBaselineSeeded"):
        max_id = max(int(it["postId"]) for it in items)
        wm["lastKeywordRssPostId"] = max_id
        state["_kwRssBaselineSeeded"] = True
        mark_module_healthy(state, "RADAR_KEYWORD", hits_added=0)
        return

    state["_kwRssBaselineSeeded"] = True
    new_items = sorted([it for it in items if int(it["postId"]) > last_post_id], key=lambda it: int(it["postId"]))
    max_seen = last_post_id
    hits = 0
    origin = endpoint_nodeseek_origin(config)
    for it in new_items:
        pid = int(it["postId"])
        max_seen = max(max_seen, pid)
        matched_rule = None
        for r in rules:
            if _rule_matches_topic(it, r):
                matched_rule = r
                break
        if matched_rule is None:
            continue
        kw = str(matched_rule.get("keyword") or "").strip()
        topic_url = str(it.get("link") or ("%s/post-%d-1" % (origin, pid)))
        cat_name = str(it.get("categoryName") or "")
        author = str(it.get("author") or "未知")
        excerpt = str(it.get("excerpt") or "")
        msg_lines = []
        meta_line = ("版块：%s · " % cat_name if cat_name else "") + ("作者：%s" % author)
        msg_lines.append(meta_line)
        if excerpt:
            msg_lines.append("摘要：%s" % excerpt)
        msg_lines.append("链接：%s" % topic_url)
        emit_cloud_hit(
            base_dir=base_dir,
            config=config,
            telegram_type="RADAR_KEYWORD_HIT",
            dedup_key="kw:%d:%s" % (pid, kw.lower()),
            title="📡 雷达命中 [%s]：%s" % (kw, it["title"]),
            message="\n".join(msg_lines),
            summary=excerpt,
            target_url=topic_url,
            topic_id=pid,
            matched_keyword=kw,
            actor_name=author,
            category_name=cat_name,
        )
        hits += 1
    wm["lastKeywordRssPostId"] = max_seen
    mark_module_healthy(state, "RADAR_KEYWORD", hits_added=hits)


# ── Module 3: RADAR_TRACKED (RADAR_TRACKED_REPLY) ─────────────────────────────

def _fetch_post_temp_script(
    config: Dict[str, Any],
    state: Dict[str, Any],
    topic_id: int,
    page: int,
) -> Tuple[Optional[Dict[str, Any]], Optional[Tuple[str, str]], Optional[str]]:
    origin = endpoint_nodeseek_origin(config)
    cookie_hdr = get_nodeseek_cookie_header(state)
    ua = str((config.get("nodeSeekAuth") or {}).get("userAgent") or DEFAULT_USER_AGENT).strip() or DEFAULT_USER_AGENT
    headers = {
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "User-Agent": ua,
        "Referer": origin + "/",
    }
    if cookie_hdr:
        headers["Cookie"] = cookie_hdr
    url = "%s/post-%d-%d" % (origin, topic_id, max(1, page))
    status, resp_hdrs, set_cookies, body = http_request(
        url=url,
        method="GET",
        headers=headers,
        timeout=DEFAULT_HTTP_TIMEOUT,
        proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
        follow_redirects=False,
    )
    if apply_set_cookie_rotation(state, set_cookies):
        set_active_redaction_context(config, state)
    blocked = detect_nodeseek_block_or_auth(status, resp_hdrs, body, expect_temp_script=True)
    if blocked is not None:
        return None, blocked, None
    if status != 200:
        return None, None, "HTTP %d on /post-%d-%d" % (status, topic_id, page)
    m = TEMP_SCRIPT_RE.search(body)
    if not m:
        return None, ("PAUSED_CF_CHALLENGE", "帖子页面未找到 temp-script（疑似安全验证）"), None
    try:
        raw_b64 = m.group(1).strip()
        decoded = base64.b64decode(raw_b64).decode("utf-8")
        cfg_obj = json.loads(decoded)
    except Exception as err:
        return None, None, "temp-script 解析失败: %s" % str(err)[:100]
    if not isinstance(cfg_obj, dict):
        return None, None, "temp-script 格式无效"
    if cookie_hdr and cfg_obj.get("user") is None:
        return None, ("PAUSED_AUTH_EXPIRED", "NodeSeek 帖子页面返回游客态，会话 Cookie 已过期"), None
    return cfg_obj, None, None


def run_module_radar_tracked(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    topics = [t for t in (config.get("trackedTopics") or []) if isinstance(t, dict) and t.get("isActive", True)]
    if "RADAR_TRACKED_REPLY" not in selected_types or not topics:
        get_module_state(state, "RADAR_TRACKED")["status"] = "DISABLED"
        return

    mod = get_module_state(state, "RADAR_TRACKED")
    if mod.get("status") in ("PAUSED_AUTH_EXPIRED", "PAUSED_CF_CHALLENGE"):
        return

    wm = state.setdefault("watermarks", {})
    floor_map = wm.setdefault("trackedTopicMaxFloors", {})
    if not isinstance(floor_map, dict):
        floor_map = {}
        wm["trackedTopicMaxFloors"] = floor_map
    auth = config.get("nodeSeekAuth") or {}
    bound_uid = parse_int_lenient(auth.get("boundUid"), 0)
    bound_username = str(auth.get("boundUsername") or "").strip().lower()
    origin = endpoint_nodeseek_origin(config)
    hits = 0

    for t in topics[:20]:
        tid = parse_int_lenient(t.get("topicId"), 0)
        if tid <= 0:
            continue
        tk = str(tid)
        cfg_floor = parse_int_lenient(t.get("lastKnownFloor"), -1)
        stored_floor = parse_int_lenient(floor_map.get(tk), -1)
        last_floor = max(cfg_floor, stored_floor)
        req_page = page_for_floor(last_floor) if last_floor > 0 else 1
        cfg_obj, blk, err = _fetch_post_temp_script(config, state, tid, req_page)
        if blk is not None:
            trip_module_circuit_breaker(base_dir, config, state, "RADAR_TRACKED", blk[0], blk[1])
            return
        if err is not None or cfg_obj is None:
            mark_module_error_backoff(state, "RADAR_TRACKED", err or "追更贴抓取失败")
            return
        post_data = cfg_obj.get("postData") if isinstance(cfg_obj.get("postData"), dict) else {}
        page_count = max(1, parse_int_lenient(post_data.get("postPageCount"), 1))
        merged_comments: Dict[int, Dict[str, Any]] = {}
        for c in (post_data.get("comments") if isinstance(post_data.get("comments"), list) else []):
            if isinstance(c, dict):
                merged_comments[parse_int_lenient(c.get("floorIndex"), 0)] = c
        if page_count > req_page:
            cfg_obj2, blk2, err2 = _fetch_post_temp_script(config, state, tid, page_count)
            if blk2 is not None:
                trip_module_circuit_breaker(base_dir, config, state, "RADAR_TRACKED", blk2[0], blk2[1])
                return
            if err2 is None and cfg_obj2 and isinstance(cfg_obj2.get("postData"), dict):
                post_data = cfg_obj2["postData"]
                for c in (post_data.get("comments") if isinstance(post_data.get("comments"), list) else []):
                    if isinstance(c, dict):
                        merged_comments[parse_int_lenient(c.get("floorIndex"), 0)] = c

        comments = list(merged_comments.values())
        floors = [parse_int_lenient(c.get("floorIndex"), 0) for c in comments if isinstance(c, dict)]
        max_floor = max(floors) if floors else max(0, last_floor)
        if last_floor < 0:
            floor_map[tk] = max_floor
            continue
        if max_floor <= last_floor:
            floor_map[tk] = last_floor
            continue

        new_others: List[Dict[str, Any]] = []
        for c in comments:
            if not isinstance(c, dict):
                continue
            fl = parse_int_lenient(c.get("floorIndex"), 0)
            if fl <= last_floor:
                continue
            poster = c.get("poster") if isinstance(c.get("poster"), dict) else {}
            p_uid = parse_int_lenient(poster.get("uid") or poster.get("member_id") or poster.get("id"), 0)
            p_name = str(poster.get("name") or poster.get("member_name") or "").strip()
            if (bound_uid > 0 and p_uid == bound_uid) or (bound_username and p_name.lower() == bound_username):
                continue
            new_others.append(c)

        floor_map[tk] = max_floor
        if not new_others:
            continue
        latest = max(new_others, key=lambda c: parse_int_lenient(c.get("floorIndex"), 0))
        target_fl = parse_int_lenient(latest.get("floorIndex"), max_floor)
        poster = latest.get("poster") if isinstance(latest.get("poster"), dict) else {}
        actor = str(poster.get("name") or poster.get("member_name") or "未知").strip()
        snippet = strip_html_to_text(str(latest.get("markdown") or ""), 220)
        title_txt = str(post_data.get("title") or t.get("title") or ("主题 #%d" % tid)).strip()
        cat_name = str(post_data.get("categoryWord") or t.get("categoryName") or "").strip()
        topic_url = "%s/post-%d-%d#%d" % (origin, tid, page_for_floor(target_fl), target_fl)
        msg_lines = ["楼层：#%d · 回复人：%s" % (target_fl, actor)]
        if snippet:
            msg_lines.append("内容：%s" % snippet)
        msg_lines.append("链接：%s" % topic_url)
        emit_cloud_hit(
            base_dir=base_dir,
            config=config,
            telegram_type="RADAR_TRACKED_REPLY",
            dedup_key="tracked:%d:%d" % (tid, target_fl),
            title="💬 追更贴新回复 (+%d)：%s" % (len(new_others), title_txt),
            message="\n".join(msg_lines),
            summary=snippet,
            target_url=topic_url,
            topic_id=tid,
            target_floor=target_fl,
            actor_name=actor,
            category_name=cat_name,
            metadata={"newReplyCount": str(len(new_others))},
        )
        hits += 1

    mark_module_healthy(state, "RADAR_TRACKED", hits_added=hits)


# ── Module 4: FLEET_PROBE (PROBE_OFFLINE, PROBE_RECOVERED, TRAFFIC_THRESHOLD) ─

def _parse_iso_or_epoch_ms(val: Any) -> int:
    if val is None or isinstance(val, bool):
        return 0
    if isinstance(val, (int, float)):
        iv = int(val)
        if iv >= 1000000000000:
            return iv
        if iv >= 1000000000:
            return iv * 1000
        return 0
    s = str(val).strip()
    if not s:
        return 0
    if s.isdigit():
        return _parse_iso_or_epoch_ms(int(s))
    try:
        iso = s[:-1] + "+00:00" if s.endswith("Z") else s
        dt = datetime.datetime.fromisoformat(iso)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return int(dt.timestamp() * 1000)
    except Exception:
        return 0


def _resolve_probe_online(explicit_online: Optional[bool], last_active_ms: int, uptime: int, now_ms: int) -> bool:
    if explicit_online is not None:
        return explicit_online
    if last_active_ms > 0:
        return (now_ms - last_active_ms) <= PROBE_OFFLINE_THRESHOLD_MS
    return uptime > 0


def _parse_nezha_items(panel_id: str, root: Any, now_ms: int) -> List[Dict[str, Any]]:
    rows = root if isinstance(root, list) else (
        root.get("data") if isinstance(root, dict) and isinstance(root.get("data"), list) else (
            root.get("result") if isinstance(root, dict) and isinstance(root.get("result"), list) else []
        )
    )
    out: List[Dict[str, Any]] = []
    for item in rows:
        if not isinstance(item, dict):
            continue
        rid = str(item.get("id") if item.get("id") is not None else item.get("ID") or "").strip()
        if not rid:
            continue
        name = str(item.get("name") or item.get("Name") or ("Node #" + rid)).strip()
        host = item.get("host") if isinstance(item.get("host"), dict) else (item.get("Host") if isinstance(item.get("Host"), dict) else {})
        st = item.get("state") if isinstance(item.get("state"), dict) else (
            item.get("status") if isinstance(item.get("status"), dict) else (item.get("Status") if isinstance(item.get("Status"), dict) else {})
        )
        cc = str(item.get("country_code") or host.get("country_code") or host.get("CountryCode") or "").strip()
        net_in = parse_int_lenient(st.get("net_in_transfer") if "net_in_transfer" in st else st.get("NetInTransfer"), 0)
        net_out = parse_int_lenient(st.get("net_out_transfer") if "net_out_transfer" in st else st.get("NetOutTransfer"), 0)
        uptime = parse_int_lenient(st.get("uptime") if "uptime" in st else st.get("Uptime"), 0)
        last_active = _parse_iso_or_epoch_ms(item.get("last_active") if "last_active" in item else item.get("LastActive"))
        explicit = parse_bool_optional(item.get("online") if "online" in item else item.get("is_online"))
        is_online = _resolve_probe_online(explicit, last_active, uptime, now_ms)
        t_limit = parse_int_lenient(item.get("traffic_limit"), 0)
        out.append({
            "panelId": panel_id,
            "remoteServerId": rid,
            "probeKey": "%s:%s" % (panel_id, rid),
            "name": name,
            "flagEmoji": country_code_to_flag(cc),
            "transferBytes": max(0, net_in) + max(0, net_out),
            "trafficLimitBytes": t_limit if t_limit > 0 else None,
            "isOnline": is_online,
        })
    return out


def _fetch_komari_panel(panel_id: str, base_url: str, token: str, proxy_url: str, now_ms: int) -> Optional[List[Dict[str, Any]]]:
    hdrs: Dict[str, str] = {"Accept": "application/json", "User-Agent": DEFAULT_USER_AGENT}
    if token:
        if "=" in token and not token.lower().startswith("bearer "):
            hdrs["Cookie"] = token
        else:
            hdrs["Authorization"] = token if token.lower().startswith("bearer ") else ("Bearer " + token)
            hdrs["X-API-Key"] = token
    code, _, _, body = http_request(base_url + "/api/nodes", headers=hdrs, proxy_url=proxy_url)
    if code in (401, 403) and token and "=" not in token:
        hdrs_c = {"Accept": "application/json", "User-Agent": DEFAULT_USER_AGENT, "Cookie": "session_token=" + token}
        code2, _, _, body2 = http_request(base_url + "/api/nodes", headers=hdrs_c, proxy_url=proxy_url)
        if 200 <= code2 < 300:
            code, body, hdrs = code2, body2, hdrs_c
    root = None
    if 200 <= code < 300:
        try:
            root = json.loads(body)
        except Exception:
            root = None
    if root is None:
        rpc_hdrs = dict(hdrs)
        rpc_hdrs["Content-Type"] = "application/json"
        rc, _, _, rb = http_request(
            base_url + "/api/rpc2",
            method="POST",
            headers=rpc_hdrs,
            body_bytes=b'{"jsonrpc":"2.0","id":1,"method":"common:getNodes"}',
            proxy_url=proxy_url,
        )
        if 200 <= rc < 300:
            try:
                root = json.loads(rb)
            except Exception:
                root = None
    if root is None:
        return None
    container = root if isinstance(root, list) else (
        root.get("data") if isinstance(root, dict) and root.get("data") is not None else (
            root.get("result") if isinstance(root, dict) and root.get("result") is not None else (
                root.get("nodes") if isinstance(root, dict) else None
            )
        )
    )
    node_objs: List[Dict[str, Any]] = []
    if isinstance(container, list):
        node_objs = [x for x in container if isinstance(x, dict)]
    elif isinstance(container, dict):
        for k, v in container.items():
            if isinstance(v, dict):
                cp = dict(v)
                cp.setdefault("uuid", k)
                node_objs.append(cp)
    else:
        return None
    if node_objs and not any(("uuid" in n or "cpu_cores" in n or "cpu_name" in n or "region" in n) for n in node_objs):
        return None

    # Enrich live telemetry via /api/rpc2 common:getNodesLatestStatus -> fallback /api/recent
    live_map: Dict[str, Dict[str, Any]] = {}
    full_snapshot = False
    rpc_hdrs = dict(hdrs)
    rpc_hdrs["Content-Type"] = "application/json"
    sc, _, _, sb = http_request(
        base_url + "/api/rpc2",
        method="POST",
        headers=rpc_hdrs,
        body_bytes=b'{"jsonrpc":"2.0","id":2,"method":"common:getNodesLatestStatus"}',
        proxy_url=proxy_url,
    )
    if 200 <= sc < 300:
        try:
            s_root = json.loads(sb)
            res = s_root.get("result") if isinstance(s_root, dict) else None
            if isinstance(res, dict):
                full_snapshot = True
                for uk, uv in res.items():
                    if isinstance(uv, dict):
                        live_map[str(uk)] = uv
        except Exception:
            pass
    if not live_map:
        rc, _, _, rb = http_request(base_url + "/api/recent", headers=hdrs, proxy_url=proxy_url)
        if 200 <= rc < 300:
            try:
                r_root = json.loads(rb)
                data_el = r_root.get("data") if isinstance(r_root, dict) else r_root
                if isinstance(data_el, dict):
                    full_snapshot = True
                    for uk, uv in data_el.items():
                        if isinstance(uv, dict):
                            live_map[str(uk)] = uv
                elif isinstance(data_el, list):
                    for item in data_el:
                        if isinstance(item, dict):
                            uk = str(item.get("uuid") or item.get("client") or item.get("id") or "")
                            if uk:
                                live_map[uk] = item
            except Exception:
                pass

    out: List[Dict[str, Any]] = []
    for n in node_objs:
        uid = str(n.get("uuid") or n.get("id") or "").strip()
        if not uid:
            continue
        live = live_map.get(uid) or {}
        net_obj = live.get("network") if isinstance(live.get("network"), dict) else {}
        net_in = parse_int_lenient(
            live.get("net_total_down") if "net_total_down" in live else net_obj.get("totalDown"), 0
        )
        net_out = parse_int_lenient(
            live.get("net_total_up") if "net_total_up" in live else net_obj.get("totalUp"), 0
        )
        uptime = parse_int_lenient(live.get("uptime"), 0)
        last_active = _parse_iso_or_epoch_ms(live.get("time") or live.get("updated_at") or n.get("updated_at"))
        explicit = parse_bool_optional(live.get("online") if "online" in live else n.get("online"))
        if not live and full_snapshot:
            is_online = False
        else:
            is_online = _resolve_probe_online(explicit, last_active, uptime, now_ms)
        t_limit = parse_int_lenient(n.get("traffic_limit"), 0)
        region = str(n.get("region") or "").strip()
        flag = region if (region and ord(region[0]) > 127) else country_code_to_flag(region)
        out.append({
            "panelId": panel_id,
            "remoteServerId": uid,
            "probeKey": "%s:%s" % (panel_id, uid),
            "name": str(n.get("name") or uid).strip(),
            "flagEmoji": flag,
            "transferBytes": max(0, net_in) + max(0, net_out),
            "trafficLimitBytes": t_limit if t_limit > 0 else None,
            "isOnline": is_online,
        })
    return out


def _fetch_panel_snapshots(panel: Dict[str, Any], proxy_url: str, now_ms: int) -> Tuple[Optional[List[Dict[str, Any]]], Optional[str]]:
    pid = str(panel.get("id") or "").strip()
    base = str(panel.get("baseUrl") or "").strip().rstrip("/")
    if not pid or not base:
        return None, "面板地址为空"
    ptype = str(panel.get("panelType") or "AUTO").strip().upper()
    token = str(panel.get("apiToken") or "").strip()

    def _try_v1() -> Optional[List[Dict[str, Any]]]:
        hdrs = {"Accept": "application/json", "User-Agent": DEFAULT_USER_AGENT}
        if token:
            if "=" in token and not token.lower().startswith("bearer "):
                hdrs["Cookie"] = token
            else:
                hdrs["Authorization"] = token if token.lower().startswith("bearer ") else ("Bearer " + token)
        code, _, _, body = http_request(base + "/api/v1/server", headers=hdrs, proxy_url=proxy_url)
        if code in (401, 403) and token and "=" not in token:
            hdrs2 = {"Accept": "application/json", "User-Agent": DEFAULT_USER_AGENT, "Cookie": "nz-jwt=" + token}
            code, _, _, body = http_request(base + "/api/v1/server", headers=hdrs2, proxy_url=proxy_url)
        if not (200 <= code < 300):
            return None
        try:
            root = json.loads(body)
        except Exception:
            return None
        if isinstance(root, dict) and isinstance(root.get("data"), list):
            return _parse_nezha_items(pid, root, now_ms)
        return None

    def _try_v0() -> Optional[List[Dict[str, Any]]]:
        hdrs = {"Accept": "application/json", "User-Agent": DEFAULT_USER_AGENT}
        if token:
            hdrs["Authorization"] = token
        for ep in ("/api/v1/server/details", "/api/v1/server/list"):
            code, _, _, body = http_request(base + ep, headers=hdrs, proxy_url=proxy_url)
            if not (200 <= code < 300):
                continue
            try:
                root = json.loads(body)
            except Exception:
                continue
            if isinstance(root, dict) and (isinstance(root.get("result"), list) or isinstance(root.get("data"), list)):
                return _parse_nezha_items(pid, root, now_ms)
        return None

    try:
        if ptype == "KOMARI":
            res = _fetch_komari_panel(pid, base, token, proxy_url, now_ms)
            return (res, None) if res is not None else (None, "Komari 接口请求失败")
        if ptype == "NEZHA_V1":
            res = _try_v1()
            return (res, None) if res is not None else (None, "哪吒 v1 接口请求失败")
        if ptype == "NEZHA_V0":
            res = _try_v0()
            return (res, None) if res is not None else (None, "哪吒 v0 接口请求失败")
        for fn in (lambda: _fetch_komari_panel(pid, base, token, proxy_url, now_ms), _try_v1, _try_v0):
            res = fn()
            if res is not None:
                return res, None
        return None, "未能自动识别探针协议"
    except Exception as err:
        return None, str(err)[:160]


def _clamp_day_date(year: int, month: int, desired_day: int) -> datetime.date:
    max_day = calendar.monthrange(year, month)[1]
    return datetime.date(year, month, max(1, min(desired_day, max_day)))


def _resolve_traffic_cycle(today: datetime.date, reset_day: int) -> Tuple[datetime.date, datetime.date]:
    rd = max(1, min(31, int(reset_day or 1)))
    this_reset = _clamp_day_date(today.year, today.month, rd)
    if today >= this_reset:
        ny, nm = (today.year + 1, 1) if today.month == 12 else (today.year, today.month + 1)
        return this_reset, _clamp_day_date(ny, nm, rd)
    py, pm = (today.year - 1, 12) if today.month == 1 else (today.year, today.month - 1)
    return _clamp_day_date(py, pm, rd), this_reset


def run_module_fleet_probe(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    want_off = "PROBE_OFFLINE" in selected_types
    want_rec = "PROBE_RECOVERED" in selected_types
    want_trf = "TRAFFIC_THRESHOLD" in selected_types
    panels = [p for p in (config.get("probePanels") or []) if isinstance(p, dict) and p.get("enabled", True)]
    if not (want_off or want_rec or want_trf) or not panels:
        get_module_state(state, "FLEET_PROBE")["status"] = "DISABLED"
        return

    proxy_url = str(config.get("outboundProxyUrl") or "").strip()
    now_ms = now_millis()
    today = today_cn_date()

    # Map linked renewalTargets by linkedProbeKey for traffic quotas & reset days
    assets_by_key: Dict[str, Dict[str, Any]] = {}
    for rt in (config.get("renewalTargets") or []):
        if isinstance(rt, dict):
            lk = str(rt.get("linkedProbeKey") or "").strip()
            if lk and lk not in assets_by_key:
                assets_by_key[lk] = rt

    pstate = state.setdefault("_probeState", {})
    last_online: Dict[str, bool] = pstate.setdefault("lastOnline", {})
    strikes: Dict[str, int] = pstate.setdefault("offlineStrikes", {})
    active_outages: List[str] = list(pstate.get("activeOutages") or [])
    active_outage_set: Set[str] = set(active_outages)
    notified_traffic: Set[str] = set(pstate.get("notifiedTrafficCycles") or [])

    succeeded = 0
    last_err: Optional[str] = None
    hits = 0

    for panel in panels:
        snaps, err = _fetch_panel_snapshots(panel, proxy_url, now_ms)
        if snaps is None:
            last_err = err
            continue
        succeeded += 1
        panel_name = str(panel.get("name") or panel.get("baseUrl") or "探针面板").strip()
        notify_off = bool(panel.get("notifyOnOffline", True))
        notify_rec = bool(panel.get("notifyOnRecovery", False))

        for s in snaps:
            pk = s["probeKey"]
            is_on = bool(s["isOnline"])
            prefix = (s["flagEmoji"] + " ") if s["flagEmoji"] else ""
            sname = s["name"]

            # 2-strike consecutive offline debounce
            if is_on:
                strikes[pk] = 0
                if pk in active_outage_set:
                    active_outage_set.remove(pk)
                    if want_rec and notify_rec:
                        emit_cloud_hit(
                            base_dir=base_dir,
                            config=config,
                            telegram_type="PROBE_RECOVERED",
                            dedup_key="probe_rec:%s:%d" % (pk, now_ms // 60000),
                            title="🟢 探针恢复：%s%s" % (prefix, sname),
                            message="面板：%s\n节点：%s%s 已重新上线\n标识：%s" % (panel_name, prefix, sname, pk),
                            summary="%s 已重新上线" % sname,
                            metadata={"panelName": panel_name, "probeKey": pk},
                        )
                        hits += 1
                last_online[pk] = True
            else:
                prev_on = last_online.get(pk)
                prev_strikes = parse_int_lenient(strikes.get(pk), 0)
                if prev_on is True or prev_strikes > 0:
                    next_strikes = prev_strikes + 1
                    strikes[pk] = next_strikes
                    if next_strikes >= 2:
                        last_online[pk] = False
                        if pk not in active_outage_set:
                            active_outage_set.add(pk)
                            if want_off and notify_off:
                                emit_cloud_hit(
                                    base_dir=base_dir,
                                    config=config,
                                    telegram_type="PROBE_OFFLINE",
                                    dedup_key="probe_off:%s:%d" % (pk, now_ms // 60000),
                                    title="🔴 探针离线：%s%s" % (prefix, sname),
                                    message="面板：%s\n节点：%s%s（连续 2 次探测离线）\n标识：%s" % (panel_name, prefix, sname, pk),
                                    summary="%s 连续离线" % sname,
                                    metadata={"panelName": panel_name, "probeKey": pk},
                                )
                                hits += 1
                else:
                    last_online[pk] = False

            # Billing-cycle traffic threshold check
            if want_trf:
                linked = assets_by_key.get(pk)
                limit_bytes = s.get("trafficLimitBytes")
                if not limit_bytes and linked and linked.get("monthlyTrafficQuotaGb"):
                    qgb = parse_float_lenient(linked.get("monthlyTrafficQuotaGb"), 0.0)
                    if qgb > 0:
                        limit_bytes = int(qgb * (1024 ** 3))
                if limit_bytes and limit_bytes > 0:
                    used = max(0, int(s.get("transferBytes") or 0))
                    ratio = used / float(limit_bytes)
                    reset_day = 1
                    if linked:
                        if linked.get("trafficResetDay"):
                            reset_day = parse_int_lenient(linked.get("trafficResetDay"), 1)
                        elif linked.get("expiryDateIso"):
                            try:
                                reset_day = datetime.date.fromisoformat(str(linked["expiryDateIso"])[:10]).day
                            except Exception:
                                reset_day = 1
                    c_start, c_next = _resolve_traffic_cycle(today, reset_day)
                    cycle_key = "%s:%s" % (pk, c_start.isoformat())
                    # Prune stale keys for this probeKey
                    notified_traffic = {k for k in notified_traffic if not (k.startswith(pk + ":") and k != cycle_key)}
                    if ratio >= TRAFFIC_ALERT_THRESHOLD_RATIO and cycle_key not in notified_traffic:
                        notified_traffic.add(cycle_key)
                        pct = min(999, int(round(ratio * 100.0)))
                        emit_cloud_hit(
                            base_dir=base_dir,
                            config=config,
                            telegram_type="TRAFFIC_THRESHOLD",
                            dedup_key="traffic:%s" % cycle_key,
                            title="⚠️ 流量预警 %d%%：%s%s" % (pct, prefix, sname),
                            message="面板：%s\n已用：%s / %s (%d%%)\n下次重置：%s" % (
                                panel_name, format_gib(used), format_gib(limit_bytes), pct, c_next.isoformat()
                            ),
                            summary="已用 %d%%" % pct,
                            metadata={"probeKey": pk, "usagePercent": str(pct)},
                        )
                        hits += 1
                    elif ratio < TRAFFIC_ALERT_REARM_RATIO and cycle_key in notified_traffic:
                        notified_traffic.discard(cycle_key)

    pstate["activeOutages"] = sorted(active_outage_set)
    pstate["notifiedTrafficCycles"] = sorted(notified_traffic)
    if succeeded == 0 and last_err:
        mark_module_error_backoff(state, "FLEET_PROBE", last_err)
    else:
        mark_module_healthy(state, "FLEET_PROBE", hits_added=hits)


# ── Module 5: ASSET_RENEWAL (VPS + RDAP + TLS Leaf Cert) ──────────────────────

def _rdap_lookup_expiry_iso(config: Dict[str, Any], domain: str) -> Optional[str]:
    clean = (domain or "").strip().strip(".").lower()
    if not clean or "." not in clean:
        return None
    url = endpoint_rdap_base(config) + urllib.parse.quote(clean)
    try:
        code, _, _, body = http_request(
            url=url,
            method="GET",
            headers={"Accept": "application/rdap+json, application/json;q=0.9", "User-Agent": "Anode-RDAP/1.0"},
            timeout=10.0,
            proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
            follow_redirects=True,
        )
    except Exception:
        return None
    if code != 200:
        return None
    try:
        root = json.loads(body)
    except Exception:
        return None
    events = root.get("events") if isinstance(root, dict) else None
    if not isinstance(events, list):
        return None
    for ev in events:
        if not isinstance(ev, dict):
            continue
        action = str(ev.get("eventAction") or "").strip().lower()
        if action in ("expiration", "soft expiration", "registrar expiration", "registry expiration"):
            ev_date = str(ev.get("eventDate") or "").strip()
            if len(ev_date) >= 10:
                try:
                    return datetime.date.fromisoformat(ev_date[:10]).isoformat()
                except Exception:
                    continue
    return None


def _inspect_tls_not_after_date(host: str, port: int, proxy_url: str = "") -> Tuple[Optional[datetime.date], bool]:
    clean_host = (host or "").strip().strip(".")
    if not clean_host:
        return None, False
    safe_port = max(1, min(65535, int(port or 443)))
    ctx = ssl.create_default_context()
    low_proxy = (proxy_url or "").strip().lower()
    sock: Optional[socket.socket] = None
    try:
        if low_proxy.startswith("socks5://") or low_proxy.startswith("socks5h://"):
            raw = open_socks5_tunnel(proxy_url.strip(), clean_host, safe_port, timeout=10.0)
        else:
            raw = socket.create_connection((clean_host, safe_port), timeout=10.0)
        sock = raw
        with ctx.wrap_socket(raw, server_hostname=clean_host) as ssock:
            cert = ssock.getpeercert()
            not_after = cert.get("notAfter") if isinstance(cert, dict) else None
            if not_after:
                ts = ssl.cert_time_to_seconds(not_after)
                dt = datetime.datetime.fromtimestamp(ts, tz=CN_TZ).date()
                return dt, False
    except ssl.SSLCertVerificationError as err:
        if "expired" in str(err).lower():
            return today_cn_date() - datetime.timedelta(days=1), True
        return None, False
    except Exception:
        return None, False
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
    return None, False


def _renewal_milestone_bucket(days_rem: int) -> str:
    if days_rem < 0:
        return "overdue"
    if days_rem == 0:
        return "day0"
    if days_rem <= 1:
        return "day1"
    if days_rem <= 3:
        return "day3"
    return "window"


def _status_badge_cn(days_rem: int) -> str:
    if days_rem < 0:
        return "已逾期 %d 天" % (-days_rem)
    if days_rem == 0:
        return "今日到期"
    return "剩余 %d 天" % days_rem


def run_module_asset_renewal(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    targets = [t for t in (config.get("renewalTargets") or []) if isinstance(t, dict)]
    if "ASSET_RENEWAL" not in selected_types or not targets:
        get_module_state(state, "ASSET_RENEWAL")["status"] = "DISABLED"
        return

    today = today_cn_date()
    proxy_url = str(config.get("outboundProxyUrl") or "").strip()
    notified: Set[str] = set(state.get("_notifiedRenewalKeys") or [])
    hits = 0

    for t in targets:
        asset_id = str(t.get("assetId") or "").strip()
        asset_name = str(t.get("assetName") or asset_id).strip()
        if not asset_id:
            continue
        asset_kind = str(t.get("assetKind") or "VPS").strip().upper()
        kind_label = "域名" if asset_kind == "DOMAIN_CERT" else "VPS"
        provider = str(t.get("providerName") or "").strip()
        remind_days = max(1, parse_int_lenient(t.get("remindDaysBeforeExpiry"), 7))
        amount_txt = str(t.get("renewalAmountText") or "").strip()
        cny_txt = str(t.get("renewalCnyText") or "").strip()
        domain_name = str(t.get("domainName") or "").strip()
        tls_host = str(t.get("tlsHost") or (domain_name if asset_kind == "DOMAIN_CERT" else "")).strip()
        tls_port = parse_int_lenient(t.get("tlsPort"), 443)

        expiry_iso = str(t.get("expiryDateIso") or "").strip()
        if domain_name:
            live_iso = _rdap_lookup_expiry_iso(config, domain_name)
            if live_iso:
                expiry_iso = live_iso

        if expiry_iso and len(expiry_iso) >= 10:
            try:
                exp_date = datetime.date.fromisoformat(expiry_iso[:10])
                days_rem = (exp_date - today).days
                if days_rem <= remind_days and not bool(t.get("autoRenew", False)):
                    bucket = _renewal_milestone_bucket(days_rem)
                    dkey = "renewal:%s:%s:%s" % (asset_id, exp_date.isoformat(), bucket)
                    if dkey not in notified:
                        notified.add(dkey)
                        badge = _status_badge_cn(days_rem)
                        lines = ["类型：%s%s" % (kind_label, (" · 商家：%s" % provider) if provider else "")]
                        lines.append("到期日：%s（%s）" % (exp_date.isoformat(), badge))
                        if amount_txt:
                            lines.append("续费金额：%s%s" % (amount_txt, (" (%s)" % cny_txt) if cny_txt else ""))
                        elif cny_txt:
                            lines.append("折合人民币：%s" % cny_txt)
                        emit_cloud_hit(
                            base_dir=base_dir,
                            config=config,
                            telegram_type="ASSET_RENEWAL",
                            dedup_key=dkey,
                            title="⏰ %s到期提醒（%s）：%s" % (kind_label, badge, asset_name),
                            message="\n".join(lines),
                            summary="%s %s" % (exp_date.isoformat(), badge),
                            metadata={"assetId": asset_id, "daysRemaining": str(days_rem)},
                        )
                        hits += 1
            except Exception:
                pass

        if tls_host:
            tls_date, cert_expired_err = _inspect_tls_not_after_date(tls_host, tls_port, proxy_url=proxy_url)
            if tls_date is not None:
                tls_days = (tls_date - today).days
                if tls_days <= remind_days:
                    bucket = _renewal_milestone_bucket(tls_days)
                    tkey = "tls:%s:%s:%s" % (asset_id, tls_date.isoformat(), bucket)
                    if tkey not in notified:
                        notified.add(tkey)
                        badge = "证书已过期" if cert_expired_err else _status_badge_cn(tls_days)
                        emit_cloud_hit(
                            base_dir=base_dir,
                            config=config,
                            telegram_type="ASSET_RENEWAL",
                            dedup_key=tkey,
                            title="⏰ TLS 证书到期提醒（%s）：%s" % (badge, asset_name),
                            message="类型：TLS 证书\n主机：%s:%d\n到期日：%s（%s）" % (
                                tls_host, tls_port, tls_date.isoformat(), badge
                            ),
                            summary="%s %s" % (tls_host, badge),
                            metadata={"assetId": asset_id, "tlsHost": tls_host, "daysRemaining": str(tls_days)},
                        )
                        hits += 1

    state["_notifiedRenewalKeys"] = sorted(notified)[-400:]
    mark_module_healthy(state, "ASSET_RENEWAL", hits_added=hits)


# ── Module 6: OVERSEAS_PROMO (Public LET RSS + Quality Filter) ────────────────

def evaluate_let_offer_quality(title: str, summary: str, merchant: str, fcfg: Dict[str, Any]) -> bool:
    if not fcfg.get("enabled", True):
        return True
    t = (title or "").strip()
    s = (summary or "").strip()
    m = (merchant or "").strip()
    meaningful_count = sum(1 for ch in t if ch.isalnum())
    if not t or meaningful_count < 4:
        return False
    blocked_merchants = [str(x).strip().lower() for x in (fcfg.get("blockedMerchants") or []) if str(x).strip()]
    if blocked_merchants and m and m.lower() in blocked_merchants:
        return False
    extra_blocked = [str(x).strip().lower() for x in (fcfg.get("extraBlockedKeywords") or []) if str(x).strip()]
    if extra_blocked:
        hay = ("%s %s %s" % (t, s, m)).lower()
        if any(kw in hay for kw in extra_blocked):
            return False
    has_rich_summary = bool(s) and not LET_GENERIC_SUMMARY_RE.search(s)
    has_price = bool(LET_PRICE_OR_DISCOUNT_RE.search(t))
    has_spec = bool(LET_CONCRETE_SPEC_RE.search(t))
    if fcfg.get("excludeNonServerServices", True) and LET_NON_SERVER_AD_RE.search(t) and not (has_price and has_spec):
        return False
    if not has_rich_summary and not has_price and not has_spec:
        if fcfg.get("excludeGenericMarketingBuzz", True):
            buzz_hits = len(LET_BUZZ_SPAM_RE.findall(t))
            low_t = t.lower()
            uptime_pair = ("99.9%" in low_t) and ("high powered" in low_t or "locations world wide" in low_t)
            if buzz_hits >= 2 or uptime_pair:
                return False
        if fcfg.get("requireMinimumHostingSignal", True) and not LET_HOSTING_IDENTITY_RE.search(t):
            return False
    return True


def run_module_overseas_promo(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    if "OVERSEAS_PROMO" not in selected_types:
        get_module_state(state, "OVERSEAS_PROMO")["status"] = "DISABLED"
        return

    let_url = endpoint_let_rss(config)
    headers = {
        "Accept": "application/rss+xml, application/xml, text/xml, */*",
        "User-Agent": DEFAULT_USER_AGENT,
    }
    if state.get("_letEtag"):
        headers["If-None-Match"] = str(state["_letEtag"])
    if state.get("_letLastMod"):
        headers["If-Modified-Since"] = str(state["_letLastMod"])
    try:
        status, resp_hdrs, _, body = http_request(
            url=let_url,
            method="GET",
            headers=headers,
            timeout=DEFAULT_HTTP_TIMEOUT,
            proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
            follow_redirects=True,
        )
    except Exception as err:
        mark_module_error_backoff(state, "OVERSEAS_PROMO", str(err)[:160])
        return

    if status == 304:
        mark_module_healthy(state, "OVERSEAS_PROMO", hits_added=0)
        return
    if status != 200:
        mark_module_error_backoff(state, "OVERSEAS_PROMO", "LET RSS HTTP %d" % status)
        return
    if resp_hdrs.get("etag"):
        state["_letEtag"] = resp_hdrs["etag"]
    if resp_hdrs.get("last-modified"):
        state["_letLastMod"] = resp_hdrs["last-modified"]

    try:
        root = ET.fromstring(body.strip())
    except Exception as err:
        mark_module_error_backoff(state, "OVERSEAS_PROMO", "LET RSS XML 解析失败: %s" % str(err)[:80])
        return

    wm = state.setdefault("watermarks", {})
    seen_list: List[str] = list(wm.get("seenOverseasOfferIds") or [])
    seen_set: Set[str] = set(seen_list)
    seeded = bool(state.get("_overseasBaselineSeeded")) or bool(seen_set)
    fcfg = config.get("overseasFilterConfig") if isinstance(config.get("overseasFilterConfig"), dict) else {}

    offers: List[Dict[str, str]] = []
    for elem in root.iter():
        if elem.tag.split("}")[-1].lower() != "item":
            continue
        title = _rss_child_text(elem, "title")
        link = _rss_child_text(elem, "link")
        guid = _rss_child_text(elem, "guid") or link or title
        if not title or not guid:
            continue
        oid = hashlib.sha256(guid.encode("utf-8")).hexdigest()[:16]
        author = _rss_child_text(elem, "creator", "author")
        desc = strip_html_to_text(_rss_child_text(elem, "description", "encoded"), 240)
        offers.append({"id": oid, "title": title, "link": link, "merchant": author, "summary": desc})

    if not seeded:
        for o in offers:
            if o["id"] not in seen_set:
                seen_set.add(o["id"])
                seen_list.append(o["id"])
        wm["seenOverseasOfferIds"] = seen_list[-300:]
        state["_overseasBaselineSeeded"] = True
        mark_module_healthy(state, "OVERSEAS_PROMO", hits_added=0)
        return

    state["_overseasBaselineSeeded"] = True
    hits = 0
    for o in reversed(offers):
        if o["id"] in seen_set:
            continue
        seen_set.add(o["id"])
        seen_list.append(o["id"])
        if not evaluate_let_offer_quality(o["title"], o["summary"], o["merchant"], fcfg):
            continue
        lines = []
        if o["merchant"]:
            lines.append("商家：%s" % o["merchant"])
        if o["summary"]:
            lines.append("摘要：%s" % o["summary"])
        if o["link"]:
            lines.append("链接：%s" % o["link"])
        emit_cloud_hit(
            base_dir=base_dir,
            config=config,
            telegram_type="OVERSEAS_PROMO",
            dedup_key="let:%s" % o["id"],
            title="🌍 海外促销情报：%s" % o["title"],
            message="\n".join(lines),
            summary=o["summary"],
            target_url=o["link"],
            actor_name=o["merchant"],
        )
        hits += 1

    wm["seenOverseasOfferIds"] = seen_list[-300:]
    mark_module_healthy(state, "OVERSEAS_PROMO", hits_added=hits)


# ── Module 7: COMMUNITY_ACTIVITY (Public NodeSeek RSS + Lottery Classifier) ───

def _sanitize_url_candidate(raw: str) -> Optional[str]:
    if not raw:
        return None
    s = raw.strip().replace("&amp;", "&").lstrip("<([\"'*~")
    while s and s[-1] in TRAILING_URL_PUNCT:
        s = s[:-1]
    low = s.lower()
    if not (low.startswith("http://") or low.startswith("https://")):
        return None
    return s


def unwrap_jump_url(raw_url: str, max_depth: int = 2) -> Optional[str]:
    cur = _sanitize_url_candidate(raw_url)
    if not cur:
        return None
    for _ in range(max(0, max_depth)):
        try:
            u = urllib.parse.urlparse(cur)
        except Exception:
            return cur
        host = (u.hostname or "").strip(".").lower()
        path = (u.path or "").rstrip("/").lower()
        if host not in FORUM_PRIMARY_HOSTS or path != "/jump":
            return cur
        qs = urllib.parse.parse_qs(u.query, keep_blank_values=False)
        to_vals = qs.get("to") or qs.get("TO")
        if not to_vals:
            return cur
        nxt = _sanitize_url_candidate(to_vals[0])
        if not nxt:
            return cur
        cur = nxt
    return cur


def is_explicit_lottery_url(raw_url: str) -> bool:
    cleaned = unwrap_jump_url(raw_url)
    if not cleaned:
        return False
    try:
        u = urllib.parse.urlparse(cleaned)
    except Exception:
        return False
    host = (u.hostname or "").strip(".").lower()
    if not host:
        return False
    segs = [s for s in (u.path or "").split("/") if s.strip()]
    qs = urllib.parse.parse_qs(u.query, keep_blank_values=False)
    has_concrete_q = any(
        k.strip() and vals and any(v.strip() for v in vals)
        and not k.lower().startswith("utm_")
        and k.lower() not in TRACKING_QUERY_KEYS
        for k, vals in qs.items()
    )
    if host in FORUM_PRIMARY_HOSTS:
        if not segs or segs[0].lower() not in FORUM_LOTTERY_PREFIXES:
            return False
        return has_concrete_q or len(segs) > 1
    labels = [lb for lb in host.split(".") if lb]
    if len(labels) >= 3 and labels[0] in LOTTERY_SUBDOMAIN_LABELS:
        return has_concrete_q or bool(segs)
    if host in LOTTERY_PLATFORM_HOSTS:
        return bool(segs) or has_concrete_q
    return False


def extract_draw_time_ms(lottery_url: str) -> Optional[int]:
    cleaned = unwrap_jump_url(lottery_url)
    if not cleaned or not is_explicit_lottery_url(cleaned):
        return None
    u = urllib.parse.urlparse(cleaned)
    qs = urllib.parse.parse_qs(u.query, keep_blank_values=False)
    lower_qs = {k.lower(): v[0].strip() for k, v in qs.items() if v and v[0].strip()}
    for k in DRAW_TIME_QUERY_KEYS:
        raw_v = lower_qs.get(k)
        if not raw_v:
            continue
        ms = _parse_iso_or_epoch_ms(raw_v)
        if ms >= 1000000000000:
            return ms
    return None


def classify_rss_activity(item: Dict[str, Any], now_ms: int) -> Optional[Tuple[str, str, str]]:
    title = str(item.get("title") or "").strip()
    raw_desc = str(item.get("rawDescription") or "")
    combined_text = title + "\n" + raw_desc
    if ENDED_ACTIVITY_TITLE_RE.search(title):
        return None
    urls = URL_EXTRACT_RE.findall(combined_text)
    for u in urls:
        unwrapped = unwrap_jump_url(u)
        if unwrapped and is_explicit_lottery_url(unwrapped):
            draw_ms = extract_draw_time_ms(unwrapped)
            if draw_ms is not None and now_ms >= draw_ms:
                return None
            return ("抽奖福利", "进行中", unwrapped)
    if GIVEAWAY_ACTIVITY_RE.search(title):
        return ("福利活动", "进行中", str(item.get("link") or ""))
    return None


def run_module_community_activity(
    base_dir: str,
    config: Dict[str, Any],
    state: Dict[str, Any],
    selected_types: Set[str],
    rss_cache: Dict[str, Any],
) -> None:
    if "COMMUNITY_ACTIVITY" not in selected_types:
        get_module_state(state, "COMMUNITY_ACTIVITY")["status"] = "DISABLED"
        return

    items, not_modified, err = fetch_nodeseek_rss_cached(config, state, rss_cache, etag_prefix="_actRss")
    if err is not None:
        mark_module_error_backoff(state, "COMMUNITY_ACTIVITY", err)
        return
    if not_modified or not items:
        mark_module_healthy(state, "COMMUNITY_ACTIVITY", hits_added=0)
        return

    wm = state.setdefault("watermarks", {})
    seen_list: List[str] = list(wm.get("seenActivityIds") or [])
    seen_set: Set[str] = set(seen_list)
    seeded = bool(state.get("_activityBaselineSeeded")) or bool(seen_set)
    now_ms = now_millis()

    if not seeded:
        for it in items:
            aid = "ns-%d" % int(it["postId"])
            if aid not in seen_set:
                seen_set.add(aid)
                seen_list.append(aid)
        wm["seenActivityIds"] = seen_list[-300:]
        state["_activityBaselineSeeded"] = True
        mark_module_healthy(state, "COMMUNITY_ACTIVITY", hits_added=0)
        return

    state["_activityBaselineSeeded"] = True
    hits = 0
    for it in sorted(items, key=lambda x: int(x["postId"])):
        aid = "ns-%d" % int(it["postId"])
        if aid in seen_set:
            continue
        seen_set.add(aid)
        seen_list.append(aid)
        verdict = classify_rss_activity(it, now_ms)
        if verdict is None:
            continue
        cat_label, status_label, target_url = verdict
        author = str(it.get("author") or "").strip()
        meta = ["分类：%s" % cat_label, "状态：%s" % status_label]
        if author:
            meta.append("发起人：%s" % author)
        topic_url = str(it.get("link") or target_url)
        msg = " · ".join(meta) + ("\n链接：%s" % topic_url if topic_url else "")
        emit_cloud_hit(
            base_dir=base_dir,
            config=config,
            telegram_type="COMMUNITY_ACTIVITY",
            dedup_key="act:%s" % aid,
            title="🎉 社区新活动：%s" % it["title"],
            message=msg,
            summary=str(it.get("excerpt") or ""),
            target_url=topic_url,
            topic_id=int(it["postId"]),
            actor_name=author,
            category_name=cat_label,
        )
        hits += 1

    wm["seenActivityIds"] = seen_list[-300:]
    mark_module_healthy(state, "COMMUNITY_ACTIVITY", hits_added=hits)


# ── Module 8: SEEK_MAIL_OTP (Opt-In, Disabled by Default) ────────────────────

def _sanitize_otp_text(raw: str, strip_phone: bool = True) -> str:
    if not raw:
        return ""
    s = OTP_URL_RE.sub(" ", raw)
    s = OTP_EMAIL_RE.sub(" ", s)
    s = OTP_HTML_ENTITY_RE.sub(" ", s)
    s = OTP_HEX_COLOR_RE.sub(" ", s)
    s = OTP_HEX_LIT_RE.sub(" ", s)
    s = OTP_UUID_RE.sub(" ", s)
    s = OTP_IPV4_RE.sub(" ", s)
    s = OTP_DATE_RE.sub(" ", s)
    s = OTP_TIME_RE.sub(" ", s)
    if strip_phone:
        s = OTP_PHONE_RE.sub(" ", s)
    return WS_RE.sub(" ", s).strip()


def _is_calendar_year(tok: str) -> bool:
    return len(tok) == 4 and tok.isdigit() and 1990 <= int(tok) <= 2039


def _extract_otp_from_text(text: str, raw_text: str) -> Optional[str]:
    if not text:
        return None
    kw_matches = list(OTP_KEYWORD_RE.finditer(text))
    if not kw_matches:
        return None
    best_code: Optional[str] = None
    best_score = -10 ** 9
    for m in OTP_CANDIDATE_RE.finditer(text):
        tok = m.group(1)
        if not any(ch.isdigit() for ch in tok) or tok in OTP_BLOCKED_TOKENS:
            continue
        start, end = m.start(1), m.end(1)
        if start > 0 and text[start - 1] == "#":
            continue
        after16 = text[end : end + 16]
        before16 = text[max(0, start - 16) : start]
        if tok.isdigit() and (OTP_UNIT_SUFFIX_RE.search(after16) or OTP_CURRENCY_PREFIX_RE.search(before16)):
            continue
        if tok.isdigit():
            if start >= 2 and text[start - 1] == "." and text[start - 2].isdigit():
                continue
            if end + 1 < len(text) and text[end] == "." and text[end + 1].isdigit():
                continue
        before40 = text[max(0, start - 40) : start]
        after48 = text[end : end + 48]
        has_direct = bool(OTP_DIRECT_PREFIX_RE.search(before40) or OTP_DIRECT_SUFFIX_RE.search(after48))
        if _is_calendar_year(tok) and not has_direct:
            continue
        if not has_direct and OTP_NON_REF_PREFIX_RE.search(text[max(0, start - 24) : start]):
            continue
        min_dist: Optional[int] = None
        for km in kw_matches:
            if start >= km.end():
                d = start - km.end()
                if d <= 120:
                    min_dist = d if min_dist is None else min(min_dist, d)
            elif km.start() >= end:
                d = km.start() - end
                if d <= 64:
                    min_dist = d if min_dist is None else min(min_dist, d)
            else:
                min_dist = 0
        if min_dist is None:
            continue
        score = (100 if has_direct else 0) + max(0, 60 - min_dist // 2)
        score += 20 if (tok.isdigit() and len(tok) == 6) else (12 if tok.isdigit() else 5)
        if score > best_score:
            best_score = score
            best_code = tok
    if best_code:
        return best_code

    seg_text = _sanitize_otp_text(raw_text, strip_phone=False)
    if OTP_KEYWORD_RE.search(seg_text):
        for m in OTP_SEGMENTED_RE.finditer(seg_text):
            if m.group(1):
                return m.group(1)
            if m.group(2) and m.group(3):
                return m.group(2) + m.group(3)
            if m.group(4) and m.group(5):
                before40 = seg_text[max(0, m.start(4) - 40) : m.start(4)]
                if OTP_DIRECT_PREFIX_RE.search(before40):
                    return m.group(4) + m.group(5)
    return None


def resolve_verification_code(server_code: Optional[str], subject: str, body_text: str) -> Optional[str]:
    if server_code and str(server_code).strip():
        return str(server_code).strip()
    clean_subj = _sanitize_otp_text(subject)
    code = _extract_otp_from_text(clean_subj, subject)
    if code:
        return code
    clean_body = _sanitize_otp_text(body_text)
    code = _extract_otp_from_text(clean_body, body_text)
    if code:
        return code
    if clean_subj and clean_body and OTP_KEYWORD_RE.search(clean_subj):
        return _extract_otp_from_text(clean_subj + " " + clean_body[:40], subject + " " + body_text[:40])
    return None


def run_module_seek_mail_otp(base_dir: str, config: Dict[str, Any], state: Dict[str, Any], selected_types: Set[str]) -> None:
    otp_cfg = config.get("seekMailOtpConfig") if isinstance(config.get("seekMailOtpConfig"), dict) else {}
    api_key = str(otp_cfg.get("apiKey") or "").strip()
    if "SEEK_MAIL_OTP" not in selected_types or not otp_cfg.get("enabled", False) or not api_key:
        get_module_state(state, "SEEK_MAIL_OTP")["status"] = "DISABLED"
        return

    now_sec = time.time()
    backoff_until = float(state.get("_seekMail429Until") or 0.0)
    if now_sec < backoff_until:
        return

    base = str(otp_cfg.get("baseUrl") or "https://seek.li").strip().rstrip("/")
    if not base.endswith("/openapi/v1"):
        base = base + "/openapi/v1"
    url = base + "/mails/unread?limit=20"
    try:
        status, resp_hdrs, _, body = http_request(
            url=url,
            method="GET",
            headers={
                "Accept": "application/json",
                "Cache-Control": "no-cache",
                "Authorization": "Bearer " + api_key,
            },
            timeout=DEFAULT_HTTP_TIMEOUT,
            proxy_url=str(config.get("outboundProxyUrl") or "").strip(),
            follow_redirects=False,
        )
    except Exception as err:
        mark_module_error_backoff(state, "SEEK_MAIL_OTP", str(err)[:160])
        return

    if status == 429:
        retry_after = parse_int_lenient(resp_hdrs.get("retry-after"), 60)
        state["_seekMail429Until"] = now_sec + max(15, min(600, retry_after))
        mark_module_error_backoff(state, "SEEK_MAIL_OTP", "SeekMail HTTP 429 限流退避 %ds" % retry_after)
        return
    if status != 200:
        mark_module_error_backoff(state, "SEEK_MAIL_OTP", "SeekMail HTTP %d" % status)
        return

    try:
        parsed = json.loads(body)
        rows = parsed.get("data") if isinstance(parsed, dict) else []
    except Exception:
        mark_module_error_backoff(state, "SEEK_MAIL_OTP", "SeekMail JSON 解析失败")
        return
    if not isinstance(rows, list):
        mark_module_healthy(state, "SEEK_MAIL_OTP", hits_added=0)
        return

    wm = state.setdefault("watermarks", {})
    last_mail_id = parse_int_lenient(wm.get("lastSeekMailId"), 0)
    if last_mail_id == 0 and not state.get("_seekMailBaselineSeeded"):
        max_id = max([parse_int_lenient(m.get("id"), 0) for m in rows if isinstance(m, dict)] or [0])
        wm["lastSeekMailId"] = max_id
        state["_seekMailBaselineSeeded"] = True
        mark_module_healthy(state, "SEEK_MAIL_OTP", hits_added=0)
        return

    state["_seekMailBaselineSeeded"] = True
    new_mails = sorted(
        [m for m in rows if isinstance(m, dict) and parse_int_lenient(m.get("id"), 0) > last_mail_id],
        key=lambda m: parse_int_lenient(m.get("id"), 0),
    )
    max_seen = last_mail_id
    hits = 0
    detail_backoff_reason: Optional[str] = None
    proxy_url = str(config.get("outboundProxyUrl") or "").strip()
    auth_hdrs = {
        "Accept": "application/json",
        "Cache-Control": "no-cache",
        "Authorization": "Bearer " + api_key,
    }
    for m in new_mails:
        mid = parse_int_lenient(m.get("id"), 0)
        subj = str(m.get("subject") or "")
        raw_body_text = str(m.get("bodyText") or "").strip()
        raw_body_html = str(m.get("bodyHtml") or "").strip()
        body_txt = raw_body_text or strip_html_to_text(raw_body_html, 2000) or str(m.get("snippet") or "")
        code = resolve_verification_code(m.get("verificationCode"), subj, body_txt)
        if not code and not raw_body_text and not raw_body_html and mid > 0:
            try:
                d_status, d_hdrs, _, d_body = http_request(
                    url="%s/mails/%d" % (base, mid),
                    method="GET",
                    headers=auth_hdrs,
                    timeout=DEFAULT_HTTP_TIMEOUT,
                    proxy_url=proxy_url,
                    follow_redirects=False,
                )
            except Exception as err:
                detail_backoff_reason = redact_secrets(err, config, state)[:160]
                break
            if d_status == 429:
                retry_after = parse_int_lenient(d_hdrs.get("retry-after"), 60)
                state["_seekMail429Until"] = time.time() + max(15, min(600, retry_after))
                detail_backoff_reason = "SeekMail 详情接口 HTTP 429 限流退避 %ds" % retry_after
                break
            if d_status == 200:
                try:
                    d_parsed = json.loads(d_body)
                    d_data = d_parsed.get("data") if isinstance(d_parsed, dict) else None
                    d_mail = (
                        d_data.get("mail")
                        if isinstance(d_data, dict) and isinstance(d_data.get("mail"), dict)
                        else (d_data if isinstance(d_data, dict) else {})
                    )
                    d_subj = str(d_mail.get("subject") or subj)
                    d_body_txt = str(d_mail.get("bodyText") or "").strip() or strip_html_to_text(
                        str(d_mail.get("bodyHtml") or ""), 2000
                    )
                    subj = d_subj
                    code = resolve_verification_code(d_mail.get("verificationCode"), d_subj, d_body_txt)
                except Exception:
                    pass
            elif d_status != 404:
                detail_backoff_reason = "SeekMail 详情接口 HTTP %d" % d_status
                break
        max_seen = max(max_seen, mid)
        if not code:
            continue
        sender = str(m.get("fromAddress") or m.get("fromName") or "").strip()
        to_addr = str(m.get("toAddress") or "").strip()
        lines = ["验证码：%s" % code]
        if sender:
            lines.append("发件人：%s" % sender)
        if to_addr:
            lines.append("收件邮箱：%s" % to_addr)
        if subj:
            lines.append("主题：%s" % subj)
        emit_cloud_hit(
            base_dir=base_dir,
            config=config,
            telegram_type="SEEK_MAIL_OTP",
            dedup_key="otp:%d:%s" % (mid, code),
            title="🔐 邮箱验证码：%s" % code,
            message="\n".join(lines),
            summary="发件人：%s" % sender if sender else subj,
            actor_name=sender,
            metadata={"mailId": str(mid), "code": code},
        )
        hits += 1

    wm["lastSeekMailId"] = max_seen
    if detail_backoff_reason is not None:
        mark_module_error_backoff(state, "SEEK_MAIL_OTP", detail_backoff_reason)
    else:
        mark_module_healthy(state, "SEEK_MAIL_OTP", hits_added=hits)


# ── Interactive Telegram /status Command Responder (with 3x 409 Auto-Disable) ─

def _format_uptime(ms_delta: int) -> str:
    sec = max(0, int(ms_delta // 1000))
    days = sec // 86400
    hours = (sec % 86400) // 3600
    mins = (sec % 3600) // 60
    if days > 0:
        return "%d天 %d时 %d分" % (days, hours, mins)
    if hours > 0:
        return "%d时 %d分" % (hours, mins)
    return "%d分" % max(1, mins) if sec >= 60 else "%d秒" % sec


def build_status_reply_text(config: Dict[str, Any], state: Dict[str, Any]) -> Tuple[str, str]:
    alias = str(config.get("serverAlias") or "云端 VPS").strip()
    tier = str(config.get("pollingTier") or "standard").strip().lower()
    tier_label = TIER_LABELS.get(tier, tier)
    started = parse_int_lenient(state.get("startedAtEpochMillis"), now_millis())
    uptime_txt = _format_uptime(now_millis() - started)
    pid = state.get("daemonPid") or os.getpid()
    cookie_present = bool(get_nodeseek_cookie_header(state))
    modules = state.get("modules") if isinstance(state.get("modules"), dict) else {}

    lines = [
        "托管主机：%s（PID %s · v%d）" % (alias, pid, SCRIPT_VERSION),
        "运行时长：%s · 轮询档位：%s" % (uptime_txt, tier_label),
        "主站会话：%s" % ("已配置 Cookie" if cookie_present else "未配置 Cookie"),
        "",
        "模块运行状态：",
    ]
    for mid in MODULE_ORDER:
        m = modules.get(mid) if isinstance(modules.get(mid), dict) else {}
        st = str(m.get("status") or "DISABLED")
        st_lbl = MODULE_STATUS_LABELS.get(st, st)
        checks = parse_int_lenient(m.get("totalChecksCount"), 0)
        hits = parse_int_lenient(m.get("totalHitsCount"), 0)
        name = MODULE_DISPLAY_NAMES.get(mid, mid)
        row = "• %s：%s（巡检 %d / 命中 %d）" % (name, st_lbl, checks, hits)
        if st in ("PAUSED_AUTH_EXPIRED", "PAUSED_CF_CHALLENGE") and m.get("lastErrorMessage"):
            row += "\n   ↳ %s" % str(m["lastErrorMessage"])[:90]
        lines.append(row)
    ts_cn = datetime.datetime.now(CN_TZ).strftime("%Y-%m-%d %H:%M:%S UTC+8")
    lines.append("")
    lines.append("自检时间：%s" % ts_cn)
    return "🤖 Anode 7×24 云端监控状态", "\n".join(lines)


def poll_telegram_status_command(base_dir: str, config: Dict[str, Any], state: Dict[str, Any]) -> None:
    if not config.get("interactiveStatusCommandEnabled", True):
        return
    if state.get("statusCommandConflictDisabled"):
        return
    tg = (config.get("pushChannels") or {}).get("telegram") or {}
    if not tg.get("enabled"):
        return
    token = str(tg.get("botToken") or "").strip()
    target_chat_id = str(tg.get("chatId") or "").strip()
    if not token or not target_chat_id:
        return
    target_thread_id = tg.get("messageThreadId")
    configured_bot_user = str(tg.get("botUsername") or "").strip().lstrip("@").lower()
    api_base = str(tg.get("apiBaseUrl") or "https://api.telegram.org").strip().rstrip("/")
    if not api_base.lower().startswith("http://") and not api_base.lower().startswith("https://"):
        api_base = "https://" + api_base
    offset = parse_int_lenient(state.get("_tgUpdateOffset"), 0)
    proxy_url = str(config.get("outboundProxyUrl") or "").strip()

    try:
        code, _, _, body = http_request(
            url="%s/bot%s/getUpdates" % (api_base, token),
            method="POST",
            headers={"Content-Type": "application/json; charset=utf-8", "Accept": "application/json"},
            body_bytes=json.dumps({
                "offset": offset,
                "timeout": 0,
                "limit": 20,
                "allowed_updates": ["message"],
            }).encode("utf-8"),
            timeout=10.0,
            proxy_url=proxy_url,
        )
    except Exception:
        return

    if code == 409:
        c409 = parse_int_lenient(state.get("_tgUpdates409Count"), 0) + 1
        state["_tgUpdates409Count"] = c409
        log_line(base_dir, "Telegram getUpdates HTTP 409 Conflict (%d/3)" % c409)
        if c409 >= 3:
            state["statusCommandConflictDisabled"] = True
            log_line(base_dir, "Auto-disabled getUpdates after 3 consecutive HTTP 409 conflicts; push-only active")
        return
    if code != 200:
        return

    state["_tgUpdates409Count"] = 0
    try:
        parsed = json.loads(body)
    except Exception:
        return
    if not isinstance(parsed, dict) or parsed.get("ok") is False:
        return
    updates = parsed.get("result")
    if not isinstance(updates, list):
        return

    for upd in updates:
        if not isinstance(upd, dict):
            continue
        uid = parse_int_lenient(upd.get("update_id"), -1)
        if uid >= 0:
            state["_tgUpdateOffset"] = max(parse_int_lenient(state.get("_tgUpdateOffset"), 0), uid + 1)
        msg = upd.get("message")
        if not isinstance(msg, dict):
            continue
        chat = msg.get("chat") if isinstance(msg.get("chat"), dict) else {}
        if str(chat.get("id") if chat.get("id") is not None else "").strip() != target_chat_id:
            continue
        if isinstance(target_thread_id, int) and target_thread_id > 0:
            if msg.get("message_thread_id") != target_thread_id:
                continue
        text = str(msg.get("text") or "").strip()
        if not text:
            continue
        cmd = text.split()[0].lower()
        is_status_cmd = (cmd == "/status") or (
            cmd.startswith("/status@") and (
                not configured_bot_user or cmd == ("/status@" + configured_bot_user)
            )
        )
        if not is_status_cmd:
            continue
        title, reply_msg = build_status_reply_text(config, state)
        send_telegram_message(tg, title, reply_msg, None, proxy_url=proxy_url)


# ── State Lifecycle, Scheduling, Watchdog, Test Push, Main ────────────────────

def build_default_state(existing: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    now = now_millis()
    base = dict(existing) if isinstance(existing, dict) else {}
    wm = base.get("watermarks") if isinstance(base.get("watermarks"), dict) else {}
    modules = base.get("modules") if isinstance(base.get("modules"), dict) else {}
    base["scriptVersion"] = SCRIPT_VERSION
    base["daemonPid"] = base.get("daemonPid")
    base["startedAtEpochMillis"] = parse_int_lenient(base.get("startedAtEpochMillis"), now) or now
    base["lastHeartbeatEpochMillis"] = parse_int_lenient(base.get("lastHeartbeatEpochMillis"), now) or now
    base["statusCommandConflictDisabled"] = bool(base.get("statusCommandConflictDisabled", False))
    base["modules"] = modules
    base["watermarks"] = {
        "lastNotifiedReplyId": parse_int_lenient(wm.get("lastNotifiedReplyId"), 0),
        "lastNotifiedMentionId": parse_int_lenient(wm.get("lastNotifiedMentionId"), 0),
        "lastNotifiedDmIdByPeer": wm.get("lastNotifiedDmIdByPeer") if isinstance(wm.get("lastNotifiedDmIdByPeer"), dict) else {},
        "lastKeywordRssPostId": parse_int_lenient(wm.get("lastKeywordRssPostId"), 0),
        "trackedTopicMaxFloors": wm.get("trackedTopicMaxFloors") if isinstance(wm.get("trackedTopicMaxFloors"), dict) else {},
        "seenOverseasOfferIds": list(wm.get("seenOverseasOfferIds") or []),
        "seenActivityIds": list(wm.get("seenActivityIds") or []),
        "lastSeekMailId": parse_int_lenient(wm.get("lastSeekMailId"), 0),
    }
    return base


def merge_initial_watermarks(config: Dict[str, Any], state: Dict[str, Any]) -> None:
    init_wm = config.get("initialWatermarks")
    if not isinstance(init_wm, dict):
        return
    wm = state.setdefault("watermarks", {})
    wm["lastNotifiedReplyId"] = max(
        parse_int_lenient(wm.get("lastNotifiedReplyId"), 0),
        parse_int_lenient(init_wm.get("lastNotifiedReplyId"), 0),
    )
    wm["lastNotifiedMentionId"] = max(
        parse_int_lenient(wm.get("lastNotifiedMentionId"), 0),
        parse_int_lenient(init_wm.get("lastNotifiedMentionId"), 0),
    )
    wm["lastKeywordRssPostId"] = max(
        parse_int_lenient(wm.get("lastKeywordRssPostId"), 0),
        parse_int_lenient(init_wm.get("lastKeywordRssPostId"), 0),
    )
    wm["lastSeekMailId"] = max(
        parse_int_lenient(wm.get("lastSeekMailId"), 0),
        parse_int_lenient(init_wm.get("lastSeekMailId"), 0),
    )
    dm_map = wm.setdefault("lastNotifiedDmIdByPeer", {})
    if isinstance(init_wm.get("lastNotifiedDmIdByPeer"), dict):
        for k, v in init_wm["lastNotifiedDmIdByPeer"].items():
            sk = str(k)
            dm_map[sk] = max(parse_int_lenient(dm_map.get(sk), 0), parse_int_lenient(v, 0))
    fl_map = wm.setdefault("trackedTopicMaxFloors", {})
    if isinstance(init_wm.get("trackedTopicMaxFloors"), dict):
        for k, v in init_wm["trackedTopicMaxFloors"].items():
            sk = str(k)
            fl_map[sk] = max(parse_int_lenient(fl_map.get(sk), -1), parse_int_lenient(v, -1))
    for set_key in ("seenOverseasOfferIds", "seenActivityIds"):
        existing_set = list(wm.get(set_key) or [])
        s_seen = set(existing_set)
        for item in (init_wm.get(set_key) or []):
            si = str(item)
            if si and si not in s_seen:
                s_seen.add(si)
                existing_set.append(si)
        wm[set_key] = existing_set[-300:]


def save_state(state_path: str, state: Dict[str, Any]) -> None:
    state["scriptVersion"] = SCRIPT_VERSION
    state["lastHeartbeatEpochMillis"] = now_millis()
    atomic_write_text(state_path, json.dumps(state, ensure_ascii=False, indent=2), mode=0o600)


def run_module_by_id(
    base_dir: str,
    config: Dict[str, Any],
    state: Dict[str, Any],
    mod_id: str,
    selected_types: Set[str],
    rss_cache: Dict[str, Any],
) -> None:
    if mod_id == "INBOX":
        run_module_inbox(base_dir, config, state, selected_types)
    elif mod_id == "RADAR_KEYWORD":
        run_module_radar_keyword(base_dir, config, state, selected_types, rss_cache)
    elif mod_id == "RADAR_TRACKED":
        run_module_radar_tracked(base_dir, config, state, selected_types)
    elif mod_id == "FLEET_PROBE":
        run_module_fleet_probe(base_dir, config, state, selected_types)
    elif mod_id == "ASSET_RENEWAL":
        run_module_asset_renewal(base_dir, config, state, selected_types)
    elif mod_id == "OVERSEAS_PROMO":
        run_module_overseas_promo(base_dir, config, state, selected_types)
    elif mod_id == "COMMUNITY_ACTIVITY":
        run_module_community_activity(base_dir, config, state, selected_types, rss_cache)
    elif mod_id == "SEEK_MAIL_OTP":
        run_module_seek_mail_otp(base_dir, config, state, selected_types)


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
                    fields = raw_stat[rp + 1 :].strip().split()
                    if fields and fields[0] in ("Z", "X", "x"):
                        return False
            if os.path.isfile(proc_cmd):
                with open(proc_cmd, "rb") as fh:
                    cmd = fh.read().replace(b"\x00", b" ").decode("utf-8", errors="ignore")
                return "anode_tg_monitord.py" in cmd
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
        return "anode_tg_monitord.py" in out
    except Exception:
        return False


def run_watchdog(base_dir: str) -> int:
    pid_path = os.path.join(base_dir, "daemon.pid")
    state_path = os.path.join(base_dir, "state.json")
    candidates: List[int] = []
    if os.path.isfile(pid_path):
        try:
            with open(pid_path, "r", encoding="utf-8") as fh:
                raw = fh.read().strip()
            if raw.isdigit():
                candidates.append(int(raw))
        except OSError:
            pass
    st = load_json_file(state_path)
    if st and isinstance(st.get("daemonPid"), int):
        candidates.append(int(st["daemonPid"]))
    for pid in candidates:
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
    sync_nodeseek_cookies_from_config(config, state)
    set_active_redaction_context(config, state)
    merge_initial_watermarks(config, state)
    selected_types = {str(x).strip().upper() for x in (config.get("selectedTelegramTypes") or []) if str(x).strip()}
    rss_cache: Dict[str, Any] = {}
    for mod_id in MODULE_ORDER:
        try:
            run_module_by_id(base_dir, config, state, mod_id, selected_types, rss_cache)
        except Exception as err:
            mark_module_error_backoff(state, mod_id, str(err)[:160])
            log_line(base_dir, "once error (%s): %s" % (mod_id, err))
    try:
        poll_telegram_status_command(base_dir, config, state)
    except Exception as err:
        log_line(base_dir, "status cmd error: %s" % err)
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
    next_due: Dict[str, float] = {m: 0.0 for m in MODULE_ORDER}
    next_status_poll = 0.0
    last_heartbeat = time.monotonic()
    rss_cache: Dict[str, Any] = {}

    log_line(base_dir, "tg_monitor daemon started (pid=%d, version=%d)" % (os.getpid(), SCRIPT_VERSION))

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
                    sync_nodeseek_cookies_from_config(config, state)
                    set_active_redaction_context(config, state)
                    merge_initial_watermarks(config, state)
                    if config.get("interactiveStatusCommandEnabled", True):
                        # Re-enable status command polling if config explicitly refreshed
                        if state.get("statusCommandConflictDisabled") and not state.get("_tgUpdates409Count"):
                            state["statusCommandConflictDisabled"] = False
                    for m in MODULE_ORDER:
                        next_due[m] = 0.0
                    log_line(base_dir, "reloaded tg_monitor config (tier=%s)" % config.get("pollingTier", "standard"))

            selected_types = {str(x).strip().upper() for x in (config.get("selectedTelegramTypes") or []) if str(x).strip()}
            tier_name = str(config.get("pollingTier") or "standard").strip().lower()
            tier_intervals = POLLING_TIERS.get(tier_name, POLLING_TIERS["standard"])
            now_m = time.monotonic()
            dirty = False

            for mod_id in MODULE_ORDER:
                if stop_flag[0]:
                    break
                if now_m < next_due.get(mod_id, 0.0):
                    continue
                try:
                    run_module_by_id(base_dir, config, state, mod_id, selected_types, rss_cache)
                except Exception as err:
                    mark_module_error_backoff(state, mod_id, str(err)[:160])
                    log_line(base_dir, "module error (%s): %s" % (mod_id, err))
                base_int = max(10, int(tier_intervals.get(mod_id, 60)))
                mod_st = get_module_state(state, mod_id)
                errs = parse_int_lenient(mod_st.get("consecutiveErrors"), 0)
                backoff_mult = min(16, 2 ** min(errs, 4)) if mod_st.get("status") == "ERROR_BACKOFF" else 1
                jitter = random.uniform(0.88, 1.12)
                next_due[mod_id] = time.monotonic() + max(5.0, min(86400.0, base_int * backoff_mult * jitter))
                dirty = True

            if now_m >= next_status_poll:
                try:
                    poll_telegram_status_command(base_dir, config, state)
                except Exception as err:
                    log_line(base_dir, "status command poll error: %s" % err)
                next_status_poll = time.monotonic() + 5.0

            if dirty or (time.monotonic() - last_heartbeat) >= 15.0:
                state["daemonPid"] = os.getpid()
                save_state(state_path, state)
                last_heartbeat = time.monotonic()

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
        log_line(base_dir, "tg_monitor daemon stopped cleanly")
    return 0


def run_test_push(config_path: str) -> int:
    config = load_json_file(config_path)
    if config is None:
        sys.stdout.write("配置文件不存在或格式无效")
        return 1
    set_active_redaction_context(config, None)
    alias = str(config.get("serverAlias") or "云端 VPS").strip()
    tier = str(config.get("pollingTier") or "standard").strip().lower()
    tier_label = TIER_LABELS.get(tier, tier)
    selected = [str(x) for x in (config.get("selectedTelegramTypes") or []) if str(x).strip()]
    ts_str = datetime.datetime.now(CN_TZ).strftime("%Y-%m-%d %H:%M:%S UTC+8")
    attempted, errors = dispatch_push_all(
        config=config,
        event_key="tgcloud_test",
        category="TGCLOUD_TEST",
        title="🧪 Anode 7×24 云端通知测试推送",
        message=(
            "托管主机：%s\n"
            "轮询档位：%s · 已订阅云端类型：%d 项\n"
            "测试时间：%s\n"
            "如果您收到这条消息，说明云端 VPS 到 Telegram 的 7×24 直推链路工作正常！"
        ) % (alias, tier_label, len(selected), ts_str),
        target_url="https://www.nodeseek.com",
        details={"serverAlias": alias, "pollingTier": tier, "selectedCount": len(selected), "test": True},
    )
    if attempted == 0:
        sys.stdout.write("未启用任何推送通道（请先配置并开启 Telegram Bot）")
        return 1
    if errors:
        sys.stdout.write("部分推送通道失败：" + redact_secrets("；".join(errors), config))
        return 1
    sys.stdout.write("已成功向 %d 个推送通道发送测试消息" % attempted)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Anode 24/7 VPS Telegram Cloud Monitor Daemon")
    parser.add_argument("--dir", dest="base_dir", default=os.environ.get("ANODE_TG_MONITOR_DIR", "~/.anode/tg_monitor"))
    parser.add_argument("--config", dest="config_path", default=None)
    parser.add_argument("--version", action="store_true")
    parser.add_argument("--daemon", action="store_true")
    parser.add_argument("--watchdog", action="store_true")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--test-push", action="store_true")
    args = parser.parse_args()

    if args.version:
        sys.stdout.write("%d\n" % SCRIPT_VERSION)
        return 0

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
