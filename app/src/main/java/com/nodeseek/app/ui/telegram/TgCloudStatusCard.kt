@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.telegram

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.ssh.SshServerProfile
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.ui.components.formatRelativeTimeChinese
import com.nodeseek.app.ui.theme.NodePulseTheme
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.PulseThemeMode
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.pulseHeroCard
import com.nodeseek.app.ui.theme.withTabularNumbers

/**
 * Compact status summary for the independent Restock Cloud Hosting daemon shown as a cross-link
 * inside [TgCloudStatusCard] whenever `RESTOCK_AVAILABLE` notifications are selected.
 */
@Immutable
data class RestockCloudCrossLinkUiModel(
    val visible: Boolean = false,
    val isCloudHosted: Boolean = false,
    val isOfflineFallback: Boolean = false,
    val statusText: String = "",
    val badgeText: String = "",
)

/**
 * Decoupled, immutable presentation model for [TgCloudStatusCard].
 */
@Immutable
data class TgCloudStatusCardUiModel(
    val healthState: TgCloudHealthState = TgCloudHealthState.UNCONFIGURED,
    val serverAlias: String = "",
    val serverHostHint: String = "",
    val keepAliveLabel: String = "",
    val pollingTier: TgCloudPollingTier = TgCloudPollingTier.STANDARD,
    val boundAccountLabel: String = "",
    val useManualCookieOverride: Boolean = false,
    val interactiveStatusCommandEnabled: Boolean = true,
    val statusCommandConflictDisabled: Boolean = false,
    val lastSyncedEpochMillis: Long = 0L,
    val lastHeartbeatEpochMillis: Long = 0L,
    val degradedSummary: String = "",
    val degradedModuleLabels: List<String> = emptyList(),
    val healthyModuleCount: Int = 0,
    val errorSummary: String? = null,
    val isTelegramBotConfigured: Boolean = false,
    val isSyncingNow: Boolean = false,
    val isCheckingHealthNow: Boolean = false,
    val restockCrossLink: RestockCloudCrossLinkUiModel = RestockCloudCrossLinkUiModel(),
) {
    val resolvedServerDisplayName: String
        get() = serverAlias.trim().ifBlank {
            serverHostHint.trim().ifBlank { "云端 VPS" }
        }

    val pollingTierShortLabel: String
        get() = formatPollingTierShortLabel(pollingTier)
}

fun formatPollingTierShortLabel(tier: TgCloudPollingTier): String = when (tier) {
    TgCloudPollingTier.FAST -> "极速档"
    TgCloudPollingTier.STANDARD -> "标准档"
    TgCloudPollingTier.ECO -> "省流档"
}

/**
 * Pure mapper converting [TgCloudCoordinatorState], vaulted SSH profiles, and independent
 * Restock Cloud Hosting settings into [TgCloudStatusCardUiModel].
 */
fun buildTgCloudStatusCardUiModel(
    cloudState: TgCloudCoordinatorState,
    servers: List<SshServerProfile>,
    restockCloudSettings: CloudRestockHostSettings,
    isRestockTypeSelected: Boolean,
    isTelegramBotConfigured: Boolean,
): TgCloudStatusCardUiModel {
    val settings = cloudState.settings
    val matchedServer = settings.hostedServerId?.let { id ->
        servers.firstOrNull { it.id == id }
    }
    val resolvedAlias = settings.hostedServerAlias.trim().ifBlank {
        matchedServer?.displayName.orEmpty()
    }
    val resolvedHostHint = matchedServer?.displayAddress.orEmpty()
    val resolvedKeepAlive = settings.keepAliveModeLabel.trim().ifBlank {
        cloudState.lastPulledSnapshot?.keepAliveModeLabel?.trim().orEmpty()
    }.ifBlank {
        cloudState.lastEnvProbe?.keepAliveModeLabel?.trim().orEmpty()
    }

    val effectiveHealthState = resolveEffectiveTgCloudHealthState(cloudState)

    val boundAccountLabel = when {
        settings.useManualCookieOverride -> "手动 Cookie 覆写"
        settings.boundAccountUsername.isNotBlank() -> "@${settings.boundAccountUsername.removePrefix("@")}"
        settings.boundAccountUid != null && settings.boundAccountUid > 0L -> "UID ${settings.boundAccountUid}"
        else -> ""
    }

    val degradedSnapshots = cloudState.moduleSnapshots.values.filter { it.status.isDegraded }
    val healthyCount = cloudState.moduleSnapshots.values.count { it.status == TgCloudModuleStatus.HEALTHY }
    val degradedSummary = buildDegradedModuleSummary(
        degradedSnapshots = degradedSnapshots,
        fallbackError = settings.lastErrorSummary,
    )
    val degradedLabels = degradedSnapshots.map { snapshot ->
        val reason = when (snapshot.status) {
            TgCloudModuleStatus.PAUSED_AUTH_EXPIRED -> "Cookie 过期"
            TgCloudModuleStatus.PAUSED_CF_CHALLENGE -> "触发验证"
            TgCloudModuleStatus.ERROR_BACKOFF -> "异常退避"
            TgCloudModuleStatus.HEALTHY,
            TgCloudModuleStatus.DISABLED,
            -> snapshot.status.displayName
        }
        "${snapshot.moduleId.shortDisplayLabel()} · $reason"
    }

    val restockCrossLink = buildRestockCrossLinkUiModel(
        restockCloud = restockCloudSettings,
        servers = servers,
        visible = isRestockTypeSelected,
    )

    return TgCloudStatusCardUiModel(
        healthState = effectiveHealthState,
        serverAlias = resolvedAlias,
        serverHostHint = resolvedHostHint,
        keepAliveLabel = resolvedKeepAlive,
        pollingTier = settings.pollingTier,
        boundAccountLabel = boundAccountLabel,
        useManualCookieOverride = settings.useManualCookieOverride,
        interactiveStatusCommandEnabled = settings.interactiveStatusCommandEnabled,
        statusCommandConflictDisabled = settings.statusCommandConflictDisabled ||
            cloudState.lastPulledSnapshot?.statusCommandConflictDisabled == true,
        lastSyncedEpochMillis = settings.lastSyncedEpochMillis,
        lastHeartbeatEpochMillis = maxOf(
            settings.lastHeartbeatEpochMillis,
            cloudState.lastPulledSnapshot?.lastHeartbeatEpochMillis ?: 0L,
        ),
        degradedSummary = degradedSummary,
        degradedModuleLabels = degradedLabels,
        healthyModuleCount = healthyCount,
        errorSummary = settings.lastErrorSummary,
        isTelegramBotConfigured = isTelegramBotConfigured,
        isSyncingNow = cloudState.isSyncing,
        isCheckingHealthNow = cloudState.isCheckingHealth,
        restockCrossLink = restockCrossLink,
    )
}

internal fun resolveEffectiveTgCloudHealthState(
    cloudState: TgCloudCoordinatorState,
): TgCloudHealthState {
    val settings = cloudState.settings
    return when {
        cloudState.isDeploying || cloudState.isMigrating || settings.healthState == TgCloudHealthState.DEPLOYING ->
            TgCloudHealthState.DEPLOYING

        !settings.enabled || settings.hostedServerId.isNullOrBlank() ->
            TgCloudHealthState.UNCONFIGURED

        settings.healthState == TgCloudHealthState.OFFLINE_FALLBACK ->
            TgCloudHealthState.OFFLINE_FALLBACK

        settings.healthState == TgCloudHealthState.PARTIAL_DEGRADED || cloudState.hasDegradedModule ->
            TgCloudHealthState.PARTIAL_DEGRADED

        settings.healthState == TgCloudHealthState.HEALTHY ->
            TgCloudHealthState.HEALTHY

        else -> TgCloudHealthState.UNCONFIGURED
    }
}

private fun buildDegradedModuleSummary(
    degradedSnapshots: List<TgCloudModuleRuntimeSnapshot>,
    fallbackError: String?,
): String {
    if (degradedSnapshots.isEmpty()) {
        return fallbackError?.takeIf { it.isNotBlank() }
            ?: "部分主站会话模块已自动暂停并回退本机兜底，公开 RSS 雷达与探针仍正常运行。"
    }
    val hasAuthExpired = degradedSnapshots.any { it.status == TgCloudModuleStatus.PAUSED_AUTH_EXPIRED }
    val hasCfChallenge = degradedSnapshots.any { it.status == TgCloudModuleStatus.PAUSED_CF_CHALLENGE }
    val names = degradedSnapshots.joinToString("、") { it.moduleId.shortDisplayLabel() }
    return when {
        hasAuthExpired && hasCfChallenge ->
            "主站 Cookie 已过期且 VPS 机房 IP 触发站点验证（$names 已暂停）；公开 RSS 雷达与探针仍正常运行。"

        hasAuthExpired ->
            "主站 Cookie 已过期（$names 已暂停并切回本机兜底）；请点击「同步续期」刷新会话，公开 RSS 雷达与探针仍正常运行。"

        hasCfChallenge ->
            "VPS 机房 IP 触发站点安全验证（$names 已暂停）；公开 RSS 雷达与探针仍正常运行，可在高级配置中添加出口代理或等待恢复。"

        else ->
            "$names 暂处于异常退避状态；其余模块保持 7×24 云端运行。"
    }
}

private fun TgCloudModuleId.shortDisplayLabel(): String = when (this) {
    TgCloudModuleId.INBOX -> "站内回复/私信"
    TgCloudModuleId.RADAR_KEYWORD -> "关键词雷达"
    TgCloudModuleId.RADAR_TRACKED -> "关注帖追更"
    TgCloudModuleId.FLEET_PROBE -> "探针监控"
    TgCloudModuleId.ASSET_RENEWAL -> "续费与证书"
    TgCloudModuleId.OVERSEAS_PROMO -> "海外促销"
    TgCloudModuleId.COMMUNITY_ACTIVITY -> "社区活动"
    TgCloudModuleId.SEEK_MAIL_OTP -> "Seek 验证码"
}

private fun buildRestockCrossLinkUiModel(
    restockCloud: CloudRestockHostSettings,
    servers: List<SshServerProfile>,
    visible: Boolean,
): RestockCloudCrossLinkUiModel {
    if (!visible) return RestockCloudCrossLinkUiModel(visible = false)
    val hosted = restockCloud.enabled && !restockCloud.hostedServerId.isNullOrBlank()
    val alias = restockCloud.hostedServerAliasSnapshot.trim().ifBlank {
        restockCloud.hostedServerId?.let { id ->
            servers.firstOrNull { it.id == id }?.displayName
        }.orEmpty()
    }.ifBlank { "独立 VPS" }

    return when {
        !hosted -> RestockCloudCrossLinkUiModel(
            visible = true,
            isCloudHosted = false,
            isOfflineFallback = false,
            statusText = "VPS 补货监控采用独立托管通道，当前运行于本机巡检",
            badgeText = "本机补货",
        )

        restockCloud.healthState == CloudHostHealthState.OFFLINE_FALLBACK -> RestockCloudCrossLinkUiModel(
            visible = true,
            isCloudHosted = true,
            isOfflineFallback = true,
            statusText = "独立补货云端（$alias）当前失联，已回退本机兜底",
            badgeText = "补货云端离线",
        )

        restockCloud.healthState == CloudHostHealthState.DEPLOYING -> RestockCloudCrossLinkUiModel(
            visible = true,
            isCloudHosted = true,
            isOfflineFallback = false,
            statusText = "独立补货云端守护正在部署至 $alias",
            badgeText = "补货部署中",
        )

        else -> RestockCloudCrossLinkUiModel(
            visible = true,
            isCloudHosted = true,
            isOfflineFallback = false,
            statusText = "独立补货云端守护运行中 · $alias（与本守护互不冲突）",
            badgeText = "独立补货云端",
        )
    }
}

/**
 * Status card placed directly below `TelegramStatusHeroCard` in `TelegramBotSettingsScreen`.
 * Surfaces all 5 [TgCloudHealthState] lifecycles plus the independent Restock Cloud Hosting cross-link.
 */
@Composable
fun TgCloudStatusCard(
    model: TgCloudStatusCardUiModel,
    onOpenWizard: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (model.healthState) {
        TgCloudHealthState.UNCONFIGURED -> TgCloudUnconfiguredCard(
            model = model,
            onOpenWizard = onOpenWizard,
            onOpenRestockMonitor = onOpenRestockMonitor,
            modifier = modifier,
        )

        TgCloudHealthState.DEPLOYING -> TgCloudDeployingCard(
            model = model,
            onOpenWizard = onOpenWizard,
            onOpenRestockMonitor = onOpenRestockMonitor,
            modifier = modifier,
        )

        TgCloudHealthState.HEALTHY -> TgCloudHealthyCard(
            model = model,
            onOpenWizard = onOpenWizard,
            onSyncNow = onSyncNow,
            onCheckHealth = onCheckHealth,
            onOpenRestockMonitor = onOpenRestockMonitor,
            modifier = modifier,
        )

        TgCloudHealthState.PARTIAL_DEGRADED -> TgCloudPartialDegradedCard(
            model = model,
            onOpenWizard = onOpenWizard,
            onSyncNow = onSyncNow,
            onCheckHealth = onCheckHealth,
            onOpenRestockMonitor = onOpenRestockMonitor,
            modifier = modifier,
        )

        TgCloudHealthState.OFFLINE_FALLBACK -> TgCloudOfflineFallbackCard(
            model = model,
            onCheckHealth = onCheckHealth,
            onSwitchHost = onOpenWizard,
            onOpenRestockMonitor = onOpenRestockMonitor,
            modifier = modifier,
        )
    }
}

@Composable
private fun TgCloudUnconfiguredCard(
    model: TgCloudStatusCardUiModel,
    onOpenWizard: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = NodePulseThemeTokens.isDark
    val secondary = MaterialTheme.colorScheme.secondary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
                elevation = PulseElevation.Card,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TgCloudLeadingIconBox(
                icon = Icons.Rounded.Smartphone,
                accentColor = secondary,
                isDark = isDark,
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
                        text = "本机后台轮询模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PulseAccentPill(
                        text = "未开启云端托管",
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "手机端后台轮询在划掉 App 或触发系统省电冻结后会被暂停；将轻量守护部署到你的常用 VPS 后，即可实现 7×24 独立直推 Telegram。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PulseAccentPill(
                text = "无需 App 在线 · 关机照推 TG",
                icon = Icons.Rounded.Bolt,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            PulseAccentPill(
                text = "支持 /status 远程自检",
                icon = Icons.Rounded.Terminal,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!model.isTelegramBotConfigured) {
                PulseAccentPill(
                    text = "请先在下方连接 Bot",
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }

        FilledTonalButton(
            onClick = onOpenWizard,
            modifier = Modifier.fillMaxWidth(),
            shape = PulseArchitecturalShapes.MediumBadge,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudUpload,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "一键部署 7×24 云端守护到我的 VPS",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (model.restockCrossLink.visible) {
            RestockCrossLinkFooter(
                crossLink = model.restockCrossLink,
                onOpenRestockMonitor = onOpenRestockMonitor,
            )
        }
    }
}

@Composable
private fun TgCloudDeployingCard(
    model: TgCloudStatusCardUiModel,
    onOpenWizard: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val isDark = NodePulseThemeTokens.isDark

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
                accentColor = primary,
                elevation = PulseElevation.Card,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(primary.copy(alpha = if (isDark) 0.22f else 0.12f))
                    .border(
                        width = 0.85.dp,
                        color = primary.copy(alpha = if (isDark) 0.38f else 0.24f),
                        shape = RoundedCornerShape(12.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.2.dp,
                    color = primary,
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
                        text = "正在部署 7×24 云端守护",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    PulseAccentPill(
                        text = "部署中",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                val hostLabel = buildTgCloudHostSubtitle(model)
                Text(
                    text = if (hostLabel.isNotBlank()) {
                        "目标主机：$hostLabel · 正在下发 0600 配置并注册 systemd/cron 保活…"
                    } else {
                        "正在写入 0600 凭据配置、安装轻量 Python 守护进程并验证心跳…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onOpenWizard,
                shape = PulseArchitecturalShapes.SmallChip,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    text = "查看",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (model.restockCrossLink.visible) {
            RestockCrossLinkFooter(
                crossLink = model.restockCrossLink,
                onOpenRestockMonitor = onOpenRestockMonitor,
            )
        }
    }
}

@Composable
private fun TgCloudHealthyCard(
    model: TgCloudStatusCardUiModel,
    onOpenWizard: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isDark = NodePulseThemeTokens.isDark
    val primary = MaterialTheme.colorScheme.primary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseHeroCard(
                accentColor = primary,
                shape = PulseArchitecturalShapes.ElevatedTile,
                elevation = PulseElevation.CardElevated,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TgCloudLeadingIconBox(
                icon = Icons.Rounded.CloudDone,
                accentColor = primary,
                isDark = isDark,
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
                        text = "VPS 7×24 云端守护",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PulseAccentPill(
                        text = "运行正常",
                        icon = Icons.Rounded.CheckCircle,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                val subtitle = buildTgCloudHostSubtitle(model)
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Telemetry badges: VPS alias, systemd/cron keep-alive, polling tier, bound NodeSeek account
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PulseAccentPill(
                text = model.resolvedServerDisplayName,
                icon = Icons.Rounded.Dns,
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            if (model.keepAliveLabel.isNotBlank()) {
                TgCloudTelemetryBadge(
                    text = model.keepAliveLabel,
                    icon = Icons.Rounded.Memory,
                )
            }
            TgCloudTelemetryBadge(
                text = model.pollingTierShortLabel,
                icon = Icons.Rounded.Bolt,
            )
            if (model.boundAccountLabel.isNotBlank()) {
                TgCloudTelemetryBadge(
                    text = model.boundAccountLabel,
                    icon = if (model.useManualCookieOverride) Icons.Rounded.VpnKey else Icons.Rounded.Person,
                )
            }
        }

        // /status Telegram interactive command hint or 409 conflict notice
        TgCloudStatusCommandHintRow(
            interactiveEnabled = model.interactiveStatusCommandEnabled,
            conflictDisabled = model.statusCommandConflictDisabled,
        )

        // Timestamps
        TgCloudTimestampsRow(
            lastHeartbeatEpochMillis = model.lastHeartbeatEpochMillis,
            lastSyncedEpochMillis = model.lastSyncedEpochMillis,
        )

        PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.65f))

        // Quick actions: 立即同步 / 健康检查 / 托管配置
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onSyncNow,
                enabled = !model.isSyncingNow && !model.isCheckingHealthNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (model.isSyncingNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "同步中…",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "立即同步",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = onCheckHealth,
                enabled = !model.isCheckingHealthNow && !model.isSyncingNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, ext.cardBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (model.isCheckingHealthNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "检查中…",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.MonitorHeart,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "健康检查",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = onOpenWizard,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, ext.cardBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "托管配置",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (model.restockCrossLink.visible) {
            RestockCrossLinkFooter(
                crossLink = model.restockCrossLink,
                onOpenRestockMonitor = onOpenRestockMonitor,
            )
        }
    }
}

@Composable
private fun TgCloudPartialDegradedCard(
    model: TgCloudStatusCardUiModel,
    onOpenWizard: () -> Unit,
    onSyncNow: () -> Unit,
    onCheckHealth: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isDark = NodePulseThemeTokens.isDark
    val warningAccent = ext.drumstickGoldEnd

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
                borderColor = warningAccent.copy(alpha = if (isDark) 0.55f else 0.45f),
                borderWidth = 1.dp,
                accentColor = warningAccent,
                elevation = PulseElevation.CardElevated,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TgCloudLeadingIconBox(
                icon = Icons.Rounded.WarningAmber,
                accentColor = warningAccent,
                isDark = isDark,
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
                        text = "云端守护部分模块暂停",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PulseAccentPill(
                        text = "部分降级",
                        containerColor = ext.drumstickContainer,
                        contentColor = ext.onDrumstickContainer,
                    )
                }
                val subtitle = buildTgCloudHostSubtitle(model)
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Degraded explanation box
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.CodeBlock)
                .background(ext.drumstickContainer)
                .border(
                    width = 0.85.dp,
                    color = warningAccent.copy(alpha = 0.42f),
                    shape = PulseArchitecturalShapes.CodeBlock,
                )
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = ext.onDrumstickContainer,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(16.dp),
            )
            Text(
                text = model.degradedSummary,
                style = MaterialTheme.typography.bodySmall,
                color = ext.onDrumstickContainer,
                modifier = Modifier.weight(1f),
            )
        }

        // Degraded module chips & healthy telemetry
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            model.degradedModuleLabels.forEach { label ->
                PulseAccentPill(
                    text = label,
                    containerColor = ext.drumstickContainer,
                    contentColor = ext.onDrumstickContainer,
                )
            }
            if (model.healthyModuleCount > 0) {
                PulseAccentPill(
                    text = "其余 ${model.healthyModuleCount} 个模块正常运行",
                    icon = Icons.Rounded.CheckCircle,
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            if (model.boundAccountLabel.isNotBlank()) {
                TgCloudTelemetryBadge(
                    text = model.boundAccountLabel,
                    icon = if (model.useManualCookieOverride) Icons.Rounded.VpnKey else Icons.Rounded.Person,
                )
            }
        }

        TgCloudTimestampsRow(
            lastHeartbeatEpochMillis = model.lastHeartbeatEpochMillis,
            lastSyncedEpochMillis = model.lastSyncedEpochMillis,
        )

        PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.6f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onSyncNow,
                enabled = !model.isSyncingNow && !model.isCheckingHealthNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (model.isSyncingNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "续期同步中…",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "同步续期",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = onOpenWizard,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, warningAccent.copy(alpha = 0.55f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "高级配置",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            OutlinedButton(
                onClick = onCheckHealth,
                enabled = !model.isCheckingHealthNow && !model.isSyncingNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, ext.cardBorder),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
            ) {
                if (model.isCheckingHealthNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "重新体检",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        if (model.restockCrossLink.visible) {
            RestockCrossLinkFooter(
                crossLink = model.restockCrossLink,
                onOpenRestockMonitor = onOpenRestockMonitor,
            )
        }
    }
}

@Composable
private fun TgCloudOfflineFallbackCard(
    model: TgCloudStatusCardUiModel,
    onCheckHealth: () -> Unit,
    onSwitchHost: () -> Unit,
    onOpenRestockMonitor: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = NodePulseThemeTokens.isDark
    val errorColor = MaterialTheme.colorScheme.error

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
                borderColor = errorColor.copy(alpha = if (isDark) 0.55f else 0.42f),
                borderWidth = 1.dp,
                accentColor = errorColor,
                elevation = PulseElevation.Card,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TgCloudLeadingIconBox(
                icon = Icons.Rounded.CloudOff,
                accentColor = errorColor,
                isDark = isDark,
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
                        text = "主托管 VPS 离线 · 本机兜底中",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PulseAccentPill(
                        text = "已回退本地",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                val hostSubtitle = buildTgCloudHostSubtitle(model)
                if (hostSubtitle.isNotBlank()) {
                    Text(
                        text = hostSubtitle,
                        style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Text(
            text = "无法连接到主托管 VPS 或守护进程已停止，已自动恢复本机 WorkManager 临时轮询兜底以防漏推。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )

        if (!model.errorSummary.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = model.errorSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (model.lastHeartbeatEpochMillis > 0L) {
            Text(
                text = "上次正常心跳：${formatRelativeTimeChinese(model.lastHeartbeatEpochMillis.toString())}",
                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(
                onClick = onCheckHealth,
                enabled = !model.isCheckingHealthNow && !model.isSyncingNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (model.isCheckingHealthNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "重连检测中…",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        softWrap = false,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "重连检测",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = onSwitchHost,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, errorColor.copy(alpha = 0.45f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.Rounded.SwapHoriz,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "切换主机",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (model.restockCrossLink.visible) {
            RestockCrossLinkFooter(
                crossLink = model.restockCrossLink,
                onOpenRestockMonitor = onOpenRestockMonitor,
            )
        }
    }
}

@Composable
private fun TgCloudStatusCommandHintRow(
    interactiveEnabled: Boolean,
    conflictDisabled: Boolean,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isConflict = conflictDisabled
    val bgColor = when {
        isConflict -> ext.drumstickContainer
        interactiveEnabled -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val textColor = when {
        isConflict -> ext.onDrumstickContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val text = when {
        isConflict -> "检测到 Bot Token 存在 getUpdates 冲突（409），/status 已自动退避为纯推送模式"
        interactiveEnabled -> "在 TG 发送 /status 可随时自检云端守护运行时长、各模块状态与 Cookie 健康度"
        else -> "/status 互动指令已关闭（当前为纯推送模式）"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .background(bgColor)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(
            imageVector = if (isConflict) Icons.Rounded.WarningAmber else Icons.Rounded.Terminal,
            contentDescription = null,
            tint = if (isConflict) ext.onDrumstickContainer else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TgCloudTimestampsRow(
    lastHeartbeatEpochMillis: Long,
    lastSyncedEpochMillis: Long,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val heartbeatLabel = if (lastHeartbeatEpochMillis > 0L) {
            "上次心跳 ${formatRelativeTimeChinese(lastHeartbeatEpochMillis.toString())}"
        } else {
            "等待首次心跳"
        }
        Text(
            text = heartbeatLabel,
            style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (lastSyncedEpochMillis > 0L) {
            Text(
                text = "配置同步 ${formatRelativeTimeChinese(lastSyncedEpochMillis.toString())}",
                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RestockCrossLinkFooter(
    crossLink: RestockCloudCrossLinkUiModel,
    onOpenRestockMonitor: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.55f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.CodeBlock)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(
                    width = 0.75.dp,
                    color = ext.cardBorder,
                    shape = PulseArchitecturalShapes.CodeBlock,
                )
                .clickable(role = Role.Button, onClick = onOpenRestockMonitor)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    PulseAccentPill(
                        text = crossLink.badgeText,
                        containerColor = when {
                            crossLink.isOfflineFallback -> MaterialTheme.colorScheme.errorContainer
                            crossLink.isCloudHosted -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = when {
                            crossLink.isOfflineFallback -> MaterialTheme.colorScheme.onErrorContainer
                            crossLink.isCloudHosted -> MaterialTheme.colorScheme.onSecondaryContainer
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    PulseAccentPill(
                        text = "Beta",
                        containerColor = ext.drumstickContainer,
                        contentColor = ext.onDrumstickContainer,
                    )
                }
                Text(
                    text = crossLink.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "补货监控",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = "打开补货监控",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun TgCloudLeadingIconBox(
    icon: ImageVector,
    accentColor: Color,
    isDark: Boolean,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(shape)
            .background(accentColor.copy(alpha = if (isDark) 0.22f else 0.13f))
            .border(
                width = 0.85.dp,
                color = accentColor.copy(alpha = if (isDark) 0.38f else 0.24f),
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun TgCloudTelemetryBadge(
    text: String,
    icon: ImageVector,
) {
    val ext = NodePulseThemeTokens.extendedColors
    Row(
        modifier = Modifier
            .clip(PulseArchitecturalShapes.SmallChip)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 0.75.dp,
                color = ext.cardBorder,
                shape = PulseArchitecturalShapes.SmallChip,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = text,
            style = NodePulseThemeTokens.extraTypography.microLabel,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun buildTgCloudHostSubtitle(model: TgCloudStatusCardUiModel): String {
    val alias = model.serverAlias.trim()
    val host = model.serverHostHint.trim()
    return when {
        alias.isNotBlank() && host.isNotBlank() && !alias.equals(host, ignoreCase = true) -> "$alias · $host"
        alias.isNotBlank() -> alias
        host.isNotBlank() -> host
        else -> ""
    }
}

@Preview(showBackground = true, widthDp = 400)
@Composable
private fun TgCloudStatusCardHealthyLightPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.PAPER_LIGHT) {
        Box(modifier = Modifier.padding(16.dp)) {
            TgCloudStatusCard(
                model = buildTgCloudStatusCardUiModel(
                    cloudState = TgCloudCoordinatorState(
                        settings = TgCloudHostSettings(
                            enabled = true,
                            hostedServerId = "srv-1",
                            hostedServerAlias = "DMIT-LAX-Pro",
                            pollingTier = TgCloudPollingTier.STANDARD,
                            boundAccountUid = 10086L,
                            boundAccountUsername = "NodeSeeker",
                            healthState = TgCloudHealthState.HEALTHY,
                            keepAliveModeLabel = "systemd",
                            lastSyncedEpochMillis = System.currentTimeMillis() - 120_000L,
                            lastHeartbeatEpochMillis = System.currentTimeMillis() - 45_000L,
                        ),
                    ),
                    servers = emptyList(),
                    restockCloudSettings = CloudRestockHostSettings(
                        enabled = true,
                        hostedServerId = "srv-2",
                        hostedServerAliasSnapshot = "RackNerd-SJ",
                        healthState = CloudHostHealthState.HEALTHY,
                    ),
                    isRestockTypeSelected = true,
                    isTelegramBotConfigured = true,
                ),
                onOpenWizard = {},
                onSyncNow = {},
                onCheckHealth = {},
                onOpenRestockMonitor = {},
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 400)
@Composable
private fun TgCloudStatusCardPartialDegradedAmoledPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.OBSIDIAN_DARK, purePitchAmoled = true) {
        Box(modifier = Modifier.padding(16.dp)) {
            TgCloudStatusCard(
                model = buildTgCloudStatusCardUiModel(
                    cloudState = TgCloudCoordinatorState(
                        settings = TgCloudHostSettings(
                            enabled = true,
                            hostedServerId = "srv-1",
                            hostedServerAlias = "JP-Tokyo-01",
                            pollingTier = TgCloudPollingTier.FAST,
                            boundAccountUid = 10086L,
                            boundAccountUsername = "NodeSeeker",
                            healthState = TgCloudHealthState.PARTIAL_DEGRADED,
                            keepAliveModeLabel = "systemd",
                            lastHeartbeatEpochMillis = System.currentTimeMillis() - 60_000L,
                        ),
                        moduleSnapshots = mapOf(
                            TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.INBOX,
                                status = TgCloudModuleStatus.PAUSED_AUTH_EXPIRED,
                            ),
                            TgCloudModuleId.RADAR_KEYWORD to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.RADAR_KEYWORD,
                                status = TgCloudModuleStatus.HEALTHY,
                            ),
                            TgCloudModuleId.FLEET_PROBE to TgCloudModuleRuntimeSnapshot(
                                moduleId = TgCloudModuleId.FLEET_PROBE,
                                status = TgCloudModuleStatus.HEALTHY,
                            ),
                        ),
                    ),
                    servers = emptyList(),
                    restockCloudSettings = CloudRestockHostSettings(),
                    isRestockTypeSelected = true,
                    isTelegramBotConfigured = true,
                ),
                onOpenWizard = {},
                onSyncNow = {},
                onCheckHealth = {},
                onOpenRestockMonitor = {},
            )
        }
    }
}
