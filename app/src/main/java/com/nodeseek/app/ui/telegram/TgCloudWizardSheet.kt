@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.telegram

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nodeseek.app.domain.ssh.SshAuthMethod
import com.nodeseek.app.domain.ssh.SshConnectionMode
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.tgcloud.TgCloudEnvProbe
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.ui.components.PulseAlertDialog
import com.nodeseek.app.ui.components.PulseConfirmDialog
import com.nodeseek.app.ui.components.PulseDialogTone
import com.nodeseek.app.ui.components.PulseTextField
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.PulseSectionHeader
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.withTabularNumbers
import java.net.URI

/**
 * Snapshot of remote VPS environment probe checks displayed in Step 1 of [TgCloudWizardSheet].
 */
@Immutable
data class TgCloudEnvProbeUiModel(
    val python3Available: Boolean = false,
    val pythonVersion: String = "",
    val hasSystemd: Boolean = false,
    val hasUserSystemd: Boolean = false,
    val hasCrontab: Boolean = false,
    val keepAliveModeLabel: String = "",
    val totalMemoryMb: Int = 0,
    val availableMemoryMb: Int = 0,
    val isDaemonRunning: Boolean = false,
    val installedScriptVersion: Int? = null,
    val transportLabel: String = "",
    val probedAtEpochMillis: Long = 0L,
    val probeError: String? = null,
) {
    val isPython38OrNewer: Boolean
        get() = python3Available && isPythonVersionSupported(pythonVersion)

    val hasSupportedKeepAlive: Boolean
        get() = hasSystemd || hasUserSystemd || hasCrontab ||
            (keepAliveModeLabel.isNotBlank() && !keepAliveModeLabel.contains("未检测"))

    val resolvedKeepAliveDisplay: String
        get() = when {
            keepAliveModeLabel.isNotBlank() && !keepAliveModeLabel.contains("未检测") -> keepAliveModeLabel
            hasSystemd -> "systemd"
            hasUserSystemd -> "systemd --user"
            hasCrontab -> "cron（自动保活）"
            else -> "未检测到 systemd / cron"
        }
}

fun TgCloudEnvProbe.toUiModel(probedAtEpochMillis: Long = System.currentTimeMillis()): TgCloudEnvProbeUiModel {
    val resolvedKeepAlive = keepAliveModeLabel.trim().ifBlank { recommendedKeepAliveModeLabel }
    return TgCloudEnvProbeUiModel(
        python3Available = python3Available,
        pythonVersion = pythonVersion.trim(),
        hasSystemd = hasSystemd,
        hasUserSystemd = hasUserSystemd,
        hasCrontab = hasCrontab,
        keepAliveModeLabel = resolvedKeepAlive,
        totalMemoryMb = totalMemoryMb,
        availableMemoryMb = availableMemoryMb,
        isDaemonRunning = isDaemonRunning,
        installedScriptVersion = installedScriptVersion,
        transportLabel = transportLabel.trim(),
        probedAtEpochMillis = probedAtEpochMillis,
        probeError = null,
    )
}

/**
 * Complete, immutable UI state for [TgCloudWizardSheet].
 */
@Immutable
data class TgCloudWizardUiState(
    val isAlreadyHosted: Boolean = false,
    val hostedServerId: String? = null,
    val availableServers: List<SshServerProfile> = emptyList(),
    val selectedServerId: String? = null,
    val isProbingServer: Boolean = false,
    val envProbe: TgCloudEnvProbeUiModel? = null,
    val pollingTier: TgCloudPollingTier = TgCloudPollingTier.STANDARD,
    val boundAccountUid: Long? = null,
    val boundAccountUsername: String = "",
    val currentSessionUid: Long? = null,
    val currentSessionUsername: String = "",
    val seekMailCloudOtpEnabled: Boolean = false,
    val isSeekMailApiKeyConfigured: Boolean = false,
    val interactiveStatusCommandEnabled: Boolean = true,
    val statusCommandConflictDisabled: Boolean = false,
    val useManualCookieOverride: Boolean = false,
    val manualCookieInput: String = "",
    val manualUserAgentInput: String = "",
    val outboundProxyInput: String = "",
    val hasCredentialUploadConsent: Boolean = false,
    val isTelegramBotConfigured: Boolean = false,
    val hasUnsavedTelegramChanges: Boolean = false,
    val isSendingRemoteTestPush: Boolean = false,
    val remoteTestPushFeedback: String? = null,
    val remoteTestPushSuccess: Boolean? = null,
    val isSubmittingDeploy: Boolean = false,
    val isMigrating: Boolean = false,
    val isUninstalling: Boolean = false,
    val canForceLocalUnbind: Boolean = false,
    val operationError: String? = null,
) {
    val selectedServer: SshServerProfile?
        get() = selectedServerId?.let { id -> availableServers.firstOrNull { it.id == id } }

    val hasAdvancedOptionsConfigured: Boolean
        get() = !interactiveStatusCommandEnabled ||
            statusCommandConflictDisabled ||
            useManualCookieOverride ||
            manualCookieInput.isNotBlank() ||
            manualUserAgentInput.isNotBlank() ||
            outboundProxyInput.isNotBlank()

    val isBusy: Boolean
        get() = isSubmittingDeploy || isMigrating || isUninstalling
}

/**
 * Blocking validation issues preventing deployment or config sync of the VPS Telegram Cloud daemon.
 */
enum class TgCloudDeployBlockingIssue(val message: String) {
    MISSING_TELEGRAM_BOT_CONFIG("请先在页面中填写并保存有效的 Telegram Bot Token 与 Chat ID"),
    MISSING_SSH_HOST("请先选择一台可用于 7×24 托管的 VPS（支持直连 SSH 或哪吒 v1 / Komari 探针终端）"),
    SELECTED_HOST_MISSING_CREDENTIALS("所选主机不支持探针免密终端且缺少直连 SSH 密码/私钥，请先前往轻量 SSH 补全"),
    PYTHON3_MISSING_OR_TOO_OLD("远端主机未检测到 Python 3.8+，请先安装 Python 3.8 及以上版本后重试"),
    NO_KEEP_ALIVE_BACKEND("远端主机未检测到 systemd 或 cron 保活环境"),
    MISSING_MANUAL_COOKIE("已开启手动 Cookie 覆盖，请填写有效的 NodeSeek Cookie Header"),
    INVALID_OUTBOUND_PROXY("云端出口代理地址无效，仅支持 http://、https://、socks5:// 或 socks5h:// 协议"),
    MISSING_CREDENTIAL_CONSENT("请先勾选安全授权，同意以 0600 权限将配置写入所选 VPS (~/.anode/tg_monitor/config.json)"),
}

/**
 * Non-blocking advisory warnings surfaced inside [TgCloudWizardSheet].
 */
enum class TgCloudDeployWarning(val message: String) {
    ENV_NOT_PROBED_YET("尚未执行主机环境检测，建议先点击「检测主机环境」确认 Python 3.8+、保活与内存"),
    SEEK_MAIL_API_KEY_MISSING("已开启 Seek 邮箱云端验证码守望，但尚未配置 seek.li API Key，该模块暂不会生效"),
    NO_NODESEEK_ACCOUNT_OR_COOKIE("当前未登录 NodeSeek 账号且未填写手动 Cookie；公开 RSS 雷达与探针可正常运行，站内回复/私信与追更将待登录后生效"),
    TELEGRAM_CONFIG_UNSAVED("检测到 Telegram 连接草稿尚未保存，云端将使用当前已保存的 Bot 配置"),
}

/**
 * Result of [validateTgCloudWizardReadiness].
 */
@Immutable
data class TgCloudDeployReadinessResult(
    val isReady: Boolean,
    val blockingIssues: List<TgCloudDeployBlockingIssue> = emptyList(),
    val warnings: List<TgCloudDeployWarning> = emptyList(),
) {
    val primaryBlockingMessage: String?
        get() = blockingIssues.firstOrNull()?.message
}

private val PYTHON_VERSION_REGEX = Regex("""(\d+)\.(\d+)""")
private val ALLOWED_PROXY_SCHEMES = setOf("http", "https", "socks5", "socks5h")

/**
 * Checks whether a reported Python version string satisfies Python 3.8+.
 * Returns `true` if version digits cannot be parsed (deferring to [TgCloudEnvProbe.python3Available]).
 */
fun isPythonVersionSupported(rawVersion: String): Boolean {
    val match = PYTHON_VERSION_REGEX.find(rawVersion) ?: return true
    val major = match.groupValues[1].toIntOrNull() ?: return true
    val minor = match.groupValues[2].toIntOrNull() ?: return true
    return major > 3 || (major == 3 && minor >= 8)
}

/**
 * Validates optional HTTP/HTTPS/SOCKS5/SOCKS5H outbound proxy URLs.
 */
fun isValidOutboundProxyUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme !in ALLOWED_PROXY_SCHEMES) return false
    if (uri.host.isNullOrBlank()) return false
    if (uri.port != -1 && uri.port !in 1..65535) return false
    return true
}

/**
 * Pure readiness validator for [TgCloudWizardUiState].
 */
fun validateTgCloudWizardReadiness(
    state: TgCloudWizardUiState,
): TgCloudDeployReadinessResult {
    val blocking = mutableListOf<TgCloudDeployBlockingIssue>()
    val warnings = mutableListOf<TgCloudDeployWarning>()

    if (!state.isTelegramBotConfigured) {
        blocking += TgCloudDeployBlockingIssue.MISSING_TELEGRAM_BOT_CONFIG
    } else if (state.hasUnsavedTelegramChanges) {
        warnings += TgCloudDeployWarning.TELEGRAM_CONFIG_UNSAVED
    }

    val selectedServer = state.selectedServer
    if (selectedServer == null) {
        blocking += TgCloudDeployBlockingIssue.MISSING_SSH_HOST
    } else if (!selectedServer.canRemoteExecute) {
        blocking += TgCloudDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS
    }

    val probe = state.envProbe
    if (probe == null) {
        warnings += TgCloudDeployWarning.ENV_NOT_PROBED_YET
    } else if (probe.probeError.isNullOrBlank()) {
        if (!probe.isPython38OrNewer) {
            blocking += TgCloudDeployBlockingIssue.PYTHON3_MISSING_OR_TOO_OLD
        }
        if (!probe.hasSupportedKeepAlive) {
            blocking += TgCloudDeployBlockingIssue.NO_KEEP_ALIVE_BACKEND
        }
    }

    if (state.useManualCookieOverride && state.manualCookieInput.trim().isEmpty()) {
        blocking += TgCloudDeployBlockingIssue.MISSING_MANUAL_COOKIE
    }

    val proxyTrimmed = state.outboundProxyInput.trim()
    if (proxyTrimmed.isNotEmpty() && !isValidOutboundProxyUrl(proxyTrimmed)) {
        blocking += TgCloudDeployBlockingIssue.INVALID_OUTBOUND_PROXY
    }

    if (!state.hasCredentialUploadConsent) {
        blocking += TgCloudDeployBlockingIssue.MISSING_CREDENTIAL_CONSENT
    }

    if (state.seekMailCloudOtpEnabled && !state.isSeekMailApiKeyConfigured) {
        warnings += TgCloudDeployWarning.SEEK_MAIL_API_KEY_MISSING
    }

    val hasAnyAccountBinding = (state.boundAccountUid != null && state.boundAccountUid > 0L) ||
        (state.currentSessionUid != null && state.currentSessionUid > 0L)
    if (!state.useManualCookieOverride && !hasAnyAccountBinding) {
        warnings += TgCloudDeployWarning.NO_NODESEEK_ACCOUNT_OR_COOKIE
    }

    return TgCloudDeployReadinessResult(
        isReady = blocking.isEmpty(),
        blockingIssues = blocking,
        warnings = warnings,
    )
}

/**
 * 3-step Material 3 Expressive [ModalBottomSheet] for deploying, configuring, hot-migrating,
 * or uninstalling the 24/7 VPS Telegram Cloud Monitor daemon (`~/.anode/tg_monitor/`).
 */
@Composable
fun TgCloudWizardSheet(
    state: TgCloudWizardUiState,
    onDismiss: () -> Unit,
    onSelectServer: (String) -> Unit,
    onSwitchServerConnectionMode: (serverId: String, mode: SshConnectionMode) -> Unit,
    onProbeSelectedServer: () -> Unit,
    onOpenLiteSsh: () -> Unit,
    onSelectPollingTier: (TgCloudPollingTier) -> Unit,
    onToggleSeekMailCloudOtp: (Boolean) -> Unit,
    onToggleInteractiveStatusCommand: (Boolean) -> Unit,
    onToggleManualCookieOverride: (Boolean) -> Unit,
    onManualCookieChange: (String) -> Unit,
    onPasteManualCookie: () -> Unit,
    onManualUserAgentChange: (String) -> Unit,
    onOutboundProxyChange: (String) -> Unit,
    onToggleCredentialUploadConsent: (Boolean) -> Unit,
    onSendRemoteTestPush: () -> Unit,
    onConfirmDeployOrSync: () -> Unit,
    onMigrateToServer: (targetServerId: String) -> Unit,
    onUninstallAndWipe: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ext = NodePulseThemeTokens.extendedColors
    val readiness = remember(state) { validateTgCloudWizardReadiness(state) }

    var advancedExpanded by rememberSaveable {
        mutableStateOf(state.hasAdvancedOptionsConfigured)
    }
    var showManualCookie by rememberSaveable { mutableStateOf(false) }
    var showMigrateDialog by rememberSaveable { mutableStateOf(false) }
    var showUninstallDialog by rememberSaveable { mutableStateOf(false) }

    val migrationCandidates = remember(state.availableServers, state.hostedServerId) {
        state.availableServers.filter { server ->
            server.canRemoteExecute && server.id != state.hostedServerId
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = PulseArchitecturalShapes.BottomSheetTop,
        containerColor = ext.cardSurfaceElevated,
        dragHandle = { BottomSheetDefaults.DragHandle() },
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TgCloudWizardHeader(
                isAlreadyHosted = state.isAlreadyHosted,
                onDismiss = onDismiss,
            )

            // ── Step 1: Primary VPS selection & environment check ──
            TgCloudHostSelectionSection(
                state = state,
                onSelectServer = onSelectServer,
                onSwitchServerConnectionMode = onSwitchServerConnectionMode,
                onProbeSelectedServer = onProbeSelectedServer,
                onOpenLiteSsh = onOpenLiteSsh,
            )

            PulseGradientDivider()

            // ── Step 2: Polling tier, bound NodeSeek account & SeekMail opt-in ──
            TgCloudTierAndModulesSection(
                state = state,
                onSelectPollingTier = onSelectPollingTier,
                onToggleSeekMailCloudOtp = onToggleSeekMailCloudOtp,
            )

            PulseGradientDivider()

            // ── Step 3: Collapsible Advanced Session & Command Settings ──
            TgCloudAdvancedSessionSection(
                state = state,
                expanded = advancedExpanded,
                onToggleExpanded = { advancedExpanded = !advancedExpanded },
                showManualCookie = showManualCookie,
                onToggleShowManualCookie = { showManualCookie = !showManualCookie },
                onToggleInteractiveStatusCommand = onToggleInteractiveStatusCommand,
                onToggleManualCookieOverride = onToggleManualCookieOverride,
                onManualCookieChange = onManualCookieChange,
                onPasteManualCookie = onPasteManualCookie,
                onManualUserAgentChange = onManualUserAgentChange,
                onOutboundProxyChange = onOutboundProxyChange,
            )

            PulseGradientDivider()

            // ── Consent & Action Footer ──
            TgCloudActionFooterSection(
                state = state,
                readiness = readiness,
                onToggleCredentialUploadConsent = onToggleCredentialUploadConsent,
                onSendRemoteTestPush = onSendRemoteTestPush,
                onConfirmDeployOrSync = onConfirmDeployOrSync,
                onRequestMigrate = { showMigrateDialog = true },
                onRequestUninstall = { showUninstallDialog = true },
            )
        }
    }

    if (showMigrateDialog) {
        TgCloudMigrateHostDialog(
            candidates = migrationCandidates,
            isMigrating = state.isMigrating,
            onDismiss = { showMigrateDialog = false },
            onOpenLiteSsh = {
                showMigrateDialog = false
                onOpenLiteSsh()
            },
            onConfirmMigrate = { targetId ->
                showMigrateDialog = false
                onMigrateToServer(targetId)
            },
        )
    }

    if (showUninstallDialog) {
        val forceLocal = state.canForceLocalUnbind
        PulseConfirmDialog(
            onDismissRequest = { showUninstallDialog = false },
            title = if (forceLocal) "强制本地解绑云端托管" else "卸载云端守护并清除凭据",
            message = if (forceLocal) {
                "远端主机当前无法连接。强制解绑将立即清除本机托管状态并恢复 WorkManager 本机轮询兜底；若旧 VPS 后续恢复联网，请手动停止并清理 ~/.anode/tg_monitor/ 以防重复推送。确定强制解绑吗？"
            } else {
                "将立即停止所选 VPS 上的 Telegram 云端守护进程、移除 systemd/cron 保活项，并彻底删除 ~/.anode/tg_monitor/ 下的脚本与 0600 凭据文件，同时自动恢复本机 WorkManager 轮询兜底。确定继续吗？"
            },
            confirmText = if (forceLocal) "确认强制本地解绑" else "确认卸载并清除",
            dismissText = "取消",
            tone = PulseDialogTone.DESTRUCTIVE,
            icon = Icons.Rounded.DeleteForever,
            confirmLoading = state.isUninstalling,
            onConfirm = {
                showUninstallDialog = false
                onUninstallAndWipe()
            },
        )
    }
}

@Composable
private fun TgCloudWizardHeader(
    isAlreadyHosted: Boolean,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(PulseArchitecturalShapes.MediumBadge)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isAlreadyHosted) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = if (isAlreadyHosted) "管理 7×24 Telegram 云端守护" else "部署 7×24 Telegram 云端守护",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "无需 App 在线 · 关机照推 TG · 0600 凭据保护与模块熔断",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "关闭",
            )
        }
    }
}

@Composable
private fun TgCloudHostSelectionSection(
    state: TgCloudWizardUiState,
    onSelectServer: (String) -> Unit,
    onSwitchServerConnectionMode: (String, SshConnectionMode) -> Unit,
    onProbeSelectedServer: () -> Unit,
    onOpenLiteSsh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PulseSectionHeader(
            title = "1. 选择主托管 VPS 与环境检测",
            subtitle = "支持直连 SSH 与哪吒 v1 / Komari 探针免密终端",
            icon = Icons.Rounded.Dns,
            accentColor = MaterialTheme.colorScheme.primary,
            trailing = if (state.availableServers.isNotEmpty()) {
                {
                    TextButton(
                        onClick = onOpenLiteSsh,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "管理主机",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            } else {
                null
            },
        )

        if (state.availableServers.isEmpty()) {
            TgCloudEmptySshVaultCard(onOpenLiteSsh = onOpenLiteSsh)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.availableServers.forEach { server ->
                    TgCloudHostOptionRow(
                        server = server,
                        isSelected = server.id == state.selectedServerId,
                        isCurrentHosted = state.isAlreadyHosted && server.id == state.hostedServerId,
                        isSwitchingDisabled = state.isProbingServer || state.isBusy,
                        onSelect = { onSelectServer(server.id) },
                        onCompleteCredentials = onOpenLiteSsh,
                        onSwitchConnectionMode = { mode ->
                            onSwitchServerConnectionMode(server.id, mode)
                        },
                    )
                }
            }
        }

        val selected = state.selectedServer
        if (selected != null && selected.canRemoteExecute) {
            TgCloudEnvProbeCard(
                server = selected,
                isProbing = state.isProbingServer,
                probe = state.envProbe,
                onProbeClick = onProbeSelectedServer,
                onSwitchConnectionMode = { mode ->
                    onSwitchServerConnectionMode(selected.id, mode)
                },
            )
        }
    }
}

@Composable
private fun TgCloudEmptySshVaultCard(
    onOpenLiteSsh: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pulseCard(shape = PulseArchitecturalShapes.EditorialCard)
            .padding(horizontal = 16.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(28.dp),
        )
        Text(
            text = "轻量 SSH 保险库暂无可用 VPS",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "请先在轻量 SSH 保险库中添加配置了密码或私钥的 Linux VPS，或同步哪吒 v1 / Komari 探针主机，再回来一键部署。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(
            onClick = onOpenLiteSsh,
            shape = PulseArchitecturalShapes.MediumBadge,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Dns,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "前往轻量 SSH 添加主机",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun TgCloudHostOptionRow(
    server: SshServerProfile,
    isSelected: Boolean,
    isCurrentHosted: Boolean,
    isSwitchingDisabled: Boolean,
    onSelect: () -> Unit,
    onCompleteCredentials: () -> Unit,
    onSwitchConnectionMode: (SshConnectionMode) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val shape = PulseArchitecturalShapes.EditorialCard
    val canExec = server.canRemoteExecute
    val execMode = server.resolvedRemoteExecutionMode
    val isDualModeCapable = server.canDirectSsh && server.supportsPanelTerminalProtocol
    val borderColor = if (isSelected && canExec) MaterialTheme.colorScheme.primary else ext.cardBorder
    val containerColor = when {
        isSelected && canExec -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        !canExec -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> ext.cardSurface
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(containerColor)
            .border(
                width = if (isSelected && canExec) 1.25.dp else 0.85.dp,
                color = borderColor,
                shape = shape,
            )
            .then(
                if (canExec) {
                    Modifier.clickable(role = Role.RadioButton, onClick = onSelect)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (canExec) {
            RadioButton(
                selected = isSelected,
                onClick = onSelect,
                modifier = Modifier.size(20.dp),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Key,
                contentDescription = null,
                tint = ext.onDrumstickContainer,
                modifier = Modifier.size(20.dp),
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = server.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (canExec) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isCurrentHosted) {
                    PulseAccentPill(
                        text = "当前托管",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                val probeLabel = server.probePanelShortLabel
                if (probeLabel != null && (execMode == SshConnectionMode.PANEL_TERMINAL || isDualModeCapable || !canExec)) {
                    PulseAccentPill(
                        text = probeLabel,
                        containerColor = if (canExec) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (canExec) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = server.displayAddress,
                    style = MaterialTheme.typography.bodySmall.withTabularNumbers(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val modeSuffix = when {
                    !canExec -> null
                    execMode == SshConnectionMode.PANEL_TERMINAL ->
                        if (server.canDirectSsh) "· 探针终端" else "· 探针终端免密"
                    server.canDirectSsh ->
                        if (server.authMethod == SshAuthMethod.PRIVATE_KEY) "· 私钥" else "· 密码"
                    else -> null
                }
                if (modeSuffix != null) {
                    Text(
                        text = modeSuffix,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (execMode == SshConnectionMode.PANEL_TERMINAL) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            if (isSelected && isDualModeCapable) {
                FlowRow(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "连接方式：",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                    FilterChip(
                        selected = execMode == SshConnectionMode.DIRECT_SSH,
                        enabled = !isSwitchingDisabled,
                        onClick = { onSwitchConnectionMode(SshConnectionMode.DIRECT_SSH) },
                        label = {
                            Text(
                                text = SshConnectionMode.DIRECT_SSH.label,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                    )
                    FilterChip(
                        selected = execMode == SshConnectionMode.PANEL_TERMINAL,
                        enabled = !isSwitchingDisabled,
                        onClick = { onSwitchConnectionMode(SshConnectionMode.PANEL_TERMINAL) },
                        label = {
                            Text(
                                text = SshConnectionMode.PANEL_TERMINAL.label,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                    )
                }
            }

            if (!canExec) {
                Text(
                    text = if (server.isProbeSynced) {
                        "该探针协议不支持免密终端，需补全直连 SSH 密码/私钥"
                    } else {
                        "缺少直连 SSH 凭据，补全后方可用于托管"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.onDrumstickContainer,
                )
            }
        }

        if (!canExec) {
            FilledTonalButton(
                onClick = onCompleteCredentials,
                shape = PulseArchitecturalShapes.SmallChip,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "补全凭据",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun TgCloudEnvProbeCard(
    server: SshServerProfile,
    isProbing: Boolean,
    probe: TgCloudEnvProbeUiModel?,
    onProbeClick: () -> Unit,
    onSwitchConnectionMode: (SshConnectionMode) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isDualModeCapable = server.canDirectSsh && server.supportsPanelTerminalProtocol
    val execMode = server.resolvedRemoteExecutionMode

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pulseCard(shape = PulseArchitecturalShapes.EditorialCard)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "主机环境检测 · ${server.displayName}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "检测 Python 3.8+、systemd / cron 保活环境与可用内存（纯标准库，约占 20MB RAM）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FilledTonalButton(
                onClick = onProbeClick,
                enabled = !isProbing,
                shape = PulseArchitecturalShapes.SmallChip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                if (isProbing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "检测中…",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (probe != null) "重新检测" else "检测主机环境",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        if (probe != null) {
            if (!probe.probeError.isNullOrBlank()) {
                TgCloudErrorBanner(message = probe.probeError)
                if (isDualModeCapable) {
                    val alternateMode = if (execMode == SshConnectionMode.DIRECT_SSH) {
                        SshConnectionMode.PANEL_TERMINAL
                    } else {
                        SshConnectionMode.DIRECT_SSH
                    }
                    FilledTonalButton(
                        onClick = { onSwitchConnectionMode(alternateMode) },
                        enabled = !isProbing,
                        shape = PulseArchitecturalShapes.SmallChip,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "切换为「${alternateMode.label}」重试",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            } else {
                PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.6f))
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    TgCloudProbeRow(
                        label = "Python 3.8+",
                        value = when {
                            !probe.python3Available -> "未安装（必需）"
                            !probe.isPython38OrNewer -> "${probe.pythonVersion}（版本低于 3.8）"
                            probe.pythonVersion.isNotBlank() -> probe.pythonVersion
                            else -> "可用"
                        },
                        tone = if (probe.isPython38OrNewer) TgProbeTone.GOOD else TgProbeTone.ERROR,
                    )
                    TgCloudProbeRow(
                        label = "守护保活方式",
                        value = probe.resolvedKeepAliveDisplay,
                        tone = when {
                            probe.hasSystemd || probe.hasUserSystemd -> TgProbeTone.GOOD
                            probe.hasSupportedKeepAlive -> TgProbeTone.WARN
                            else -> TgProbeTone.ERROR
                        },
                    )
                    val memLabel = when {
                        probe.totalMemoryMb > 0 && probe.availableMemoryMb > 0 ->
                            "${probe.availableMemoryMb} MB 可用 / ${probe.totalMemoryMb} MB"
                        probe.totalMemoryMb > 0 ->
                            "${probe.totalMemoryMb} MB 总内存"
                        else -> "未读取"
                    }
                    TgCloudProbeRow(
                        label = "主机内存",
                        value = memLabel,
                        tone = when {
                            probe.availableMemoryMb in 1..63 -> TgProbeTone.WARN
                            probe.totalMemoryMb > 0 -> TgProbeTone.GOOD
                            else -> TgProbeTone.NEUTRAL
                        },
                    )
                    if (probe.isDaemonRunning || probe.installedScriptVersion != null) {
                        val verText = probe.installedScriptVersion?.let { "v$it" }.orEmpty()
                        TgCloudProbeRow(
                            label = "远端守护状态",
                            value = if (probe.isDaemonRunning) {
                                "运行中 ${verText}".trim()
                            } else {
                                "已安装未运行 ${verText}".trim()
                            },
                            tone = if (probe.isDaemonRunning) TgProbeTone.GOOD else TgProbeTone.NEUTRAL,
                        )
                    }
                }
            }
        }
    }
}

private enum class TgProbeTone { GOOD, WARN, ERROR, NEUTRAL }

@Composable
private fun TgCloudProbeRow(
    label: String,
    value: String,
    tone: TgProbeTone,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val (bg, fg) = when (tone) {
        TgProbeTone.GOOD -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        TgProbeTone.WARN -> ext.drumstickContainer to ext.onDrumstickContainer
        TgProbeTone.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        TgProbeTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        PulseAccentPill(
            text = value,
            containerColor = bg,
            contentColor = fg,
        )
    }
}

@Composable
private fun TgCloudTierAndModulesSection(
    state: TgCloudWizardUiState,
    onSelectPollingTier: (TgCloudPollingTier) -> Unit,
    onToggleSeekMailCloudOtp: (Boolean) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PulseSectionHeader(
            title = "2. 巡检档位、绑定账号与可选守望",
            subtitle = "所有启用的通知类型将在云端按所选节奏 7×24 直推",
            icon = Icons.Rounded.Bolt,
            accentColor = MaterialTheme.colorScheme.primary,
        )

        // Polling tier selector cards
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TgCloudPollingTier.entries.forEach { tier ->
                val selected = state.pollingTier == tier
                val tierTitle = when (tier) {
                    TgCloudPollingTier.FAST -> "极速档"
                    TgCloudPollingTier.STANDARD -> "标准档（推荐）"
                    TgCloudPollingTier.ECO -> "省流防封档"
                }
                val shape = PulseArchitecturalShapes.EditorialCard
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(
                            if (selected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.30f)
                            } else {
                                ext.cardSurface
                            },
                        )
                        .border(
                            width = if (selected) 1.25.dp else 0.85.dp,
                            color = if (selected) MaterialTheme.colorScheme.primary else ext.cardBorder,
                            shape = shape,
                        )
                        .clickable(role = Role.RadioButton) { onSelectPollingTier(tier) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = { onSelectPollingTier(tier) },
                        modifier = Modifier.size(20.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = tierTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = tier.subtitle,
                            style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Bound NodeSeek Account Summary
        BoundNodeSeekAccountCard(state = state)

        // Opt-in SeekMail 7x24 OTP Cloud Watch
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.EditorialCard)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(
                    width = 0.85.dp,
                    color = if (state.seekMailCloudOtpEnabled) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                    } else {
                        ext.cardBorder
                    },
                    shape = PulseArchitecturalShapes.EditorialCard,
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MarkEmailUnread,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Seek 邮箱 7×24 验证码云端守望",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "默认关闭；开启后将下发 seek.li API Key（0600 权限）至所选 VPS 监听邮件 OTP 验证码",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = state.seekMailCloudOtpEnabled,
                    onCheckedChange = onToggleSeekMailCloudOtp,
                )
            }

            if (state.seekMailCloudOtpEnabled && !state.isSeekMailApiKeyConfigured) {
                TgCloudWarningBanner(
                    message = "尚未配置 seek.li API Key！请先在「功能中心 → Seek 邮箱」中保存 API Key，否则云端验证码守望不会生效。",
                )
            }
        }
    }
}

@Composable
private fun BoundNodeSeekAccountCard(
    state: TgCloudWizardUiState,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val hasBound = state.boundAccountUid != null && state.boundAccountUid > 0L
    val hasSession = state.currentSessionUid != null && state.currentSessionUid > 0L

    val title: String
    val subtitle: String
    val badgeText: String
    val isWarning: Boolean

    when {
        state.useManualCookieOverride -> {
            title = "主站会话来源：手动 Cookie 覆盖"
            subtitle = "已关闭自动同步；将严格使用下方高级设置中的手动 Cookie 与 User-Agent。"
            badgeText = "手动覆盖"
            isWarning = false
        }

        hasBound -> {
            val name = state.boundAccountUsername.trim().ifBlank { "UID ${state.boundAccountUid}" }
            title = "云端绑定主站账号：@$name"
            subtitle = "UID ${state.boundAccountUid} · 手机端临时切换小号不会覆盖该账号的云端 Cookie。"
            badgeText = "已绑定"
            isWarning = false
        }

        hasSession -> {
            val name = state.currentSessionUsername.trim().ifBlank { "UID ${state.currentSessionUid}" }
            title = "部署后将自动绑定：@$name"
            subtitle = "UID ${state.currentSessionUid} · 自动同步该账号会话用于站内回复/私信与追更，切小号不串号。"
            badgeText = "当前账号"
            isWarning = false
        }

        else -> {
            title = "当前未登录 NodeSeek 主站账号"
            subtitle = "公开 RSS 关键词雷达、探针、资产到期与海外情报可正常运行；站内回复/私信与关注帖追更需登录后同步或填写手动 Cookie。"
            badgeText = "仅公开模块"
            isWarning = true
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.EditorialCard)
            .background(if (isWarning) ext.drumstickContainer else MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 0.85.dp,
                color = if (isWarning) ext.drumstickGoldEnd.copy(alpha = 0.45f) else ext.cardBorder,
                shape = PulseArchitecturalShapes.EditorialCard,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (isWarning) Icons.Rounded.WarningAmber else Icons.Rounded.Person,
            contentDescription = null,
            tint = if (isWarning) ext.onDrumstickContainer else MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isWarning) ext.onDrumstickContainer else MaterialTheme.colorScheme.onSurface,
                )
                PulseAccentPill(
                    text = badgeText,
                    containerColor = if (isWarning) {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    contentColor = if (isWarning) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    },
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (isWarning) ext.onDrumstickContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TgCloudAdvancedSessionSection(
    state: TgCloudWizardUiState,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    showManualCookie: Boolean,
    onToggleShowManualCookie: () -> Unit,
    onToggleInteractiveStatusCommand: (Boolean) -> Unit,
    onToggleManualCookieOverride: (Boolean) -> Unit,
    onManualCookieChange: (String) -> Unit,
    onPasteManualCookie: () -> Unit,
    onManualUserAgentChange: (String) -> Unit,
    onOutboundProxyChange: (String) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.CodeBlock)
                .clickable(role = Role.Button, onClick = onToggleExpanded)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(PulseArchitecturalShapes.SmallChip)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "3. 高级会话与指令设置",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "/status 交互自检、独立手动 Cookie 覆盖与云端出口代理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.hasAdvancedOptionsConfigured && !expanded) {
                PulseAccentPill(
                    text = "已配置",
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "收起高级设置" else "展开高级设置",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // /status interactive command toggle
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.EditorialCard)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(
                            width = 0.85.dp,
                            color = ext.cardBorder,
                            shape = PulseArchitecturalShapes.EditorialCard,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "在 TG 启用 /status 状态自检指令",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "在目标会话发送 /status 即可查询运行时长、各模块状态与 Cookie 健康度；若同 Bot Token 与其他脚本共享 getUpdates 触发 409 冲突，将自动退避为纯推送模式。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.interactiveStatusCommandEnabled,
                            onCheckedChange = onToggleInteractiveStatusCommand,
                        )
                    }

                    if (state.statusCommandConflictDisabled) {
                        TgCloudWarningBanner(
                            message = "上次运行时检测到连续 409 getUpdates 冲突，守护进程已自动切换为纯推送模式；如需重新启用 /status，请先停止占用同 Bot Token 的其他脚本再保存同步。",
                        )
                    }
                }

                // Manual Cookie override toggle + inputs
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.EditorialCard)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .border(
                            width = 0.85.dp,
                            color = if (state.useManualCookieOverride) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            } else {
                                ext.cardBorder
                            },
                            shape = PulseArchitecturalShapes.EditorialCard,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = "使用独立手动 Cookie 覆盖自动同步",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "关闭自动从手机同步主站会话，改用下方手动填入的 Cookie（经本机加密存储并仅以 0600 写入所选 VPS）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.useManualCookieOverride,
                            onCheckedChange = onToggleManualCookieOverride,
                        )
                    }

                    AnimatedVisibility(
                        visible = state.useManualCookieOverride,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            PulseTextField(
                                value = state.manualCookieInput,
                                onValueChange = onManualCookieChange,
                                label = "NodeSeek Cookie Header",
                                placeholder = "smac=...; session=...",
                                singleLine = true,
                                isError = state.useManualCookieOverride && state.manualCookieInput.trim().isEmpty(),
                                visualTransformation = if (showManualCookie) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                trailingIcon = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = onPasteManualCookie,
                                            modifier = Modifier.size(36.dp),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ContentPaste,
                                                contentDescription = "粘贴 Cookie",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                        IconButton(
                                            onClick = onToggleShowManualCookie,
                                            modifier = Modifier.size(36.dp),
                                        ) {
                                            Icon(
                                                imageVector = if (showManualCookie) {
                                                    Icons.Rounded.VisibilityOff
                                                } else {
                                                    Icons.Rounded.Visibility
                                                },
                                                contentDescription = if (showManualCookie) "隐藏 Cookie" else "显示 Cookie",
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )

                            PulseTextField(
                                value = state.manualUserAgentInput,
                                onValueChange = onManualUserAgentChange,
                                label = "自定义 User-Agent（可选）",
                                placeholder = "留空则复用设备默认 User-Agent",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                // Optional Outbound Proxy (HTTP / SOCKS5)
                val proxyTrimmed = state.outboundProxyInput.trim()
                val proxyInvalid = proxyTrimmed.isNotEmpty() && !isValidOutboundProxyUrl(proxyTrimmed)
                PulseTextField(
                    value = state.outboundProxyInput,
                    onValueChange = onOutboundProxyChange,
                    label = "云端出口代理 (HTTP / SOCKS5，可选)",
                    placeholder = "http://127.0.0.1:7890 或 socks5h://host:1080",
                    supportingText = if (proxyInvalid) {
                        "格式无效：需以 http://、https://、socks5:// 或 socks5h:// 开头并包含主机地址"
                    } else {
                        "留空则由 VPS 直连；若 VPS 机房 IP 触发站点验证，可在此指定住宅/家宽出口代理"
                    },
                    singleLine = true,
                    isError = proxyInvalid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TgCloudActionFooterSection(
    state: TgCloudWizardUiState,
    readiness: TgCloudDeployReadinessResult,
    onToggleCredentialUploadConsent: (Boolean) -> Unit,
    onSendRemoteTestPush: () -> Unit,
    onConfirmDeployOrSync: () -> Unit,
    onRequestMigrate: () -> Unit,
    onRequestUninstall: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val consentShape = PulseArchitecturalShapes.CodeBlock

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 0600 credential upload authorization checkbox
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(consentShape)
                .background(
                    if (state.hasCredentialUploadConsent) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.30f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                )
                .border(
                    width = 0.85.dp,
                    color = if (state.hasCredentialUploadConsent) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                    } else {
                        ext.cardBorder
                    },
                    shape = consentShape,
                )
                .clickable(role = Role.Checkbox) {
                    onToggleCredentialUploadConsent(!state.hasCredentialUploadConsent)
                }
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = state.hasCredentialUploadConsent,
                onCheckedChange = onToggleCredentialUploadConsent,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "0600 凭据写入授权",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = "我已知悉 Bot Token、绑定账号 Cookie 与探针只读配置将以 0600 权限写入所选 VPS (~/.anode/tg_monitor/config.json)，卸载时自动彻底清除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Cloud direct test push button
        FilledTonalButton(
            onClick = onSendRemoteTestPush,
            enabled = !state.isSendingRemoteTestPush &&
                !state.isBusy &&
                state.selectedServer?.canRemoteExecute == true &&
                state.isTelegramBotConfigured,
            shape = PulseArchitecturalShapes.MediumBadge,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.isSendingRemoteTestPush) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "正在从所选 VPS 执行云端直推测试…",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "云端直推测试",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (!state.remoteTestPushFeedback.isNullOrBlank()) {
            val isSuccess = state.remoteTestPushSuccess == true
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(
                        if (isSuccess) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                        } else {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (isSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = if (isSuccess) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    },
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = state.remoteTestPushFeedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isSuccess) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (TgCloudDeployWarning.TELEGRAM_CONFIG_UNSAVED in readiness.warnings) {
            TgCloudWarningBanner(
                message = TgCloudDeployWarning.TELEGRAM_CONFIG_UNSAVED.message,
            )
        }

        if (!state.operationError.isNullOrBlank()) {
            TgCloudErrorBanner(message = state.operationError)
        }

        // Blocking readiness message
        if (!readiness.isReady) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = readiness.primaryBlockingMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Primary deploy / sync button
        Button(
            onClick = onConfirmDeployOrSync,
            enabled = readiness.isReady && !state.isBusy,
            shape = PulseArchitecturalShapes.MediumBadge,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            if (state.isSubmittingDeploy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (state.isAlreadyHosted) "正在保存并热更云端配置…" else "正在部署 7×24 云端守护…",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.CloudUpload,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (state.isAlreadyHosted) {
                        "保存并同步配置"
                    } else {
                        "一键部署并启用 7×24 托管"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Lifecycle operations when already cloud-hosted
        if (state.isAlreadyHosted) {
            PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.6f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "云端主机运维",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FilledTonalButton(
                    onClick = onRequestMigrate,
                    enabled = !state.isBusy,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isMigrating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "正在热迁移至新 VPS…",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "热迁移至其他 VPS",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onRequestUninstall,
                    enabled = !state.isBusy,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isUninstalling) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "正在卸载并清除远端凭据…",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.DeleteForever,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (state.canForceLocalUnbind) {
                                "强制本地解绑（忽略远端不可达）"
                            } else {
                                "卸载云端守护并清除凭据"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TgCloudMigrateHostDialog(
    candidates: List<SshServerProfile>,
    isMigrating: Boolean,
    onDismiss: () -> Unit,
    onOpenLiteSsh: () -> Unit,
    onConfirmMigrate: (String) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val candidateIds = remember(candidates) { candidates.map { it.id } }
    var selectedTargetId by rememberSaveable(candidateIds) {
        mutableStateOf(candidates.firstOrNull()?.id)
    }
    val effectiveTargetId = selectedTargetId
        ?.takeIf { id -> candidates.any { it.id == id } }
        ?: candidates.firstOrNull()?.id

    PulseAlertDialog(
        onDismissRequest = onDismiss,
        title = "热迁移至其他 VPS",
        message = if (candidates.isEmpty()) {
            "轻量 SSH 保险库中暂无其他可用于托管的备用 VPS（直连 SSH 或哪吒 v1 / Komari 探针终端），请先前往轻量 SSH 添加或同步新主机。"
        } else {
            "将在目标主机部署新的 Telegram 云端守护并继承水位后，自动停止并擦除旧主机 ~/.anode/tg_monitor/ 下的凭据："
        },
        icon = Icons.Rounded.SwapHoriz,
        tone = PulseDialogTone.PRIMARY,
        confirmText = "确认热迁移",
        confirmEnabled = effectiveTargetId != null && candidates.isNotEmpty(),
        confirmLoading = isMigrating,
        onConfirm = if (candidates.isNotEmpty()) {
            { effectiveTargetId?.let(onConfirmMigrate) }
        } else {
            null
        },
        dismissText = "取消",
        extraActionText = if (candidates.isEmpty()) "前往轻量 SSH" else null,
        onExtraAction = if (candidates.isEmpty()) onOpenLiteSsh else null,
        content = if (candidates.isNotEmpty()) {
            {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    candidates.forEach { server ->
                        val selected = server.id == effectiveTargetId
                        val shape = PulseArchitecturalShapes.MediumBadge
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(
                                    if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                )
                                .border(
                                    width = if (selected) 1.2.dp else 0.8.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else ext.cardBorder,
                                    shape = shape,
                                )
                                .clickable(role = Role.RadioButton) { selectedTargetId = server.id }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = { selectedTargetId = server.id },
                                modifier = Modifier.size(18.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = server.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val candidateAddr = if (server.resolvedRemoteExecutionMode == SshConnectionMode.PANEL_TERMINAL) {
                                    val tag = if (server.canDirectSsh) "探针终端" else "探针终端免密"
                                    "${server.displayAddress} · $tag"
                                } else {
                                    server.displayAddress
                                }
                                Text(
                                    text = candidateAddr,
                                    style = MaterialTheme.typography.bodySmall.withTabularNumbers(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            null
        },
    )
}

@Composable
private fun TgCloudWarningBanner(
    message: String,
) {
    val ext = NodePulseThemeTokens.extendedColors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .background(ext.drumstickContainer)
            .border(
                width = 0.85.dp,
                color = ext.drumstickGoldEnd.copy(alpha = 0.45f),
                shape = PulseArchitecturalShapes.CodeBlock,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = ext.onDrumstickContainer,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = ext.onDrumstickContainer,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TgCloudErrorBanner(
    message: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.82f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
    }
}
