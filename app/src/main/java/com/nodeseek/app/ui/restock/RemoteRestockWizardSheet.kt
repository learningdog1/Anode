@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.restock

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Terminal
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
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.ui.graphics.Color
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
import com.nodeseek.app.ui.components.PulseAlertDialog
import com.nodeseek.app.ui.components.PulseConfirmDialog
import com.nodeseek.app.ui.components.PulseDialogTone
import com.nodeseek.app.ui.components.PulseTextField
import com.nodeseek.app.ui.components.formatRelativeTimeChinese
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.PulseSectionHeader
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.withTabularNumbers
import java.net.URI

const val DEFAULT_REMOTE_BARK_SERVER_URL: String = "https://api.day.app"
const val DEFAULT_REMOTE_TELEGRAM_API_BASE_URL: String = "https://api.telegram.org"

val REMOTE_FLARESOLVERR_TIMEOUT_SECONDS_OPTIONS: List<Int> = listOf(30, 60, 90)

/**
 * Cloudflare solver strategy used by the VPS cloud-hosted restock daemon.
 */
enum class RemoteFlareSolverrMode(val label: String) {
    LOOPBACK_LOCAL("本机回环 127.0.0.1:8191（推荐·零公网暴露）"),
    EXTERNAL_URL("外部 FlareSolverr 地址"),
    DISABLED("不启用"),
}

/**
 * Optional periodic alive heartbeat push cadence sent by the VPS restock daemon.
 */
enum class RemoteHeartbeatSchedule(val label: String) {
    OFF("关闭（默认）"),
    DAILY("每日存活日报"),
    WEEKLY("每周存活周报"),
}

/**
 * Snapshot of remote VPS environment probe checks displayed in Section 1 and Section 3.
 */
@Immutable
data class RemoteEnvProbeUiModel(
    val python3Available: Boolean = false,
    val python3Version: String = "",
    val keepAliveMethod: String = "",
    val systemdAvailable: Boolean = false,
    val cronAvailable: Boolean = false,
    val totalMemoryMb: Int = 0,
    val availableMemoryMb: Int = 0,
    val dockerAvailable: Boolean = false,
    val dockerVersion: String = "",
    val loopbackFlareSolverrRunning: Boolean = false,
    val probedAtEpochMillis: Long = 0L,
    val probeError: String? = null,
    val dockerInstalled: Boolean = dockerAvailable,
    val daemonRunning: Boolean? = null,
    val installedScriptVersion: Int? = null,
) {
    val isLowMemoryForFlareSolverr: Boolean
        get() = totalMemoryMb in 1..1023

    val isDockerDaemonStopped: Boolean
        get() = dockerInstalled && !dockerAvailable

    val hasSupportedKeepAlive: Boolean
        get() = systemdAvailable || cronAvailable || keepAliveMethod.isNotBlank()

    val resolvedKeepAliveDisplay: String
        get() = when {
            systemdAvailable -> "systemd（优先）"
            cronAvailable -> "cron（自动降级）"
            keepAliveMethod.isNotBlank() -> keepAliveMethod
            else -> "未检测到 systemd / cron"
        }
}

/**
 * Isolated per-host push credentials so low-trust / NAT VPS hosts never receive the user's
 * primary global Bot Token, Bark Device Key, or Webhook signing secret.
 */
@Immutable
data class RemotePushOverrideDraft(
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val telegramThreadId: String = "",
    val telegramApiBaseUrl: String = "",
    val barkEnabled: Boolean = false,
    val barkServerUrl: String = DEFAULT_REMOTE_BARK_SERVER_URL,
    val barkDeviceKey: String = "",
    val webhookEnabled: Boolean = false,
    val webhookUrl: String = "",
    val webhookSecretHeaderValue: String = "",
) {
    val hasValidTelegram: Boolean
        get() {
            if (!telegramEnabled) return false
            if (telegramBotToken.trim().isEmpty() || telegramChatId.trim().isEmpty()) return false
            val threadText = telegramThreadId.trim()
            if (threadText.isNotEmpty() && (threadText.toLongOrNull() ?: 0L) <= 0L) return false
            val apiBase = telegramApiBaseUrl.trim()
            if (apiBase.isNotEmpty() && !isValidHttpUrl(apiBase)) return false
            return true
        }

    val hasValidBark: Boolean
        get() = barkEnabled &&
            isValidHttpUrl(barkServerUrl) &&
            barkDeviceKey.trim().isNotEmpty()

    val hasValidWebhook: Boolean
        get() = webhookEnabled && isValidHttpUrl(webhookUrl)

    val hasAnyValidChannel: Boolean
        get() = hasValidTelegram || hasValidBark || hasValidWebhook

    val hasAnyEnabledToggle: Boolean
        get() = telegramEnabled || barkEnabled || webhookEnabled
}

/**
 * Complete, immutable UI state for [RemoteRestockWizardBottomSheet].
 */
@Immutable
data class RemoteRestockWizardUiState(
    val isAlreadyHosted: Boolean = false,
    val hostedServerId: String? = null,
    val availableServers: List<SshServerProfile> = emptyList(),
    val selectedServerId: String? = null,
    val isProbingServer: Boolean = false,
    val envProbe: RemoteEnvProbeUiModel? = null,
    val hasGlobalTelegram: Boolean = false,
    val hasGlobalBark: Boolean = false,
    val hasGlobalWebhook: Boolean = false,
    val globalPushSummaryText: String = "",
    val useIsolatedPushOverride: Boolean = false,
    val isolatedPushDraft: RemotePushOverrideDraft = RemotePushOverrideDraft(),
    val hasCredentialUploadConsent: Boolean = false,
    val isSendingRemoteTestPush: Boolean = false,
    val remoteTestPushFeedback: String? = null,
    val remoteTestPushSuccess: Boolean? = null,
    val flareSolverrMode: RemoteFlareSolverrMode = RemoteFlareSolverrMode.LOOPBACK_LOCAL,
    val externalFlareSolverrUrl: String = "",
    val flareSolverrTimeoutSeconds: Int = 60,
    val isDeployingFlareSolverr: Boolean = false,
    val flareSolverrDeployMessage: String? = null,
    val heartbeatSchedule: RemoteHeartbeatSchedule = RemoteHeartbeatSchedule.OFF,
    val isSubmittingDeploy: Boolean = false,
    val isMigrating: Boolean = false,
    val isUnbinding: Boolean = false,
    val operationError: String? = null,
    val flareSolverrDeploySuccess: Boolean? = null,
    val isLoopbackFlareSolverrVerified: Boolean = false,
    val canForceLocalUnbind: Boolean = false,
) {
    val selectedServer: SshServerProfile?
        get() = selectedServerId?.let { id -> availableServers.firstOrNull { it.id == id } }

    val hasAnyGlobalPushChannel: Boolean
        get() = hasGlobalTelegram || hasGlobalBark || hasGlobalWebhook

    val isSwitchingHost: Boolean
        get() = isAlreadyHosted &&
            !hostedServerId.isNullOrBlank() &&
            !selectedServerId.isNullOrBlank() &&
            selectedServerId != hostedServerId

    val isAnyBusyOperation: Boolean
        get() = isProbingServer ||
            isSendingRemoteTestPush ||
            isDeployingFlareSolverr ||
            isSubmittingDeploy ||
            isMigrating ||
            isUnbinding

    val isLoopbackFlareSolverrRunningEffective: Boolean
        get() = (envProbe?.takeIf { it.probeError.isNullOrBlank() }?.loopbackFlareSolverrRunning == true) ||
            isLoopbackFlareSolverrVerified
}

/**
 * Blocking validation issue preventing VPS daemon deployment or hot-update.
 */
enum class RemoteDeployBlockingIssue(val message: String) {
    MISSING_SSH_HOST("请先选择一台可用于云端托管的 VPS（支持直连 SSH 或哪吒 v1 / Komari 探针终端）"),
    SELECTED_HOST_MISSING_CREDENTIALS("所选主机不支持探针免密终端且缺少直连 SSH 密码/密钥，请先前往轻量 SSH 补全"),
    PYTHON3_MISSING("远端主机未检测到 Python 3，请先安装 python3 后重试"),
    NO_KEEP_ALIVE_BACKEND("远端主机未检测到 systemd 或 cron 保活环境"),
    MISSING_PUSH_CHANNEL("请至少配置一个可用推送通道（全局 TG Bot / Bark / Webhook，或独立凭据覆盖）"),
    INVALID_OVERRIDE_TELEGRAM("独立 Telegram 覆盖需填写有效的 Bot Token、Chat ID 及可选正整数 Thread ID / 反代地址"),
    INVALID_OVERRIDE_BARK("独立 Bark 覆盖需填写有效的服务地址与 Device Key"),
    INVALID_OVERRIDE_WEBHOOK("独立 Webhook 覆盖需填写有效的 http:// 或 https:// Webhook URL"),
    MISSING_CREDENTIAL_CONSENT("请先勾选同意将推送凭据以 0600 权限写入所选 VPS (~/.anode/restock/config.json)"),
    INVALID_EXTERNAL_FLARESOLVERR_URL("请填写有效的外部 FlareSolverr 服务地址（http:// 或 https://）"),
}

/**
 * Non-blocking advisory warning surfaced during VPS cloud-hosting setup.
 */
enum class RemoteDeployWarning(val message: String) {
    LOW_RAM_FLARESOLVERR(
        "当前小鸡内存低于 1GB，启动 Chromium 解盾可能触发 OOM，建议换 ≥1GB 内存主机或使用外部地址",
    ),
    DOCKER_NOT_INSTALLED_FOR_LOOPBACK(
        "当前主机未安装 Docker，无法一键部署回环 FlareSolverr，可手动安装或改用外部地址",
    ),
    LOOPBACK_FLARESOLVERR_NOT_RUNNING(
        "本机回环 127.0.0.1:8191 尚未运行，建议先一键 Docker 部署后再启用 CF 解盾",
    ),
    ENV_NOT_PROBED_YET(
        "尚未执行环境预检，建议先检测目标主机的 Python 3、保活方式与内存",
    ),
}

/**
 * Result of [validateRemoteDeployReadiness].
 */
@Immutable
data class RemoteDeployReadinessResult(
    val isReady: Boolean,
    val blockingIssues: List<RemoteDeployBlockingIssue> = emptyList(),
    val warnings: List<RemoteDeployWarning> = emptyList(),
) {
    val primaryBlockingMessage: String?
        get() = blockingIssues.firstOrNull()?.message

    val hasLowRamFlareSolverrWarning: Boolean
        get() = RemoteDeployWarning.LOW_RAM_FLARESOLVERR in warnings
}

/**
 * Pure validation function evaluating whether [state] satisfies all prerequisites to deploy or
 * hot-update the VPS restock monitor daemon, and identifying non-blocking warnings (such as
 * `< 1GB` RAM when local loopback FlareSolverr is selected).
 */
fun validateRemoteDeployReadiness(
    state: RemoteRestockWizardUiState,
): RemoteDeployReadinessResult {
    val blocking = mutableListOf<RemoteDeployBlockingIssue>()
    val warnings = mutableListOf<RemoteDeployWarning>()

    // 1. Selected VPS host & remote execution readiness (Direct SSH or Nezha v1 / Komari panel terminal)
    val selectedServer = state.selectedServer
    if (selectedServer == null) {
        blocking += RemoteDeployBlockingIssue.MISSING_SSH_HOST
    } else if (!selectedServer.canRemoteExecute) {
        blocking += RemoteDeployBlockingIssue.SELECTED_HOST_MISSING_CREDENTIALS
    }

    // 2. Environment probe diagnostics (blocking only when a completed probe proves missing runtime)
    val probe = state.envProbe
    if (probe == null) {
        warnings += RemoteDeployWarning.ENV_NOT_PROBED_YET
    } else if (probe.probeError.isNullOrBlank()) {
        if (!probe.python3Available) {
            blocking += RemoteDeployBlockingIssue.PYTHON3_MISSING
        }
        if (!probe.hasSupportedKeepAlive) {
            blocking += RemoteDeployBlockingIssue.NO_KEEP_ALIVE_BACKEND
        }
    }

    // 3. Push notification channel readiness (either global or isolated override)
    if (state.useIsolatedPushOverride) {
        val draft = state.isolatedPushDraft
        var hasOverrideConfigError = false
        if (draft.telegramEnabled && !draft.hasValidTelegram) {
            blocking += RemoteDeployBlockingIssue.INVALID_OVERRIDE_TELEGRAM
            hasOverrideConfigError = true
        }
        if (draft.barkEnabled && !draft.hasValidBark) {
            blocking += RemoteDeployBlockingIssue.INVALID_OVERRIDE_BARK
            hasOverrideConfigError = true
        }
        if (draft.webhookEnabled && !draft.hasValidWebhook) {
            blocking += RemoteDeployBlockingIssue.INVALID_OVERRIDE_WEBHOOK
            hasOverrideConfigError = true
        }
        if (!draft.hasAnyValidChannel && !hasOverrideConfigError) {
            blocking += RemoteDeployBlockingIssue.MISSING_PUSH_CHANNEL
        }
    } else if (!state.hasAnyGlobalPushChannel) {
        blocking += RemoteDeployBlockingIssue.MISSING_PUSH_CHANNEL
    }

    // 4. Mandatory 0600 credential upload consent
    if (!state.hasCredentialUploadConsent) {
        blocking += RemoteDeployBlockingIssue.MISSING_CREDENTIAL_CONSENT
    }

    // 5. FlareSolverr validation & low-RAM OOM advisory
    when (state.flareSolverrMode) {
        RemoteFlareSolverrMode.LOOPBACK_LOCAL -> {
            if (probe != null && probe.probeError.isNullOrBlank()) {
                if (probe.isLowMemoryForFlareSolverr) {
                    warnings += RemoteDeployWarning.LOW_RAM_FLARESOLVERR
                }
                if (!state.isLoopbackFlareSolverrRunningEffective) {
                    if (!probe.dockerAvailable) {
                        warnings += RemoteDeployWarning.DOCKER_NOT_INSTALLED_FOR_LOOPBACK
                    } else {
                        warnings += RemoteDeployWarning.LOOPBACK_FLARESOLVERR_NOT_RUNNING
                    }
                }
            }
        }

        RemoteFlareSolverrMode.EXTERNAL_URL -> {
            if (!isValidHttpUrl(state.externalFlareSolverrUrl)) {
                blocking += RemoteDeployBlockingIssue.INVALID_EXTERNAL_FLARESOLVERR_URL
            }
        }

        RemoteFlareSolverrMode.DISABLED -> Unit
    }

    return RemoteDeployReadinessResult(
        isReady = blocking.isEmpty(),
        blockingIssues = blocking,
        warnings = warnings,
    )
}

/**
 * Comprehensive 4-section Material 3 Expressive [ModalBottomSheet] for deploying, configuring,
 * migrating, or unbinding Anode's VPS cloud-hosted restock monitor daemon.
 */
@Composable
fun RemoteRestockWizardBottomSheet(
    state: RemoteRestockWizardUiState,
    onDismiss: () -> Unit,
    onSelectServer: (String) -> Unit,
    onProbeSelectedServer: () -> Unit,
    onOpenLiteSshVault: (serverIdToEdit: String?) -> Unit,
    onOpenNotificationCenter: () -> Unit,
    onToggleIsolatedPushOverride: (Boolean) -> Unit,
    onIsolatedPushDraftChange: (RemotePushOverrideDraft) -> Unit,
    onToggleCredentialUploadConsent: (Boolean) -> Unit,
    onSendRemoteTestPush: () -> Unit,
    onSelectFlareSolverrMode: (RemoteFlareSolverrMode) -> Unit,
    onExternalFlareSolverrUrlChange: (String) -> Unit,
    onSelectFlareSolverrTimeoutSeconds: (Int) -> Unit,
    onDeployLoopbackFlareSolverr: () -> Unit,
    onSelectHeartbeatSchedule: (RemoteHeartbeatSchedule) -> Unit,
    onConfirmDeployOrUpdate: () -> Unit,
    onMigrateToServer: (targetServerId: String) -> Unit,
    onUnbindAndWipeRemote: () -> Unit,
    modifier: Modifier = Modifier,
    onSwitchServerConnectionMode: (serverId: String, mode: SshConnectionMode) -> Unit = { _, _ -> },
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val ext = NodePulseThemeTokens.extendedColors
    val readiness = remember(state) { validateRemoteDeployReadiness(state) }

    var showMigrateDialog by rememberSaveable { mutableStateOf(false) }
    var showUnbindConfirmDialog by rememberSaveable { mutableStateOf(false) }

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
            // ── Sheet Header ──
            WizardSheetHeader(
                isAlreadyHosted = state.isAlreadyHosted,
                onDismiss = onDismiss,
            )

            WizardWarningBanner(
                message = "实验性功能（Beta）：7×24 VPS 云端托管与 FlareSolverr 解盾仍在持续完善中。受站点反爬策略与 VPS 内存/网络环境影响，可能出现漏报、误判或解盾超时；建议使用非核心小鸡托管并按需开启下方独立推送凭据隔离，请勿作为唯一抢购依据。",
            )

            if (!state.operationError.isNullOrBlank()) {
                WizardErrorBanner(message = state.operationError)
            }

            // ── Section 1: VPS Host Selection & Remote Environment Probe ──
            HostSelectionAndProbeSection(
                state = state,
                onSelectServer = onSelectServer,
                onProbeSelectedServer = onProbeSelectedServer,
                onOpenLiteSshVault = onOpenLiteSshVault,
                onSwitchServerConnectionMode = onSwitchServerConnectionMode,
            )

            PulseGradientDivider()

            // ── Section 2: Push Channels & Isolated Credential Override ──
            PushChannelAndIsolationSection(
                state = state,
                onOpenNotificationCenter = onOpenNotificationCenter,
                onToggleIsolatedPushOverride = onToggleIsolatedPushOverride,
                onIsolatedPushDraftChange = onIsolatedPushDraftChange,
                onToggleCredentialUploadConsent = onToggleCredentialUploadConsent,
                onSendRemoteTestPush = onSendRemoteTestPush,
            )

            PulseGradientDivider()

            // ── Section 3: Cloudflare FlareSolverr Bypass ──
            FlareSolverrSection(
                state = state,
                onSelectMode = onSelectFlareSolverrMode,
                onExternalUrlChange = onExternalFlareSolverrUrlChange,
                onSelectTimeoutSeconds = onSelectFlareSolverrTimeoutSeconds,
                onDeployLoopback = onDeployLoopbackFlareSolverr,
            )

            PulseGradientDivider()

            // ── Section 4: Alive Heartbeat, Primary CTA & Cloud Operations ──
            HeartbeatAndOperationsSection(
                state = state,
                readiness = readiness,
                onSelectHeartbeatSchedule = onSelectHeartbeatSchedule,
                onConfirmDeployOrUpdate = onConfirmDeployOrUpdate,
                onRequestMigrate = { showMigrateDialog = true },
                onRequestUnbind = { showUnbindConfirmDialog = true },
            )
        }
    }

    if (showMigrateDialog) {
        MigrateHostPickerDialog(
            candidates = migrationCandidates,
            isMigrating = state.isMigrating,
            onDismiss = { showMigrateDialog = false },
            onOpenLiteSshVault = {
                showMigrateDialog = false
                onOpenLiteSshVault(null)
            },
            onConfirmMigrate = { targetServerId ->
                showMigrateDialog = false
                onMigrateToServer(targetServerId)
            },
        )
    }

    if (showUnbindConfirmDialog) {
        val isForceLocal = state.canForceLocalUnbind
        PulseConfirmDialog(
            onDismissRequest = { showUnbindConfirmDialog = false },
            title = if (isForceLocal) "强制解除本机云端托管" else "解绑并彻底擦除远端文件",
            message = if (isForceLocal) {
                "上次远端擦除失败。若原 VPS 已销毁或失联，继续操作将直接解除本机托管绑定并恢复本机 WorkManager 巡检（无法自动清理远端残留文件）。确定继续吗？"
            } else {
                "将立即停止所选 VPS 上的守护进程、卸载 systemd/cron 保活项，并彻底擦除 ~/.anode/restock/ 下的监控脚本与 0600 推送凭据，同时自动恢复本机 WorkManager 巡检。确定继续吗？"
            },
            confirmText = if (isForceLocal) "确认强制解绑" else "确认解绑并擦除",
            tone = PulseDialogTone.DESTRUCTIVE,
            icon = Icons.Rounded.DeleteForever,
            confirmEnabled = !state.isAnyBusyOperation,
            onConfirm = {
                showUnbindConfirmDialog = false
                onUnbindAndWipeRemote()
            },
        )
    }
}

@Composable
private fun WizardSheetHeader(
    isAlreadyHosted: Boolean,
    onDismiss: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (isAlreadyHosted) "管理 VPS 云端托管" else "一键托管到我的 VPS",
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                PulseAccentPill(
                    text = "Beta",
                    containerColor = ext.drumstickContainer,
                    contentColor = ext.onDrumstickContainer,
                )
            }
            Text(
                text = "7×24 秒级蹲守 · systemd/cron 自动保活 · 0600 凭据隔离",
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
private fun HostSelectionAndProbeSection(
    state: RemoteRestockWizardUiState,
    onSelectServer: (String) -> Unit,
    onProbeSelectedServer: () -> Unit,
    onOpenLiteSshVault: (String?) -> Unit,
    onSwitchServerConnectionMode: (String, SshConnectionMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PulseSectionHeader(
            title = "1. 选择托管 VPS 与环境预检",
            subtitle = "支持直连 SSH 与哪吒 v1 / Komari 探针终端免密，按需检测 Python 3、保活与内存",
            icon = Icons.Rounded.Dns,
            accentColor = MaterialTheme.colorScheme.primary,
            trailing = if (state.availableServers.isNotEmpty()) {
                {
                    TextButton(
                        onClick = { onOpenLiteSshVault(null) },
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
            EmptySshVaultCard(onOpenLiteSshVault = { onOpenLiteSshVault(null) })
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.availableServers.forEach { server ->
                    VpsHostSelectionRow(
                        server = server,
                        isSelected = server.id == state.selectedServerId,
                        isCurrentHosted = state.isAlreadyHosted && server.id == state.hostedServerId,
                        isSwitchingDisabled = state.isAnyBusyOperation,
                        onSelect = { onSelectServer(server.id) },
                        onCompleteCredentials = { onOpenLiteSshVault(server.id) },
                        onSwitchConnectionMode = { mode ->
                            onSwitchServerConnectionMode(server.id, mode)
                        },
                    )
                }
            }
        }

        val selected = state.selectedServer
        if (selected != null && selected.canRemoteExecute) {
            RemoteEnvironmentProbeCard(
                server = selected,
                isProbing = state.isProbingServer,
                isActionDisabled = state.isAnyBusyOperation,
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
private fun EmptySshVaultCard(
    onOpenLiteSshVault: () -> Unit,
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
            text = "轻量 SSH 保险库暂无可用小鸡",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "请先在轻量 SSH 保险库中添加配置了密码或私钥的 Linux VPS，或同步哪吒 v1 / Komari 探针主机，再回来一键托管。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FilledTonalButton(
            onClick = onOpenLiteSshVault,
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
                text = "前往轻量 SSH 添加小鸡",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun VpsHostSelectionRow(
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
    val borderColor = when {
        isSelected && canExec -> MaterialTheme.colorScheme.primary
        else -> ext.cardBorder
    }
    val containerColor = when {
        isSelected && canExec -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        !canExec -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> ext.cardSurface
    }

    Column(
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
                if (canExec && !isSwitchingDisabled) {
                    Modifier.clickable(role = Role.RadioButton, onClick = onSelect)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (canExec) {
                RadioButton(
                    selected = isSelected,
                    enabled = !isSwitchingDisabled,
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                        modifier = Modifier.weight(1f, fill = false),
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
                            "该探针协议（如哪吒 v0）不支持免密终端，需补全直连 SSH 密码/密钥"
                        } else {
                            "缺少直连 SSH 凭据，补全后方可用于托管"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ext.onDrumstickContainer,
                    )
                }
            }
        }

        if (!canExec) {
            FilledTonalButton(
                onClick = onCompleteCredentials,
                enabled = !isSwitchingDisabled,
                shape = PulseArchitecturalShapes.SmallChip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "前往补全 SSH 密码 / 私钥",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RemoteEnvironmentProbeCard(
    server: SshServerProfile,
    isProbing: Boolean,
    isActionDisabled: Boolean,
    probe: RemoteEnvProbeUiModel?,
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
                    text = "远端环境预检 · ${server.displayName}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val probeSubtitle = if (probe != null && probe.probedAtEpochMillis > 0L) {
                    "上次预检：${formatRelativeTimeChinese(probe.probedAtEpochMillis.toString())}"
                } else {
                    "检测 Python 3、systemd/cron 保活、内存、Docker 与本机 8191 端口"
                }
                Text(
                    text = probeSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FilledTonalButton(
                onClick = onProbeClick,
                enabled = !isActionDisabled,
                shape = PulseArchitecturalShapes.SmallChip,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                if (isProbing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "预检中…",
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
                        text = if (probe != null) "重新预检" else "环境预检",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        if (probe != null) {
            if (!probe.probeError.isNullOrBlank()) {
                WizardErrorBanner(message = probe.probeError)
                if (isDualModeCapable) {
                    val alternateMode = if (execMode == SshConnectionMode.DIRECT_SSH) {
                        SshConnectionMode.PANEL_TERMINAL
                    } else {
                        SshConnectionMode.DIRECT_SSH
                    }
                    FilledTonalButton(
                        onClick = { onSwitchConnectionMode(alternateMode) },
                        enabled = !isActionDisabled,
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
                            text = "切换为「${alternateMode.label}」并重新预检",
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
                    ProbeStatusRow(
                        label = "Python 3",
                        value = if (probe.python3Available) {
                            probe.python3Version.trim().ifBlank { "可用" }
                        } else {
                            "未安装（必需）"
                        },
                        status = if (probe.python3Available) ProbeRowTone.GOOD else ProbeRowTone.ERROR,
                    )
                    ProbeStatusRow(
                        label = "保活方式",
                        value = probe.resolvedKeepAliveDisplay,
                        status = when {
                            probe.systemdAvailable -> ProbeRowTone.GOOD
                            probe.cronAvailable || probe.keepAliveMethod.isNotBlank() -> ProbeRowTone.WARN
                            else -> ProbeRowTone.ERROR
                        },
                    )
                    val memoryText = when {
                        probe.totalMemoryMb > 0 && probe.availableMemoryMb > 0 ->
                            "${probe.availableMemoryMb} MB 可用 / ${probe.totalMemoryMb} MB 总计"
                        probe.totalMemoryMb > 0 ->
                            "${probe.totalMemoryMb} MB 总内存"
                        else -> "未读取"
                    }
                    ProbeStatusRow(
                        label = "可用内存",
                        value = memoryText,
                        status = when {
                            probe.isLowMemoryForFlareSolverr -> ProbeRowTone.WARN
                            probe.totalMemoryMb >= 1024 -> ProbeRowTone.GOOD
                            else -> ProbeRowTone.NEUTRAL
                        },
                    )
                    val dockerValue = when {
                        probe.dockerAvailable -> probe.dockerVersion.trim().ifBlank { "已安装可用" }
                        probe.isDockerDaemonStopped -> probe.dockerVersion.trim().ifBlank { "守护进程未启动" }
                        else -> "未安装"
                    }
                    val dockerTone = when {
                        probe.dockerAvailable -> ProbeRowTone.GOOD
                        probe.isDockerDaemonStopped -> ProbeRowTone.WARN
                        else -> ProbeRowTone.NEUTRAL
                    }
                    ProbeStatusRow(
                        label = "Docker 状态",
                        value = dockerValue,
                        status = dockerTone,
                    )
                    ProbeStatusRow(
                        label = "本机 127.0.0.1:8191 FlareSolverr",
                        value = if (probe.loopbackFlareSolverrRunning) "运行中" else "未运行",
                        status = if (probe.loopbackFlareSolverrRunning) ProbeRowTone.GOOD else ProbeRowTone.NEUTRAL,
                    )
                    if (probe.daemonRunning != null || probe.installedScriptVersion != null) {
                        val verSuffix = probe.installedScriptVersion?.let { " · v$it" }.orEmpty()
                        val (daemonText, daemonTone) = when {
                            probe.daemonRunning == true -> ("运行中$verSuffix") to ProbeRowTone.GOOD
                            probe.installedScriptVersion != null -> ("已安装未运行$verSuffix") to ProbeRowTone.WARN
                            else -> "未部署" to ProbeRowTone.NEUTRAL
                        }
                        ProbeStatusRow(
                            label = "云端补货守护进程",
                            value = daemonText,
                            status = daemonTone,
                        )
                    }
                }
            }
        }
    }
}

private enum class ProbeRowTone {
    GOOD,
    WARN,
    ERROR,
    NEUTRAL,
}

@Composable
private fun ProbeStatusRow(
    label: String,
    value: String,
    status: ProbeRowTone,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val containerColor: Color
    val contentColor: Color
    when (status) {
        ProbeRowTone.GOOD -> {
            containerColor = MaterialTheme.colorScheme.primaryContainer
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        }
        ProbeRowTone.WARN -> {
            containerColor = ext.drumstickContainer
            contentColor = ext.onDrumstickContainer
        }
        ProbeRowTone.ERROR -> {
            containerColor = MaterialTheme.colorScheme.errorContainer
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        }
        ProbeRowTone.NEUTRAL -> {
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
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
            containerColor = containerColor,
            contentColor = contentColor,
        )
    }
}

@Composable
private fun PushChannelAndIsolationSection(
    state: RemoteRestockWizardUiState,
    onOpenNotificationCenter: () -> Unit,
    onToggleIsolatedPushOverride: (Boolean) -> Unit,
    onIsolatedPushDraftChange: (RemotePushOverrideDraft) -> Unit,
    onToggleCredentialUploadConsent: (Boolean) -> Unit,
    onSendRemoteTestPush: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    // Non-saveable so revealed tokens automatically re-mask after config changes
    var showTelegramToken by remember { mutableStateOf(false) }
    var showBarkKey by remember { mutableStateOf(false) }
    var showWebhookSecret by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PulseSectionHeader(
            title = "2. 抢购推送通道与「灵车小鸡」凭据隔离",
            subtitle = "补货瞬间由 VPS 主动推送至 Telegram / Bark / Webhook",
            icon = Icons.Rounded.NotificationsActive,
            accentColor = MaterialTheme.colorScheme.primary,
        )

        // Global push channels summary card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pulseCard(shape = PulseArchitecturalShapes.EditorialCard)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "当前全局推送配置",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (state.hasAnyGlobalPushChannel) {
                    TextButton(
                        onClick = onOpenNotificationCenter,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "通知中心",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GlobalChannelStatusPill(label = "Telegram Bot", enabled = state.hasGlobalTelegram)
                GlobalChannelStatusPill(label = "Bark", enabled = state.hasGlobalBark)
                GlobalChannelStatusPill(label = "Webhook", enabled = state.hasGlobalWebhook)
            }

            val resolvedSummary = state.globalPushSummaryText.trim().ifBlank {
                if (state.hasAnyGlobalPushChannel) {
                    "默认将复用以上已启用的全局推送通道。"
                } else {
                    "尚未启用任何全局推送通道，云端发现补货时将无法触达手机。"
                }
            }
            Text(
                text = resolvedSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!state.hasAnyGlobalPushChannel) {
                FilledTonalButton(
                    onClick = onOpenNotificationCenter,
                    shape = PulseArchitecturalShapes.SmallChip,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "去通知中心配置 TG Bot / Bark",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Toggle for isolated per-host credentials ("灵车小鸡" isolation)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.EditorialCard)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(
                    width = 0.85.dp,
                    color = if (state.useIsolatedPushOverride) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                    } else {
                        ext.cardBorder
                    },
                    shape = PulseArchitecturalShapes.EditorialCard,
                )
                .toggleable(
                    value = state.useIsolatedPushOverride,
                    role = Role.Switch,
                    onValueChange = onToggleIsolatedPushOverride,
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "启用独立推送凭据覆盖（防便宜 NAT / 灵车小鸡宿主机偷窥主 Bot）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "开启后仅下发下方专用凭据，主通知中心的 Bot Token 与密钥不会上传到该 VPS",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = state.useIsolatedPushOverride,
                onCheckedChange = null,
            )
        }

        // Expandable isolated credential editors
        AnimatedVisibility(
            visible = state.useIsolatedPushOverride,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            val draft = state.isolatedPushDraft
            val telegramThreadError = draft.telegramThreadId.trim().let {
                it.isNotEmpty() && (it.toLongOrNull() ?: 0L) <= 0L
            }
            val telegramApiBaseError = draft.telegramApiBaseUrl.trim().let {
                it.isNotEmpty() && !isValidHttpUrl(it)
            }
            val barkServerError = draft.barkEnabled && !isValidHttpUrl(draft.barkServerUrl)
            val webhookUrlError = draft.webhookEnabled &&
                draft.webhookUrl.isNotBlank() &&
                !isValidHttpUrl(draft.webhookUrl)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pulseCard(
                        shape = PulseArchitecturalShapes.EditorialCard,
                        accentColor = MaterialTheme.colorScheme.primary,
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Isolated Telegram editor
                IsolatedChannelToggleRow(
                    title = "独立 Telegram Bot",
                    subtitle = "建议使用单独申请的小号 Bot 专用于本台 VPS",
                    checked = draft.telegramEnabled,
                    onCheckedChange = {
                        onIsolatedPushDraftChange(draft.copy(telegramEnabled = it))
                    },
                )
                if (draft.telegramEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PulseTextField(
                            value = draft.telegramBotToken,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(telegramBotToken = it))
                            },
                            label = "Bot Token",
                            placeholder = "123456789:ABC-DEF...",
                            singleLine = true,
                            isError = draft.telegramBotToken.trim().isEmpty(),
                            supportingText = if (draft.telegramBotToken.trim().isEmpty()) {
                                "必填：从 @BotFather 获取的专用 Bot Token"
                            } else {
                                null
                            },
                            visualTransformation = if (showTelegramToken) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showTelegramToken = !showTelegramToken },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = if (showTelegramToken) {
                                            Icons.Rounded.VisibilityOff
                                        } else {
                                            Icons.Rounded.Visibility
                                        },
                                        contentDescription = if (showTelegramToken) "隐藏 Token" else "显示 Token",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PulseTextField(
                            value = draft.telegramChatId,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(telegramChatId = it))
                            },
                            label = "Chat ID",
                            placeholder = "例如：123456789 或 -1001234567890",
                            singleLine = true,
                            isError = draft.telegramChatId.trim().isEmpty(),
                            supportingText = if (draft.telegramChatId.trim().isEmpty()) {
                                "必填：目标会话或频道 Chat ID"
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PulseTextField(
                            value = draft.telegramThreadId,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(telegramThreadId = it))
                            },
                            label = "Thread ID（可选）",
                            placeholder = "超级群组话题 ID，留空则发至主会话",
                            singleLine = true,
                            isError = telegramThreadError,
                            supportingText = if (telegramThreadError) {
                                "Thread ID 需为正整数，或留空发送至主会话"
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PulseTextField(
                            value = draft.telegramApiBaseUrl,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(telegramApiBaseUrl = it))
                            },
                            label = "API 反代地址（可选）",
                            placeholder = DEFAULT_REMOTE_TELEGRAM_API_BASE_URL,
                            singleLine = true,
                            isError = telegramApiBaseError,
                            supportingText = if (telegramApiBaseError) {
                                "反代地址需为有效的 http:// 或 https:// 网址"
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.55f))

                // Isolated Bark editor
                IsolatedChannelToggleRow(
                    title = "独立 Bark 推送",
                    subtitle = "推送到独立 Bark 服务器或专用 Device Key",
                    checked = draft.barkEnabled,
                    onCheckedChange = {
                        onIsolatedPushDraftChange(draft.copy(barkEnabled = it))
                    },
                )
                if (draft.barkEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PulseTextField(
                            value = draft.barkServerUrl,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(barkServerUrl = it))
                            },
                            label = "服务地址",
                            placeholder = DEFAULT_REMOTE_BARK_SERVER_URL,
                            singleLine = true,
                            isError = barkServerError,
                            supportingText = if (barkServerError) {
                                "请输入有效的 http:// 或 https:// Bark 服务地址"
                            } else {
                                null
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PulseTextField(
                            value = draft.barkDeviceKey,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(barkDeviceKey = it))
                            },
                            label = "Device Key",
                            placeholder = "Bark 设备推送 Key",
                            singleLine = true,
                            isError = draft.barkDeviceKey.trim().isEmpty(),
                            supportingText = if (draft.barkDeviceKey.trim().isEmpty()) {
                                "必填：Bark App 中显示的设备推送 Key"
                            } else {
                                null
                            },
                            visualTransformation = if (showBarkKey) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showBarkKey = !showBarkKey },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = if (showBarkKey) {
                                            Icons.Rounded.VisibilityOff
                                        } else {
                                            Icons.Rounded.Visibility
                                        },
                                        contentDescription = if (showBarkKey) "隐藏 Key" else "显示 Key",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.55f))

                // Isolated Webhook editor
                IsolatedChannelToggleRow(
                    title = "独立 Webhook 推送",
                    subtitle = "自定义 JSON POST 回调与签名 Header",
                    checked = draft.webhookEnabled,
                    onCheckedChange = {
                        onIsolatedPushDraftChange(draft.copy(webhookEnabled = it))
                    },
                )
                if (draft.webhookEnabled) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PulseTextField(
                            value = draft.webhookUrl,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(webhookUrl = it))
                            },
                            label = "Webhook URL",
                            placeholder = "https://your-webhook.example.com/restock",
                            singleLine = true,
                            isError = draft.webhookUrl.trim().isEmpty() || webhookUrlError,
                            supportingText = when {
                                draft.webhookUrl.trim().isEmpty() -> "必填：接收补货 JSON POST 的回调地址"
                                webhookUrlError -> "请输入有效的 http:// 或 https:// Webhook 地址"
                                else -> null
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PulseTextField(
                            value = draft.webhookSecretHeaderValue,
                            onValueChange = {
                                onIsolatedPushDraftChange(draft.copy(webhookSecretHeaderValue = it))
                            },
                            label = "签名 Header 值（X-Anode-Secret，可选）",
                            placeholder = "Bearer xxx 或自定义签名 Token",
                            supportingText = "填写后将在请求头 X-Anode-Secret 中自动附带",
                            singleLine = true,
                            visualTransformation = if (showWebhookSecret) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            trailingIcon = {
                                IconButton(
                                    onClick = { showWebhookSecret = !showWebhookSecret },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = if (showWebhookSecret) {
                                            Icons.Rounded.VisibilityOff
                                        } else {
                                            Icons.Rounded.Visibility
                                        },
                                        contentDescription = if (showWebhookSecret) "隐藏签名" else "显示签名",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        // First-time 0600 credential upload authorization checkbox
        val consentShape = PulseArchitecturalShapes.CodeBlock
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
                        text = "凭据写入安全授权",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = "我已知悉推送凭据将以 0600 权限写入所选 VPS (~/.anode/restock/config.json)，解绑时自动擦除",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Remote test push action
        FilledTonalButton(
            onClick = onSendRemoteTestPush,
            enabled = !state.isAnyBusyOperation && state.selectedServer?.canRemoteExecute == true,
            shape = PulseArchitecturalShapes.MediumBadge,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (state.isSendingRemoteTestPush) {
                CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "正在从远端 VPS 发送测试推送…",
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
                    text = "发送远端测试推送",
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
    }
}

@Composable
private fun GlobalChannelStatusPill(
    label: String,
    enabled: Boolean,
) {
    PulseAccentPill(
        text = if (enabled) "$label · 已启用" else "$label · 未配置",
        icon = if (enabled) Icons.Rounded.CheckCircle else null,
        containerColor = if (enabled) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (enabled) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    )
}

@Composable
private fun IsolatedChannelToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.SmallChip)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun FlareSolverrSection(
    state: RemoteRestockWizardUiState,
    onSelectMode: (RemoteFlareSolverrMode) -> Unit,
    onExternalUrlChange: (String) -> Unit,
    onSelectTimeoutSeconds: (Int) -> Unit,
    onDeployLoopback: () -> Unit,
) {
    val probe = state.envProbe

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PulseSectionHeader(
            title = "3. Cloudflare 盾突破（FlareSolverr）",
            subtitle = "商家下单页开启 CF 人机验证时由解盾引擎自动过盾",
            icon = Icons.Rounded.Shield,
            accentColor = MaterialTheme.colorScheme.primary,
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RemoteFlareSolverrMode.entries.forEach { mode ->
                val selected = state.flareSolverrMode == mode
                FilterChip(
                    selected = selected,
                    onClick = { onSelectMode(mode) },
                    leadingIcon = if (selected) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    } else {
                        null
                    },
                    label = {
                        Text(
                            text = mode.label,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }

        when (state.flareSolverrMode) {
            RemoteFlareSolverrMode.LOOPBACK_LOCAL -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pulseCard(shape = PulseArchitecturalShapes.EditorialCard)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "容器仅监听 127.0.0.1:8191，不向公网暴露解盾端口，安全零攻击面。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (probe != null && probe.probeError.isNullOrBlank() && probe.isLowMemoryForFlareSolverr) {
                        WizardWarningBanner(
                            message = "当前小鸡内存低于 1GB，启动 Chromium 解盾可能触发 OOM，建议换 ≥1GB 内存主机或使用外部地址",
                        )
                    }

                    if (state.isLoopbackFlareSolverrRunningEffective) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(PulseArchitecturalShapes.CodeBlock)
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "已检测到本机 127.0.0.1:8191 FlareSolverr 正在运行",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }

                        if (probe == null || probe.dockerAvailable) {
                            OutlinedButton(
                                onClick = onDeployLoopback,
                                enabled = !state.isAnyBusyOperation &&
                                    state.selectedServer?.canRemoteExecute == true,
                                shape = PulseArchitecturalShapes.MediumBadge,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (state.isDeployingFlareSolverr) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(15.dp),
                                        strokeWidth = 2.dp,
                                        color = LocalContentColor.current,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "正在更新并重建回环 FlareSolverr…",
                                        style = MaterialTheme.typography.labelLarge,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "拉取最新镜像并重建 FlareSolverr 容器",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    } else {
                        val dockerStopped = probe != null &&
                            probe.probeError.isNullOrBlank() &&
                            probe.isDockerDaemonStopped
                        val dockerMissing = probe != null &&
                            probe.probeError.isNullOrBlank() &&
                            !probe.dockerInstalled

                        if (dockerStopped || dockerMissing) {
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
                                    imageVector = Icons.Rounded.Memory,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = if (dockerStopped) {
                                        "目标主机已安装 Docker，但守护进程未启动或当前账号无权限访问 docker.sock，请先启动 Docker 或切换至「外部 FlareSolverr 地址」。"
                                    } else {
                                        "目标主机尚未安装 Docker，请先安装 Docker 或切换至「外部 FlareSolverr 地址」。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        FilledTonalButton(
                            onClick = onDeployLoopback,
                            enabled = !state.isAnyBusyOperation &&
                                state.selectedServer?.canRemoteExecute == true &&
                                !dockerMissing &&
                                !dockerStopped,
                            shape = PulseArchitecturalShapes.MediumBadge,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (state.isDeployingFlareSolverr) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = LocalContentColor.current,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "正在拉取并启动回环 FlareSolverr…",
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Shield,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "一键 Docker 部署回环 FlareSolverr",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    if (!state.flareSolverrDeployMessage.isNullOrBlank()) {
                        when (state.flareSolverrDeploySuccess) {
                            false -> WizardErrorBanner(message = state.flareSolverrDeployMessage)
                            true -> Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(PulseArchitecturalShapes.CodeBlock)
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = state.flareSolverrDeployMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            null -> Text(
                                text = state.flareSolverrDeployMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    FlareSolverrTimeoutChipRow(
                        selectedTimeoutSeconds = state.flareSolverrTimeoutSeconds,
                        onSelectTimeoutSeconds = onSelectTimeoutSeconds,
                    )
                }
            }

            RemoteFlareSolverrMode.EXTERNAL_URL -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pulseCard(shape = PulseArchitecturalShapes.EditorialCard)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val externalUrlInvalid = state.externalFlareSolverrUrl.isNotBlank() &&
                        !isValidHttpUrl(state.externalFlareSolverrUrl)
                    PulseTextField(
                        value = state.externalFlareSolverrUrl,
                        onValueChange = onExternalUrlChange,
                        label = "外部 FlareSolverr 地址",
                        placeholder = "http://192.168.1.10:8191",
                        supportingText = if (externalUrlInvalid) {
                            "请输入有效的 http:// 或 https:// 服务地址（例如 http://192.168.1.10:8191）"
                        } else {
                            "支持自建 NAS 或高配 VPS 的 FlareSolverr 实例，需能被当前托管 VPS 访问"
                        },
                        singleLine = true,
                        isError = externalUrlInvalid,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlareSolverrTimeoutChipRow(
                        selectedTimeoutSeconds = state.flareSolverrTimeoutSeconds,
                        onSelectTimeoutSeconds = onSelectTimeoutSeconds,
                    )
                }
            }

            RemoteFlareSolverrMode.DISABLED -> {
                Text(
                    text = "已关闭 CF 自动解盾；仅直连抓取常规 WHMCS / HostBill / SolusVM 商家页面，占用极低内存。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun FlareSolverrTimeoutChipRow(
    selectedTimeoutSeconds: Int,
    onSelectTimeoutSeconds: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "解盾超时预算（${selectedTimeoutSeconds} 秒）",
            style = MaterialTheme.typography.labelLarge.withTabularNumbers(),
            color = MaterialTheme.colorScheme.onSurface,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            REMOTE_FLARESOLVERR_TIMEOUT_SECONDS_OPTIONS.forEach { seconds ->
                FilterChip(
                    selected = selectedTimeoutSeconds == seconds,
                    onClick = { onSelectTimeoutSeconds(seconds) },
                    label = {
                        Text(
                            text = "${seconds}s",
                            style = MaterialTheme.typography.labelLarge.withTabularNumbers(),
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun HeartbeatAndOperationsSection(
    state: RemoteRestockWizardUiState,
    readiness: RemoteDeployReadinessResult,
    onSelectHeartbeatSchedule: (RemoteHeartbeatSchedule) -> Unit,
    onConfirmDeployOrUpdate: () -> Unit,
    onRequestMigrate: () -> Unit,
    onRequestUnbind: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isBusy = state.isAnyBusyOperation

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PulseSectionHeader(
            title = "4. 存活心跳与托管运维",
            subtitle = "按需发送守护进程存活报告，并执行部署、热迁移或彻底解绑",
            icon = Icons.Rounded.MonitorHeart,
            accentColor = MaterialTheme.colorScheme.primary,
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "可选存活心跳推送",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RemoteHeartbeatSchedule.entries.forEach { schedule ->
                    val selected = state.heartbeatSchedule == schedule
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectHeartbeatSchedule(schedule) },
                        leadingIcon = if (selected) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        } else {
                            null
                        },
                        label = {
                            Text(
                                text = schedule.label,
                                maxLines = 1,
                                softWrap = false,
                            )
                        },
                    )
                }
            }
        }

        // Surface deploy/migrate/unbind error directly above Section 4 CTAs so it is never off-screen
        if (!state.operationError.isNullOrBlank()) {
            WizardErrorBanner(message = state.operationError)
        }

        if (!readiness.isReady) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                readiness.blockingIssues.forEach { issue ->
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(15.dp),
                        )
                        Text(
                            text = issue.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        } else if (readiness.warnings.isNotEmpty()) {
            val combinedWarnings = readiness.warnings.joinToString("\n") { "• ${it.message}" }
            WizardWarningBanner(message = combinedWarnings)
        }

        if (state.isSwitchingHost) {
            WizardWarningBanner(
                message = "已选择新主机「${state.selectedServer?.displayName ?: "目标 VPS"}」：点击下方按钮将执行无损热迁移，验证新主机在线后自动清理旧主机上的守护脚本与 0600 凭据。",
            )
        }

        // Primary CTA button
        Button(
            onClick = onConfirmDeployOrUpdate,
            enabled = readiness.isReady && !isBusy,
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
                    color = LocalContentColor.current,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = when {
                        state.isSwitchingHost -> "正在迁移并切换到新 VPS…"
                        state.isAlreadyHosted -> "正在保存并热更远端配置…"
                        else -> "正在部署云端守护进程…"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Icon(
                    imageVector = if (state.isSwitchingHost) Icons.Rounded.SwapHoriz else Icons.Rounded.Bolt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = when {
                        state.isSwitchingHost -> "迁移并切换到「${state.selectedServer?.displayName ?: "新 VPS"}」"
                        state.isAlreadyHosted -> "保存并热更远端配置"
                        else -> "一键部署并开启云端 24h 托管"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Management operations available once already cloud-hosted
        if (state.isAlreadyHosted) {
            PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.6f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "托管生命周期操作",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                FilledTonalButton(
                    onClick = onRequestMigrate,
                    enabled = !isBusy,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isMigrating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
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
                            text = "一键热迁移到另一台 VPS",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onRequestUnbind,
                    enabled = !isBusy,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isUnbinding) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (state.canForceLocalUnbind) {
                                "正在强制解除本机托管…"
                            } else {
                                "正在解绑并擦除远端文件…"
                            },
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
                                "强制仅解除本机托管（跳过远端擦除）"
                            } else {
                                "解绑并彻底擦除远端文件"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MigrateHostPickerDialog(
    candidates: List<SshServerProfile>,
    isMigrating: Boolean,
    onDismiss: () -> Unit,
    onOpenLiteSshVault: () -> Unit,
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
        title = "一键热迁移到另一台 VPS",
        message = if (candidates.isEmpty()) {
            "轻量 SSH 保险库中暂无其他可用于托管的备用 VPS（直连 SSH 或哪吒 v1 / Komari 探针终端），请先添加或同步一台新主机。"
        } else {
            "将在目标主机上部署新守护进程并验证心跳后，自动停止并擦除旧主机上的监控脚本与 0600 凭据："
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
        onExtraAction = if (candidates.isEmpty()) onOpenLiteSshVault else null,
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
                                .clickable(role = Role.RadioButton) {
                                    selectedTargetId = server.id
                                }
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
private fun WizardWarningBanner(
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
private fun WizardErrorBanner(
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

private fun isValidHttpUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    return !uri.host.isNullOrBlank()
}
