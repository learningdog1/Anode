@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.restock

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nodeseek.app.ui.components.formatRelativeTimeChinese
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.pulseHeroCard
import com.nodeseek.app.ui.theme.withTabularNumbers

/**
 * Execution and health state represented by [RemoteRestockStatusCard].
 */
enum class RemoteRestockBannerMode {
    LOCAL_ONLY,
    CLOUD_DEPLOYING,
    CLOUD_HEALTHY,
    CLOUD_SYNC_PENDING,
    CLOUD_OFFLINE_FALLBACK,
}

/**
 * Decoupled, immutable UI state model for the VPS cloud-hosted restock monitor status banner.
 */
@Immutable
data class RemoteRestockBannerUiModel(
    val mode: RemoteRestockBannerMode = RemoteRestockBannerMode.LOCAL_ONLY,
    val serverAlias: String = "",
    val serverHostHint: String = "",
    val keepAliveBadge: String = "",
    val flareSolverrBadge: String? = null,
    val pushSummaryLabel: String = "",
    val lastHeartbeatEpochMillis: Long = 0L,
    val lastSyncedEpochMillis: Long = 0L,
    val errorMessage: String? = null,
    val isSyncingNow: Boolean = false,
    val activeOperationLabel: String? = null,
) {
    val resolvedServerDisplayName: String
        get() = serverAlias.trim().ifBlank {
            serverHostHint.trim().ifBlank { "云端 VPS" }
        }
}

/**
 * Status banner displayed in the Restock Monitor screen indicating whether restock checks are
 * running locally on the phone or delegated 24/7 to a user-owned VPS daemon.
 */
@Composable
fun RemoteRestockStatusCard(
    model: RemoteRestockBannerUiModel,
    onOpenCloudWizard: () -> Unit,
    modifier: Modifier = Modifier,
    onSyncNow: () -> Unit = {},
    onReconnectProbe: () -> Unit = {},
    onSwitchHost: () -> Unit = onOpenCloudWizard,
    nowEpochMillis: Long = System.currentTimeMillis(),
) {
    when (model.mode) {
        RemoteRestockBannerMode.LOCAL_ONLY -> {
            LocalOnlyRestockBannerCard(
                onOpenCloudWizard = onOpenCloudWizard,
                modifier = modifier,
            )
        }

        RemoteRestockBannerMode.CLOUD_DEPLOYING -> {
            CloudDeployingBannerCard(
                model = model,
                onOpenCloudWizard = onOpenCloudWizard,
                modifier = modifier,
            )
        }

        RemoteRestockBannerMode.CLOUD_HEALTHY,
        RemoteRestockBannerMode.CLOUD_SYNC_PENDING,
        -> {
            CloudActiveBannerCard(
                model = model,
                onOpenCloudWizard = onOpenCloudWizard,
                onSyncNow = onSyncNow,
                nowEpochMillis = nowEpochMillis,
                modifier = modifier,
            )
        }

        RemoteRestockBannerMode.CLOUD_OFFLINE_FALLBACK -> {
            CloudOfflineFallbackBannerCard(
                model = model,
                onReconnectProbe = onReconnectProbe,
                onSwitchHost = onSwitchHost,
                nowEpochMillis = nowEpochMillis,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun LocalOnlyRestockBannerCard(
    onOpenCloudWizard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = NodePulseThemeTokens.isDark
    val ext = NodePulseThemeTokens.extendedColors
    val secondary = MaterialTheme.colorScheme.secondary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.EditorialCard,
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
            BannerLeadingIconBox(
                icon = Icons.Rounded.Smartphone,
                accentColor = secondary,
                isDark = isDark,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "本机巡检模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    PulseAccentPill(
                        text = "未云端托管",
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PulseAccentPill(
                        text = "Beta",
                        containerColor = ext.drumstickContainer,
                        contentColor = ext.onDrumstickContainer,
                    )
                }
                Text(
                    text = "本机巡检模式 · 退后台受 Android 限制最短 15 分钟且易被系统冻结",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PulseArchitecturalShapes.CodeBlock)
                .background(ext.drumstickContainer.copy(alpha = 0.65f))
                .border(
                    width = 0.8.dp,
                    color = ext.drumstickGoldEnd.copy(alpha = 0.38f),
                    shape = PulseArchitecturalShapes.CodeBlock,
                )
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Science,
                contentDescription = null,
                tint = ext.onDrumstickContainer,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(14.dp),
            )
            Text(
                text = "云端托管与 CF 解盾仍在实验打磨中，建议使用非核心小鸡并按需启用独立推送凭据隔离。",
                style = MaterialTheme.typography.labelSmall,
                color = ext.onDrumstickContainer.copy(alpha = 0.92f),
            )
        }

        FilledTonalButton(
            onClick = onOpenCloudWizard,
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
                text = "一键托管到我的 VPS（7×24 秒级蹲守）",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CloudDeployingBannerCard(
    model: RemoteRestockBannerUiModel,
    onOpenCloudWizard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val isDark = NodePulseThemeTokens.isDark

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.EditorialCard,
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
                        text = "正在部署 VPS 云端守护进程",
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
                val hostLabel = buildHostSubtitle(model)
                Text(
                    text = if (hostLabel.isNotBlank()) {
                        "目标主机：$hostLabel · 正在写入 0600 配置并注册保活服务…"
                    } else {
                        "正在写入 0600 凭据配置、注册守护进程并拉起首次云端巡检…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onOpenCloudWizard,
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
    }
}

@Composable
private fun CloudActiveBannerCard(
    model: RemoteRestockBannerUiModel,
    onOpenCloudWizard: () -> Unit,
    onSyncNow: () -> Unit,
    nowEpochMillis: Long,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val isDark = NodePulseThemeTokens.isDark
    val isPendingSync = model.mode == RemoteRestockBannerMode.CLOUD_SYNC_PENDING
    val accentColor = if (isPendingSync) {
        ext.drumstickGoldEnd
    } else {
        MaterialTheme.colorScheme.primary
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseHeroCard(
                accentColor = accentColor,
                shape = PulseArchitecturalShapes.ElevatedTile,
                elevation = PulseElevation.CardElevated,
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header row: active VPS + status pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BannerLeadingIconBox(
                icon = if (isPendingSync) Icons.Rounded.CloudSync else Icons.Rounded.CloudDone,
                accentColor = accentColor,
                isDark = isDark,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "VPS 云端 24h 托管",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isPendingSync) {
                        PulseAccentPill(
                            text = "规则待同步",
                            icon = Icons.Rounded.Sync,
                            containerColor = ext.drumstickContainer,
                            contentColor = ext.onDrumstickContainer,
                        )
                    } else {
                        PulseAccentPill(
                            text = "运行正常",
                            icon = Icons.Rounded.CloudDone,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                val hostSubtitle = buildHostSubtitle(model)
                if (hostSubtitle.isNotBlank()) {
                    Text(
                        text = hostSubtitle,
                        style = MaterialTheme.typography.bodySmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "当前由 VPS 独立巡检并直推，本机轮询已自动暂停省电",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Active sync/migration/uninstall/health-pull indicator (visible in BOTH healthy & pending modes)
        if (model.isSyncingNow || !model.activeOperationLabel.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    text = model.activeOperationLabel?.takeIf { it.isNotBlank() } ?: "正在与云端 VPS 同步状态…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Surface sync error details directly on the card when rules are pending sync
        if (isPendingSync && !model.errorMessage.isNullOrBlank()) {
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
                    text = "上次同步异常：${model.errorMessage}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Capability badges: active VPS pill, systemd/cron, CF solver, push channels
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
            if (model.keepAliveBadge.isNotBlank()) {
                BannerTelemetryBadge(
                    text = model.keepAliveBadge,
                    icon = Icons.Rounded.Memory,
                )
            }
            if (!model.flareSolverrBadge.isNullOrBlank()) {
                BannerTelemetryBadge(
                    text = model.flareSolverrBadge,
                    icon = Icons.Rounded.Shield,
                )
            }
            if (model.pushSummaryLabel.isNotBlank()) {
                BannerTelemetryBadge(
                    text = model.pushSummaryLabel,
                    icon = Icons.Rounded.NotificationsActive,
                )
            }
        }

        // Relative heartbeat & sync telemetry timestamps with tabular numbers
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val heartbeatLabel = if (model.lastHeartbeatEpochMillis > 0L) {
                "上次心跳 ${formatRelativeTimeChinese(model.lastHeartbeatEpochMillis.toString(), nowEpochMillis = nowEpochMillis)}"
            } else {
                "等待首次心跳"
            }
            Text(
                text = heartbeatLabel,
                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (model.lastSyncedEpochMillis > 0L) {
                Text(
                    text = "规则同步 ${formatRelativeTimeChinese(model.lastSyncedEpochMillis.toString(), nowEpochMillis = nowEpochMillis)}",
                    style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        PulseGradientDivider(color = ext.cardBorder.copy(alpha = 0.65f))

        // Action row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isPendingSync) {
                Button(
                    onClick = onSyncNow,
                    enabled = !model.isSyncingNow,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (model.isSyncingNow) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "同步中…",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Sync,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "立即同步",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onOpenCloudWizard,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    border = BorderStroke(0.85.dp, ext.cardBorder),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "管理托管",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                FilledTonalButton(
                    onClick = onOpenCloudWizard,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "管理托管",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudOfflineFallbackBannerCard(
    model: RemoteRestockBannerUiModel,
    onReconnectProbe: () -> Unit,
    onSwitchHost: () -> Unit,
    nowEpochMillis: Long,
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
            BannerLeadingIconBox(
                icon = Icons.Rounded.CloudOff,
                accentColor = errorColor,
                isDark = isDark,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "云端托管异常 · 本机兜底中",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    PulseAccentPill(
                        text = "已降级",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                val hostLabel = buildHostSubtitle(model)
                if (hostLabel.isNotBlank()) {
                    Text(
                        text = hostLabel,
                        style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Text(
            text = "托管小鸡失联或守护进程异常 · 已自动恢复本机 WorkManager 临时兜底",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )

        if (!model.errorMessage.isNullOrBlank()) {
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
                    text = model.errorMessage,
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
                text = "上次正常心跳：${formatRelativeTimeChinese(model.lastHeartbeatEpochMillis.toString(), nowEpochMillis = nowEpochMillis)}",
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
                onClick = onReconnectProbe,
                enabled = !model.isSyncingNow,
                shape = PulseArchitecturalShapes.MediumBadge,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (model.isSyncingNow) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "探活中…",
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
                        text = "立即探活重连",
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
                    text = "切换托管主机",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BannerLeadingIconBox(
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
private fun BannerTelemetryBadge(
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

private fun buildHostSubtitle(model: RemoteRestockBannerUiModel): String {
    val alias = model.serverAlias.trim()
    val hostHint = model.serverHostHint.trim()
    return when {
        alias.isNotEmpty() && hostHint.isNotEmpty() && !alias.equals(hostHint, ignoreCase = true) ->
            "$alias · $hostHint"
        alias.isNotEmpty() -> alias
        hostHint.isNotEmpty() -> hostHint
        else -> ""
    }
}
