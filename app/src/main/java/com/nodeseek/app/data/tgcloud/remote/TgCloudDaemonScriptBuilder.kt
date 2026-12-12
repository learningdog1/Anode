package com.nodeseek.app.data.tgcloud.remote

import com.nodeseek.app.data.remote.RemoteDaemonResourceLoader
import com.nodeseek.app.data.remote.RemotePosixShellSupport
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import java.util.Locale

/**
 * Generates the zero-dependency Python 3.8+ 24/7 VPS Telegram Cloud Monitor daemon
 * (`~/.anode/tg_monitor/anode_tg_monitord.py`, loaded from packaged classpath resource
 * `daemons/anode_tg_monitord.py`) and hardened POSIX-compatible shell scripts for environment
 * probing, `systemd`/`crontab` keep-alive installation, atomic config reload, remote push testing,
 * state/event pulling, and complete uninstall + credential wipe.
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

    const val CURRENT_SCRIPT_VERSION: Int = 2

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

    private val STOP_VERIFIED_PID_SHELL: String = RemotePosixShellSupport.STOP_VERIFIED_PID_SHELL
    private val EXPORT_USER_SYSTEMD_ENV_SHELL: String = RemotePosixShellSupport.EXPORT_USER_SYSTEMD_ENV_SHELL
    private val STOP_ALL_DAEMON_PIDS_SHELL: String = RemotePosixShellSupport.buildStopAllDaemonPidsShell(
        scriptName = REMOTE_SCRIPT_NAME,
        pidName = REMOTE_PID_NAME,
        stateName = REMOTE_STATE_NAME,
    )

    class StagedRemoteFile(
        val fileName: String,
        val payloadBytes: ByteArray,
        val modeOctal: String = "600",
    )

    data class PullStatus(
        val daemonRunning: Boolean,
        val keepAliveModeLabel: String,
        val installedScriptVersion: Int? = null,
        val serverNowEpochMillis: Long = 0L,
    )

    /**
     * Returns the complete Python 3.8+ standard-library-only `anode_tg_monitord.py` source loaded
     * from packaged classpath resource `daemons/anode_tg_monitord.py`.
     */
    fun buildPythonDaemonScript(): String =
        RemoteDaemonResourceLoader.loadPythonScript(REMOTE_SCRIPT_NAME)

    fun buildEnvironmentProbeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        EXPORT_USER_SYSTEMD_ENV_SHELL,
        buildProbeEmitSnippet(emitFullProbe = true),
    ).joinToString("\n")

    fun buildPullStatusScript(
        includePayloads: Boolean = false,
        afterEpochMillis: Long = 0L,
    ): String {
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            EXPORT_USER_SYSTEMD_ENV_SHELL,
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

    fun buildStageFilesViaPythonScript(files: List<StagedRemoteFile>): String =
        RemotePosixShellSupport.buildStageFilesViaPythonScript(
            baseDirRel = REMOTE_BASE_DIR_REL,
            heredocDelimiter = PAYLOAD_HEREDOC_DELIMITER,
            tempFilePrefix = ".anode_tg_stage_",
            files = files.map {
                RemotePosixShellSupport.StagedFilePayload(
                    fileName = it.fileName,
                    payloadBytes = it.payloadBytes,
                    modeOctal = it.modeOctal,
                )
            },
        )

    fun buildPrepareDirectoryScript(): String = listOf(
        """mkdir -p "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL" && chmod 700 "${'$'}HOME/.anode" "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """_sv=""; if [ -f "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" ]; then _sv=$(sed -n 's/^SCRIPT_VERSION = \([0-9][0-9]*\).*/\1/p' "${'$'}HOME/$REMOTE_BASE_DIR_REL/$REMOTE_SCRIPT_NAME" 2>/dev/null | head -n 1); fi""",
        """printf '%s\n' "${PREP_MARKER_PREFIX}script_ver=${'$'}_sv"""",
    ).joinToString("\n")

    fun parsePrepareScriptVersion(rawOutput: String): Int? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, PREP_MARKER_PREFIX, pickLast = true)
            ?: return null
        return kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 }
    }

    fun buildInstallAndStartDaemonScript(
        promoteScriptTmp: Boolean,
        promoteConfigTmp: Boolean,
        promoteStateTmp: Boolean,
        scriptTmpName: String = ".$REMOTE_SCRIPT_NAME.tmp",
        configTmpName: String = ".$REMOTE_CONFIG_NAME.tmp",
        stateTmpName: String = ".$REMOTE_STATE_NAME.tmp",
    ): String {
        val cleanScriptTmp = if (promoteScriptTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(scriptTmpName)
        } else {
            scriptTmpName
        }
        val cleanConfigTmp = if (promoteConfigTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(configTmpName)
        } else {
            configTmpName
        }
        val cleanStateTmp = if (promoteStateTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(stateTmpName)
        } else {
            stateTmpName
        }
        val trapTargets = buildList {
            if (promoteScriptTmp) add(""""${'$'}BASE/$cleanScriptTmp"""")
            if (promoteConfigTmp) add(""""${'$'}BASE/$cleanConfigTmp"""")
            if (promoteStateTmp) add(""""${'$'}BASE/$cleanStateTmp"""")
        }

        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            EXPORT_USER_SYSTEMD_ENV_SHELL,
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE"""",
        )
        if (trapTargets.isNotEmpty()) {
            parts += """trap 'rm -f ${trapTargets.joinToString(" ")} 2>/dev/null || true' EXIT HUP INT TERM"""
        }
        if (promoteScriptTmp) {
            parts += """chmod 700 "${'$'}BASE/$cleanScriptTmp" && mv -f "${'$'}BASE/$cleanScriptTmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME""""
        }
        if (promoteConfigTmp) {
            parts += """chmod 600 "${'$'}BASE/$cleanConfigTmp" && mv -f "${'$'}BASE/$cleanConfigTmp" "${'$'}BASE/$REMOTE_CONFIG_NAME""""
        }
        if (promoteStateTmp) {
            parts += """chmod 600 "${'$'}BASE/$cleanStateTmp" && mv -f "${'$'}BASE/$cleanStateTmp" "${'$'}BASE/$REMOTE_STATE_NAME""""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] && chmod 700 "${'$'}BASE/$REMOTE_SCRIPT_NAME" || { echo "missing $REMOTE_SCRIPT_NAME" >&2; exit 2; }"""
        parts += """[ -f "${'$'}BASE/$REMOTE_CONFIG_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_CONFIG_NAME" || true"""
        parts += """[ -f "${'$'}BASE/$REMOTE_STATE_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_STATE_NAME" || true"""
        parts += """[ -f "${'$'}BASE/$REMOTE_EVENTS_NAME" ] && chmod 600 "${'$'}BASE/$REMOTE_EVENTS_NAME" || true"""
        parts += """PY_BIN=$(command -v python3 2>/dev/null || true)"""
        parts += """[ -n "${'$'}PY_BIN" ] || { echo "python3 not found" >&2; exit 3; }"""
        parts += """KILL_BIN=$(command -v kill 2>/dev/null || echo /bin/kill)"""
        parts += """RUN_USER=$(id -un 2>/dev/null || whoami 2>/dev/null || echo root)"""
        parts += """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1"""
        parts += """SUDO_NP=0; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO_NP=1; fi"""
        parts += """SUDO=""; [ "${'$'}IS_ROOT" -eq 0 ] && [ "${'$'}SUDO_NP" -eq 1 ] && SUDO="sudo -n""""
        parts += """HAS_SYSTEMD=0; if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then HAS_SYSTEMD=1; fi"""
        parts += """HAS_USER_SYSTEMD=0; if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && systemctl --user show-environment >/dev/null 2>&1; then HAS_USER_SYSTEMD=1; fi"""
        parts += """HAS_CRONTAB=0; command -v crontab >/dev/null 2>&1 && HAS_CRONTAB=1"""
        parts += """remove_tg_monitor_cron() { if [ "${'$'}HAS_CRONTAB" -eq 1 ]; then _cur=$(crontab -l 2>/dev/null || true); _flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-tg-monitor-watchdog' || true); if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; fi; }"""
        parts += """disable_user_systemd() { if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then systemctl --user disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; rm -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; systemctl --user daemon-reload >/dev/null 2>&1 || true; fi; }"""
        parts += """stop_standalone_daemon() { $STOP_ALL_DAEMON_PIDS_SHELL; }"""
        parts += """INSTALLED_MODE="NONE""""
        // 1. System-level systemd service
        parts += """if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && { [ "${'$'}IS_ROOT" -eq 1 ] || [ "${'$'}SUDO_NP" -eq 1 ]; }; then """ +
            """disable_user_systemd; """ +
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
WorkingDirectory="${'$'}BASE"
Environment="HOME=${'$'}HOME"
Environment=PYTHONUNBUFFERED=1
ExecStart="${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --daemon
ExecReload=${'$'}KILL_BIN -HUP \${'$'}MAINPID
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
        // 2. User-level systemd service ONLY when linger is verified enabled
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_USER_SYSTEMD" -eq 1 ]; then """ +
            """command -v loginctl >/dev/null 2>&1 && loginctl enable-linger "${'$'}RUN_USER" >/dev/null 2>&1 || true; """ +
            """_linger_ok=0; """ +
            """if [ -f "/var/lib/systemd/linger/${'$'}RUN_USER" ]; then _linger_ok=1; """ +
            """elif command -v loginctl >/dev/null 2>&1 && loginctl show-user "${'$'}RUN_USER" -p Linger 2>/dev/null | grep -qi 'Linger=yes'; then _linger_ok=1; fi; """ +
            """if [ "${'$'}_linger_ok" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """remove_tg_monitor_cron; """ +
            """mkdir -p "${'$'}HOME/.config/systemd/user"; """ +
            """cat <<EOF > "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME"
[Unit]
Description=Anode 24/7 Telegram Cloud Monitor Daemon (User)
After=network-online.target

[Service]
Type=simple
WorkingDirectory="${'$'}BASE"
Environment=PYTHONUNBUFFERED=1
ExecStart="${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --daemon
ExecReload=${'$'}KILL_BIN -HUP \${'$'}MAINPID
Restart=always
RestartSec=5

[Install]
WantedBy=default.target
EOF
""" +
            """if systemctl --user daemon-reload && systemctl --user enable "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 && systemctl --user restart "$SYSTEMD_SERVICE_NAME"; then """ +
            """INSTALLED_MODE="SYSTEMD_USER"; """ +
            """else disable_user_systemd; fi; """ +
            """else disable_user_systemd; fi; """ +
            """fi"""
        // 3. Crontab watchdog fallback (safe under set -e when crontab is denied)
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_CRONTAB" -eq 1 ]; then """ +
            """disable_user_systemd; """ +
            """stop_standalone_daemon; """ +
            """_cur=$(crontab -l 2>/dev/null | grep -v 'anode-tg-monitor-watchdog' || true); """ +
            """_line1="@reboot ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """_line2="* * * * * ${'$'}PY_BIN \"${'$'}BASE/$REMOTE_SCRIPT_NAME\" --dir \"${'$'}BASE\" --watchdog >/dev/null 2>&1 $CRON_WATCHDOG_MARKER"; """ +
            """if { [ -n "${'$'}_cur" ] && printf '%s\n' "${'$'}_cur"; printf '%s\n%s\n' "${'$'}_line1" "${'$'}_line2"; } | crontab - 2>/dev/null; then """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """INSTALLED_MODE="CRON_WATCHDOG"; """ +
            """fi; """ +
            """fi"""
        // 4. Last-resort direct detached watchdog start if crontab is absent or denied
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ]; then """ +
            """disable_user_systemd; """ +
            """stop_standalone_daemon; """ +
            """ "${'$'}PY_BIN" "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        // Post-start liveness verification loop (up to ~2s)
        parts += """_chk=0; _alive=0; while [ "${'$'}_chk" -lt 5 ]; do """ +
            """sleep 0.4 2>/dev/null || sleep 1; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_SYSTEM" ] && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_USER" ] && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _p=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_p" ] && [ "${'$'}_p" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_p" 2>/dev/null; then _alive=1; break; fi; fi; """ +
            """_chk=$((_chk + 1)); done"""
        parts += buildProbeEmitSnippet(emitFullProbe = true)
        parts += """if [ "${'$'}RUNNING" -ne 1 ]; then """ +
            """echo "远端 Telegram 云守护进程启动后未存活（mode=${'$'}INSTALLED_MODE）" >&2; """ +
            """if [ -f "${'$'}BASE/daemon.log" ]; then tail -n 15 "${'$'}BASE/daemon.log" >&2 || true; fi; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_SYSTEM" ] && command -v journalctl >/dev/null 2>&1; then ${'$'}SUDO journalctl -u "$SYSTEMD_SERVICE_NAME" -n 10 --no-pager >&2 2>/dev/null || true; fi; """ +
            """exit 12; """ +
            """fi"""
        return parts.joinToString("\n")
    }

    fun buildPromoteConfigAndReloadScript(
        promoteScriptTmp: Boolean = false,
        scriptTmpName: String = ".$REMOTE_SCRIPT_NAME.tmp",
        configTmpName: String = ".$REMOTE_CONFIG_NAME.tmp",
    ): String {
        val cleanScriptTmp = if (promoteScriptTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(scriptTmpName)
        } else {
            scriptTmpName
        }
        val cleanConfigTmp = RemotePosixShellSupport.validateSafeStagedFilename(configTmpName)
        val trapTargets = buildList {
            if (promoteScriptTmp) add(""""${'$'}BASE/$cleanScriptTmp"""")
            add(""""${'$'}BASE/$cleanConfigTmp"""")
        }

        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            EXPORT_USER_SYSTEMD_ENV_SHELL,
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """chmod 700 "${'$'}BASE" 2>/dev/null || true""",
            """trap 'rm -f ${trapTargets.joinToString(" ")} 2>/dev/null || true' EXIT HUP INT TERM""",
        )
        if (promoteScriptTmp) {
            parts += """chmod 700 "${'$'}BASE/$cleanScriptTmp" && mv -f "${'$'}BASE/$cleanScriptTmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME""""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "missing $REMOTE_SCRIPT_NAME" >&2; exit 2; }"""
        parts += """chmod 600 "${'$'}BASE/$cleanConfigTmp" && mv -f "${'$'}BASE/$cleanConfigTmp" "${'$'}BASE/$REMOTE_CONFIG_NAME""""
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
        // Verify daemon is alive after reload/restart so failed reloads never masquerade as healthy
        parts += """_alive=0; _chk=0; while [ "${'$'}_chk" -lt 4 ]; do """ +
            """if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ] && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ] && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _p=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_p" ] && [ "${'$'}_p" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_p" 2>/dev/null; then _alive=1; break; fi; fi; """ +
            """sleep 0.3 2>/dev/null || sleep 1; _chk=$((_chk + 1)); done"""
        parts += """if [ "${'$'}_alive" -ne 1 ]; then echo "配置已写入，但远端 Telegram 云守护进程未在运行" >&2; [ -f "${'$'}BASE/daemon.log" ] && tail -n 10 "${'$'}BASE/daemon.log" >&2 || true; exit 13; fi"""
        return parts.joinToString("\n")
    }

    fun buildTestPushCommand(
        promoteScriptTmp: Boolean,
        useTempConfig: Boolean = true,
        stagedScriptTmpName: String = ".$REMOTE_SCRIPT_NAME.tmp",
        testConfigName: String = REMOTE_TEST_CONFIG_NAME,
    ): String {
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        )
        val cleanScriptTmp = if (promoteScriptTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(stagedScriptTmpName)
        } else {
            stagedScriptTmpName.trim()
        }
        val cleanTestCfg = if (useTempConfig) {
            RemotePosixShellSupport.validateSafeStagedFilename(testConfigName)
        } else {
            REMOTE_CONFIG_NAME
        }
        val trapTargets = buildList {
            if (useTempConfig) add(""""${'$'}BASE/$cleanTestCfg"""")
            if (promoteScriptTmp) add(""""${'$'}BASE/$cleanScriptTmp"""")
        }
        if (trapTargets.isNotEmpty()) {
            parts += """trap 'rm -f ${trapTargets.joinToString(" ")} 2>/dev/null || true' EXIT HUP INT TERM"""
        }
        parts += """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE""""
        if (promoteScriptTmp) {
            parts += """if [ -f "${'$'}BASE/$cleanScriptTmp" ]; then chmod 700 "${'$'}BASE/$cleanScriptTmp" && mv -f "${'$'}BASE/$cleanScriptTmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME"; fi"""
        }
        val cfgPath = if (useTempConfig) {
            parts += """chmod 600 "${'$'}BASE/$cleanTestCfg" 2>/dev/null || true"""
            """${'$'}BASE/$cleanTestCfg"""
        } else {
            """${'$'}BASE/$REMOTE_CONFIG_NAME"""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "远端守护脚本不存在" >&2; exit 4; }"""
        parts += """_out=$(python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --config "$cfgPath" --test-push 2>&1); _rc=${'$'}?"""
        if (useTempConfig) {
            parts += """rm -f "${'$'}BASE/$cleanTestCfg" 2>/dev/null || true"""
        }
        parts += """_clean=$(printf '%s' "${'$'}_out" | tr '\r\n|' '   ')"""
        parts += """printf '%s\n' "${TEST_PUSH_MARKER_PREFIX}ok=$([ "${'$'}_rc" -eq 0 ] && echo 1 || echo 0)|detail=${'$'}_clean""""
        parts += """exit "${'$'}_rc""""
        return parts.joinToString("\n")
    }

    /**
     * Completely stops and uninstalls ONLY `anode-tg-monitor.service`, strips ONLY
     * `# anode-tg-monitor-watchdog` crontab entries, terminates ALL verified `anode_tg_monitord.py`
     * PIDs belonging to `$BASE` (even when `daemon.pid` is missing), and wipes ONLY
     * `~/.anode/tg_monitor` (never touching `~/.anode/restock`).
     */
    fun buildUninstallAndWipeScript(): String = listOf(
        """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
        EXPORT_USER_SYSTEMD_ENV_SHELL,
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
        STOP_ALL_DAEMON_PIDS_SHELL,
        """rm -rf "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """rmdir "${'$'}HOME/.anode" 2>/dev/null || true""",
    ).joinToString("\n")

    fun parseEnvironmentProbeOutput(
        rawOutput: String,
        transportLabel: String = "",
    ): TgCloudEnvProbe? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, PROBE_MARKER_PREFIX, pickLast = true)
            ?: return null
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
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, PULL_STATUS_MARKER_PREFIX, pickLast = true)
            ?: return null
        return PullStatus(
            daemonRunning = kv["running"] == "1",
            keepAliveModeLabel = formatKeepAliveBadge(kv["keep_alive"]),
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
            serverNowEpochMillis = kv["server_now_ms"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
        )
    }

    fun parseTestPushOutput(rawOutput: String): Pair<Boolean, String>? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, TEST_PUSH_MARKER_PREFIX, pickLast = true)
            ?: return null
        return (kv["ok"] == "1") to kv["detail"].orEmpty()
    }

    fun extractMarkedGzipBase64Text(
        rawOutput: String,
        beginMarker: String,
        endMarker: String,
    ): String? = RemotePosixShellSupport.extractMarkedGzipBase64Text(
        rawOutput = rawOutput,
        beginMarker = beginMarker,
        endMarker = endMarker,
    )

    internal fun gzipAndWrapBase64(payloadBytes: ByteArray): String =
        RemotePosixShellSupport.gzipAndWrapBase64(payloadBytes)

    internal fun sha256Hex(payloadBytes: ByteArray): String =
        RemotePosixShellSupport.sha256Hex(payloadBytes)

    internal fun stripAnsi(raw: String): String = RemotePosixShellSupport.stripAnsi(raw)

    internal fun formatKeepAliveBadge(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
        "SYSTEMD_SYSTEM" -> "systemd"
        "SYSTEMD_USER" -> "systemd --user"
        "CRON_WATCHDOG" -> "cron"
        else -> ""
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
            lines += """SERVER_NOW_MS=0; if command -v python3 >/dev/null 2>&1; then SERVER_NOW_MS=$(python3 -c 'import time; print(int(time.time()*1000))' 2>/dev/null || echo 0); elif command -v date >/dev/null 2>&1; then _sec=$(date +%s 2>/dev/null || echo 0); case "${'$'}_sec" in *[!0-9]*|"") SERVER_NOW_MS=0 ;; *) SERVER_NOW_MS="${'$'}{_sec}000" ;; esac; fi"""
            lines += """printf '%s\n' "${PULL_STATUS_MARKER_PREFIX}running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE|script_ver=${'$'}SCRIPT_VER|server_now_ms=${'$'}SERVER_NOW_MS""""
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
}
