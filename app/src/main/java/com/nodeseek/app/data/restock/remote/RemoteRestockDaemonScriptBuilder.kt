package com.nodeseek.app.data.restock.remote

import com.nodeseek.app.data.remote.RemoteDaemonResourceLoader
import com.nodeseek.app.data.remote.RemotePosixShellSupport
import com.nodeseek.app.domain.restock.remote.RemoteEnvProbeResult
import com.nodeseek.app.domain.restock.remote.RemoteKeepAliveMode

/**
 * Generates the zero-dependency Python 3.8+ remote restock daemon (`anode_restockd.py`, loaded
 * from packaged classpath resource `daemons/anode_restockd.py`) and POSIX-compatible shell scripts
 * for environment probing, `systemd`/`crontab` installation, hot config reload, loopback-only
 * FlareSolverr Docker deployment, remote URL probing, remote test push, and complete uninstall
 * + credential wipe.
 *
 * Security invariants:
 * - `anode_restockd.py` uses ONLY Python 3.8+ standard library modules and opens ZERO inbound ports.
 * - Remote directory `~/.anode/restock` is strictly `0700`; config/state/events files are `0600`
 *   written via temp-file + `os.replace`.
 * - `--probe-url -` passes probe payloads (which may contain FlareSolverr Basic Auth URLs) strictly
 *   via single-quoted stdin heredoc rather than CLI arguments, keeping `/proc/<pid>/cmdline` clean.
 * - Optional FlareSolverr container binds strictly to `127.0.0.1:8191:8191` (never `0.0.0.0:8191`).
 */
object RemoteRestockDaemonScriptBuilder {

    const val CURRENT_SCRIPT_VERSION: Int = 5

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
    internal const val PROBE_PAYLOAD_HEREDOC_DELIMITER: String = "__ANODE_PROBE_PAYLOAD__"
    internal const val JSON_BEGIN_MARKER: String = "__ANODE_RESTOCK_JSON_BEGIN__"
    internal const val JSON_END_MARKER: String = "__ANODE_RESTOCK_JSON_END__"
    internal const val TEST_PUSH_MARKER_PREFIX: String = "__ANODE_RESTOCK_TEST_PUSH__|"

    private const val MAX_REMOTE_PULL_READ_BYTES: Int = 1024 * 1024

    private val STOP_VERIFIED_PID_SHELL: String = RemotePosixShellSupport.STOP_VERIFIED_PID_SHELL
    private val EXPORT_USER_SYSTEMD_ENV_SHELL: String = RemotePosixShellSupport.EXPORT_USER_SYSTEMD_ENV_SHELL
    private val STOP_ALL_DAEMON_PIDS_SHELL: String = RemotePosixShellSupport.buildStopAllDaemonPidsShell(
        scriptName = REMOTE_SCRIPT_NAME,
        pidName = REMOTE_PID_NAME,
        stateName = REMOTE_STATE_NAME,
    )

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
        val serverNowEpochMillis: Long = 0L,
    )

    /**
     * Returns the complete Python 3.8+ standard-library-only `anode_restockd.py` source loaded
     * from packaged classpath resource `daemons/anode_restockd.py`.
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
            tempFilePrefix = ".anode_stage_",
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
        """printf '%s\n' "__ANODE_RESTOCK_PREP__|script_ver=${'$'}_sv"""",
    ).joinToString("\n")

    fun parsePrepareScriptVersion(rawOutput: String): Int? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, "__ANODE_RESTOCK_PREP__|", pickLast = true)
            ?: return null
        return kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 }
    }

    fun buildInstallAndStartDaemonScript(
        promoteScriptTmp: Boolean,
        promoteConfigTmp: Boolean,
        promoteStateTmp: Boolean,
    ): String {
        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            EXPORT_USER_SYSTEMD_ENV_SHELL,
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
        parts += """KILL_BIN=$(command -v kill 2>/dev/null || echo /bin/kill)"""
        parts += """RUN_USER=$(id -un 2>/dev/null || whoami 2>/dev/null || echo root)"""
        parts += """IS_ROOT=0; [ "$(id -u 2>/dev/null || echo 1)" -eq 0 ] && IS_ROOT=1"""
        parts += """SUDO_NP=0; if [ "${'$'}IS_ROOT" -eq 0 ] && command -v sudo >/dev/null 2>&1 && sudo -n true >/dev/null 2>&1; then SUDO_NP=1; fi"""
        parts += """SUDO=""; [ "${'$'}IS_ROOT" -eq 0 ] && [ "${'$'}SUDO_NP" -eq 1 ] && SUDO="sudo -n""""
        parts += """HAS_SYSTEMD=0; if command -v systemctl >/dev/null 2>&1 && [ -d /run/systemd/system ]; then HAS_SYSTEMD=1; fi"""
        parts += """HAS_USER_SYSTEMD=0; if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && systemctl --user show-environment >/dev/null 2>&1; then HAS_USER_SYSTEMD=1; fi"""
        parts += """HAS_CRONTAB=0; command -v crontab >/dev/null 2>&1 && HAS_CRONTAB=1"""
        parts += """remove_anode_cron() { if [ "${'$'}HAS_CRONTAB" -eq 1 ]; then _cur=$(crontab -l 2>/dev/null || true); _flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-restock-watchdog' || true); if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; fi; }"""
        parts += """disable_user_systemd() { if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ]; then systemctl --user disable --now "$SYSTEMD_SERVICE_NAME" >/dev/null 2>&1 || true; rm -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" 2>/dev/null || true; systemctl --user daemon-reload >/dev/null 2>&1 || true; fi; }"""
        parts += """stop_standalone_daemon() { $STOP_ALL_DAEMON_PIDS_SHELL; }"""
        parts += """INSTALLED_MODE="NONE""""
        // 1. Try SYSTEMD_SYSTEM when root or passwordless sudo + systemd active
        parts += """if [ "${'$'}HAS_SYSTEMD" -eq 1 ] && { [ "${'$'}IS_ROOT" -eq 1 ] || [ "${'$'}SUDO_NP" -eq 1 ]; }; then """ +
            """disable_user_systemd; """ +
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
        // 2. Try SYSTEMD_USER when non-root without passwordless sudo ONLY if linger is verified enabled
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_USER_SYSTEMD" -eq 1 ]; then """ +
            """command -v loginctl >/dev/null 2>&1 && loginctl enable-linger "${'$'}RUN_USER" >/dev/null 2>&1 || true; """ +
            """_linger_ok=0; """ +
            """if [ -f "/var/lib/systemd/linger/${'$'}RUN_USER" ]; then _linger_ok=1; """ +
            """elif command -v loginctl >/dev/null 2>&1 && loginctl show-user "${'$'}RUN_USER" -p Linger 2>/dev/null | grep -qi 'Linger=yes'; then _linger_ok=1; fi; """ +
            """if [ "${'$'}_linger_ok" -eq 1 ]; then """ +
            """stop_standalone_daemon; """ +
            """remove_anode_cron; """ +
            """mkdir -p "${'$'}HOME/.config/systemd/user"; """ +
            """cat <<EOF > "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME"
[Unit]
Description=Anode Cloud Restock Monitor Daemon (User)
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
        // 3. Fallback to CRON_WATCHDOG
        parts += """if [ "${'$'}INSTALLED_MODE" = "NONE" ] && [ "${'$'}HAS_CRONTAB" -eq 1 ]; then """ +
            """disable_user_systemd; """ +
            """stop_standalone_daemon; """ +
            """_cur=$(crontab -l 2>/dev/null | grep -v 'anode-restock-watchdog' || true); """ +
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
        parts += """_chk=0; _alive=0; while [ "${'$'}_chk" -lt 5 ]; do """ +
            """sleep 0.4 2>/dev/null || sleep 1; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_SYSTEM" ] && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_USER" ] && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _p=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_p" ] && [ "${'$'}_p" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_p" 2>/dev/null; then _alive=1; break; fi; fi; """ +
            """_chk=$((_chk + 1)); done"""
        parts += buildProbeEmitSnippet(emitFullProbe = true)
        parts += """if [ "${'$'}RUNNING" -ne 1 ]; then """ +
            """echo "远端补货守护进程启动后未存活（mode=${'$'}INSTALLED_MODE）" >&2; """ +
            """if [ -f "${'$'}BASE/daemon.log" ]; then tail -n 15 "${'$'}BASE/daemon.log" >&2 || true; fi; """ +
            """if [ "${'$'}INSTALLED_MODE" = "SYSTEMD_SYSTEM" ] && command -v journalctl >/dev/null 2>&1; then ${'$'}SUDO journalctl -u "$SYSTEMD_SERVICE_NAME" -n 10 --no-pager >&2 2>/dev/null || true; fi; """ +
            """exit 12; """ +
            """fi"""
        return parts.joinToString("\n")
    }

    fun buildPromoteConfigAndReloadScript(promoteScriptTmp: Boolean = false): String {
        val parts = mutableListOf(
            """set -e""",
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            EXPORT_USER_SYSTEMD_ENV_SHELL,
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """chmod 700 "${'$'}BASE" 2>/dev/null || true""",
        )
        if (promoteScriptTmp) {
            parts += """chmod 700 "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" && mv -f "${'$'}BASE/.$REMOTE_SCRIPT_NAME.tmp" "${'$'}BASE/$REMOTE_SCRIPT_NAME""""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "missing $REMOTE_SCRIPT_NAME" >&2; exit 2; }"""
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
        parts += """if [ "${'$'}RELOADED" -eq 0 ] && command -v python3 >/dev/null 2>&1; then """ +
            """python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --watchdog; """ +
            """fi"""
        parts += """_alive=0; _chk=0; while [ "${'$'}_chk" -lt 4 ]; do """ +
            """if command -v systemctl >/dev/null 2>&1 && [ -f "/etc/systemd/system/$SYSTEMD_SERVICE_NAME" ] && systemctl is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if command -v systemctl >/dev/null 2>&1 && [ -f "${'$'}HOME/.config/systemd/user/$SYSTEMD_SERVICE_NAME" ] && systemctl --user is-active --quiet "$SYSTEMD_SERVICE_NAME" 2>/dev/null; then _alive=1; break; fi; """ +
            """if [ -f "${'$'}BASE/$REMOTE_PID_NAME" ]; then _p=$(tr -dc '0-9' < "${'$'}BASE/$REMOTE_PID_NAME" 2>/dev/null || true); if [ -n "${'$'}_p" ] && [ "${'$'}_p" -gt 1 ] 2>/dev/null && kill -0 "${'$'}_p" 2>/dev/null; then _alive=1; break; fi; fi; """ +
            """sleep 0.3 2>/dev/null || sleep 1; _chk=$((_chk + 1)); done"""
        parts += """if [ "${'$'}_alive" -ne 1 ]; then echo "配置已写入，但远端守护进程未在运行" >&2; [ -f "${'$'}BASE/daemon.log" ] && tail -n 10 "${'$'}BASE/daemon.log" >&2 || true; exit 13; fi"""
        return parts.joinToString("\n")
    }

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
        """PULL_OK=0; PULL_ERR="" """,
        """if PULL_ERR=$(${'$'}DOCKER_CMD pull $FLARESOLVERR_IMAGE 2>&1); then PULL_OK=1; fi""",
        """if [ "${'$'}PULL_OK" -eq 0 ]; then """ +
            """if ! ${'$'}DOCKER_CMD image inspect $FLARESOLVERR_IMAGE >/dev/null 2>&1; then """ +
            """echo "拉取 FlareSolverr 镜像失败且本地无缓存：$(printf '%s' "${'$'}PULL_ERR" | tail -n 3)" >&2; exit 12; """ +
            """fi; """ +
            """echo "WARN: 拉取最新 FlareSolverr 镜像失败，回退使用本地缓存镜像" >&2; """ +
            """fi""",
        """${'$'}DOCKER_CMD rm -f $FLARESOLVERR_CONTAINER_NAME >/dev/null 2>&1 || true""",
        """${'$'}DOCKER_CMD run -d --restart unless-stopped --name $FLARESOLVERR_CONTAINER_NAME --shm-size=512m --log-opt max-size=10m --log-opt max-file=2 -e LANG=en_US -e TZ=UTC -e LOG_LEVEL=info -p $FLARESOLVERR_LOOPBACK_BIND $FLARESOLVERR_IMAGE""",
        """READY=0; _i=0; while [ "${'$'}_i" -lt 30 ]; do """ +
            """_c_run=$(${'$'}DOCKER_CMD inspect -f '{{.State.Running}}' $FLARESOLVERR_CONTAINER_NAME 2>/dev/null || echo "false"); """ +
            """if [ "${'$'}_c_run" != "true" ] && [ "${'$'}_i" -ge 3 ]; then break; fi; """ +
            """if command -v python3 >/dev/null 2>&1; then """ +
            """if python3 -c 'import urllib.request; op=urllib.request.build_opener(urllib.request.ProxyHandler({})); r=op.open(urllib.request.Request("http://127.0.0.1:8191/v1", data=b"{\"cmd\":\"sessions.list\"}", headers={"Content-Type":"application/json"}), timeout=2); r.close(); raise SystemExit(0 if r.status==200 else 1)' >/dev/null 2>&1; then READY=1; break; fi; """ +
            """elif command -v curl >/dev/null 2>&1; then """ +
            """if curl -fsS -m 2 --noproxy '*' -H "Content-Type: application/json" -d '{"cmd":"sessions.list"}' http://127.0.0.1:8191/v1 >/dev/null 2>&1; then READY=1; break; fi; """ +
            """fi; """ +
            """sleep 1; _i=$((_i + 1)); done""",
        """if [ "${'$'}READY" -ne 1 ]; then """ +
            """_c_st=$(${'$'}DOCKER_CMD inspect -f '{{.State.Status}} (oom={{.State.OOMKilled}}, exit={{.State.ExitCode}})' $FLARESOLVERR_CONTAINER_NAME 2>/dev/null || echo "unknown"); """ +
            """echo "FlareSolverr 容器 30s 内未就绪（状态：${'$'}_c_st）" >&2; """ +
            """${'$'}DOCKER_CMD logs --tail 20 $FLARESOLVERR_CONTAINER_NAME >&2 2>/dev/null || true; """ +
            """exit 13; """ +
            """fi""",
    ).joinToString("\n")

    /**
     * Runs `anode_restockd.py --probe-url -` receiving the base64 payload strictly via single-quoted
     * stdin heredoc (never exposing FlareSolverr Basic Auth in `/proc/<pid>/cmdline`), wrapped in
     * deterministic JSON markers.
     */
    fun buildProbeUrlCommand(
        base64Payload: String,
        promoteScriptTmp: Boolean = false,
        stagedScriptTmpName: String = ".$REMOTE_SCRIPT_NAME.tmp",
    ): String {
        val clean = base64Payload.trim()
        require(clean.isNotEmpty() && RemotePosixShellSupport.SAFE_BASE64_REGEX.matches(clean)) {
            "Invalid base64 probe payload"
        }
        val parts = mutableListOf(
            """export PATH="${'$'}PATH:/usr/local/bin:/usr/sbin:/sbin"""",
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        )
        if (promoteScriptTmp) {
            val cleanTmpName = RemotePosixShellSupport.validateSafeStagedFilename(stagedScriptTmpName)
            parts += """trap 'rm -f "${'$'}BASE/$cleanTmpName" 2>/dev/null || true' EXIT HUP INT TERM"""
            parts += """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE""""
            parts += """[ -f "${'$'}BASE/$cleanTmpName" ] && chmod 600 "${'$'}BASE/$cleanTmpName" && mv -f "${'$'}BASE/$cleanTmpName" "${'$'}BASE/$REMOTE_SCRIPT_NAME" || exit 5"""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "远端守护脚本尚未部署，请先完成云端部署" >&2; exit 4; }"""
        parts += """printf '%s%s\n' '__ANODE_RESTOCK_' 'JSON_BEGIN__'"""
        parts += """python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --probe-url - <<'$PROBE_PAYLOAD_HEREDOC_DELIMITER'"""
        parts += clean
        parts += PROBE_PAYLOAD_HEREDOC_DELIMITER
        parts += """_rc=${'$'}?"""
        parts += """printf '\n%s%s\n' '__ANODE_RESTOCK_' 'JSON_END__'"""
        parts += """exit "${'$'}_rc""""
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
        val cleanTmpName = if (promoteScriptTmp) {
            RemotePosixShellSupport.validateSafeStagedFilename(stagedScriptTmpName)
        } else {
            stagedScriptTmpName.trim()
        }
        val cleanTestCfgName = if (useTempConfig) {
            RemotePosixShellSupport.validateSafeStagedFilename(testConfigName)
        } else {
            REMOTE_CONFIG_NAME
        }
        val trapTargets = buildList {
            if (useTempConfig) add(""""${'$'}BASE/$cleanTestCfgName"""")
            if (promoteScriptTmp) add(""""${'$'}BASE/$cleanTmpName"""")
        }
        if (trapTargets.isNotEmpty()) {
            parts += """trap 'rm -f ${trapTargets.joinToString(" ")} 2>/dev/null || true' EXIT HUP INT TERM"""
        }
        parts += """mkdir -p "${'$'}HOME/.anode" "${'$'}BASE" && chmod 700 "${'$'}HOME/.anode" "${'$'}BASE""""
        if (promoteScriptTmp) {
            parts += """if [ -f "${'$'}BASE/$cleanTmpName" ]; then chmod 700 "${'$'}BASE/$cleanTmpName" && mv -f "${'$'}BASE/$cleanTmpName" "${'$'}BASE/$REMOTE_SCRIPT_NAME"; fi"""
        }
        val cfgPath = if (useTempConfig) {
            parts += """chmod 600 "${'$'}BASE/$cleanTestCfgName" 2>/dev/null || true"""
            """${'$'}BASE/$cleanTestCfgName"""
        } else {
            """${'$'}BASE/$REMOTE_CONFIG_NAME"""
        }
        parts += """[ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ] || { echo "远端守护脚本不存在" >&2; exit 4; }"""
        parts += """_out=$(python3 "${'$'}BASE/$REMOTE_SCRIPT_NAME" --dir "${'$'}BASE" --config "$cfgPath" --test-push 2>&1); _rc=${'$'}?"""
        if (useTempConfig) {
            parts += """rm -f "${'$'}BASE/$cleanTestCfgName" 2>/dev/null || true"""
        }
        parts += """_clean=$(printf '%s' "${'$'}_out" | tr '\r\n|' '   ')"""
        parts += """printf '%s\n' "${TEST_PUSH_MARKER_PREFIX}ok=$([ "${'$'}_rc" -eq 0 ] && echo 1 || echo 0)|detail=${'$'}_clean""""
        parts += """exit "${'$'}_rc""""
        return parts.joinToString("\n")
    }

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
            """if printf '%s\n' "${'$'}_cur" | grep -q 'anode-restock-watchdog'; then """ +
            """_flt=$(printf '%s\n' "${'$'}_cur" | grep -v 'anode-restock-watchdog' || true); """ +
            """if [ -n "${'$'}_flt" ]; then printf '%s\n' "${'$'}_flt" | crontab - 2>/dev/null || true; else crontab -r 2>/dev/null || true; fi; """ +
            """fi; """ +
            """fi""",
        STOP_ALL_DAEMON_PIDS_SHELL,
        """rm -rf "${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
        """rmdir "${'$'}HOME/.anode" 2>/dev/null || true""",
    ).joinToString("\n")

    fun parseEnvironmentProbeOutput(rawOutput: String): RemoteEnvProbeResult? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, PROBE_MARKER_PREFIX, pickLast = true)
            ?: return null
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

    fun parsePullStatusOutput(rawOutput: String): RemotePullStatus? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, PULL_STATUS_MARKER_PREFIX, pickLast = true)
            ?: return null
        return RemotePullStatus(
            daemonRunning = kv["running"] == "1",
            keepAliveMode = parseKeepAliveMode(kv["keep_alive"]),
            localFlareSolverrReachable = kv["fs_local"] == "1",
            installedScriptVersion = kv["script_ver"]?.toIntOrNull()?.takeIf { it >= 0 },
            serverNowEpochMillis = kv["server_now_ms"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
        )
    }

    fun extractMarkedJsonPayload(rawOutput: String): String? {
        val cleaned = stripAnsi(rawOutput).replace("\r\n", "\n").replace("\r", "\n")
        val startIdx = cleaned.lastIndexOf(JSON_BEGIN_MARKER)
        if (startIdx < 0) return null
        val contentStart = startIdx + JSON_BEGIN_MARKER.length
        val endIdx = cleaned.indexOf(JSON_END_MARKER, contentStart)
        if (endIdx < 0) return null
        return cleaned.substring(contentStart, endIdx).trim().takeIf { it.isNotEmpty() }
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

    fun parseTestPushOutput(rawOutput: String): Pair<Boolean, String>? {
        val kv = RemotePosixShellSupport.parseMarkerKeyValues(rawOutput, TEST_PUSH_MARKER_PREFIX, pickLast = true)
            ?: return null
        return (kv["ok"] == "1") to kv["detail"].orEmpty()
    }

    internal fun stripAnsi(raw: String): String = RemotePosixShellSupport.stripAnsi(raw)

    private fun parseKeepAliveMode(raw: String?): RemoteKeepAliveMode =
        when (raw?.trim()?.uppercase()) {
            "SYSTEMD_SYSTEM" -> RemoteKeepAliveMode.SYSTEMD_SYSTEM
            "SYSTEMD_USER" -> RemoteKeepAliveMode.SYSTEMD_USER
            "CRON_WATCHDOG" -> RemoteKeepAliveMode.CRON_WATCHDOG
            else -> RemoteKeepAliveMode.NONE
        }

    private fun buildProbeEmitSnippet(emitFullProbe: Boolean): String {
        val lines = mutableListOf(
            """BASE="${'$'}HOME/$REMOTE_BASE_DIR_REL"""",
            """SCRIPT_VER=""""",
            """if [ -f "${'$'}BASE/$REMOTE_SCRIPT_NAME" ]; then SCRIPT_VER=$(sed -n 's/^SCRIPT_VERSION = \([0-9][0-9]*\).*/\1/p' "${'$'}BASE/$REMOTE_SCRIPT_NAME" 2>/dev/null | head -n 1); fi""",
            """FS_LOCAL=0""",
            """if command -v python3 >/dev/null 2>&1; then python3 -c 'import urllib.request; op=urllib.request.build_opener(urllib.request.ProxyHandler({})); r=op.open(urllib.request.Request("http://127.0.0.1:8191/v1", data=b"{\"cmd\":\"sessions.list\"}", headers={"Content-Type":"application/json"}), timeout=2); raise SystemExit(0 if r.status==200 else 1)' >/dev/null 2>&1 && FS_LOCAL=1 || true; """ +
                """elif command -v curl >/dev/null 2>&1; then curl -fsS -m 2 --noproxy '*' -H "Content-Type: application/json" -d '{"cmd":"sessions.list"}' http://127.0.0.1:8191/v1 >/dev/null 2>&1 && FS_LOCAL=1 || true; fi""",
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
            lines += """SERVER_NOW_MS=0; if command -v python3 >/dev/null 2>&1; then SERVER_NOW_MS=$(python3 -c 'import time; print(int(time.time()*1000))' 2>/dev/null || echo 0); fi"""
            lines += """printf '%s\n' "${PULL_STATUS_MARKER_PREFIX}running=${'$'}RUNNING|keep_alive=${'$'}KEEP_ALIVE|fs_local=${'$'}FS_LOCAL|script_ver=${'$'}SCRIPT_VER|server_now_ms=${'$'}SERVER_NOW_MS""""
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
}
