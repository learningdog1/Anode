@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.telegram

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
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ClearAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nodeseek.app.domain.alerts.AlertErrorSanitizer
import com.nodeseek.app.domain.alerts.AlertForwardingChannel
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertForwardingDiagnostics
import com.nodeseek.app.ui.components.formatRelativeTimeChinese
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.withTabularNumbers

enum class AlertDeliveryDiagnosticsTone {
    HIDDEN,
    IDLE_NO_RECORDS,
    HEALTHY,
    FAILURE,
}

@Immutable
data class AlertChannelDiagnosticItemUiModel(
    val channel: AlertForwardingChannel,
    val channelDisplayName: String,
    val hasActiveFailure: Boolean,
    val lastSuccessAtEpochMillis: Long,
    val lastFailureAtEpochMillis: Long,
    val sanitizedErrorSummary: String?,
    val lastEventTitleOrType: String,
)

@Immutable
data class AlertDeliveryDiagnosticsUiModel(
    val visible: Boolean = false,
    val tone: AlertDeliveryDiagnosticsTone = AlertDeliveryDiagnosticsTone.HIDDEN,
    val failingItems: List<AlertChannelDiagnosticItemUiModel> = emptyList(),
    val healthyItems: List<AlertChannelDiagnosticItemUiModel> = emptyList(),
    val latestSuccessAtEpochMillis: Long = 0L,
    val latestFailureAtEpochMillis: Long = 0L,
    val canRetest: Boolean = false,
    val isRetesting: Boolean = false,
)

fun buildAlertDeliveryDiagnosticsUiModel(
    config: AlertForwardingConfig,
    diagnostics: AlertForwardingDiagnostics,
    isTelegramReadyForTest: Boolean,
    isRetesting: Boolean = false,
): AlertDeliveryDiagnosticsUiModel {
    val telegramConfigured = config.telegram.botToken.isNotBlank() && config.telegram.chatId.isNotBlank()
    val barkConfigured = config.bark.enabled || config.bark.deviceKey.isNotBlank()
    val webhookConfigured = config.webhook.enabled || config.webhook.url.isNotBlank()
    val anyConfigured = telegramConfigured || barkConfigured || webhookConfigured

    if (!anyConfigured && !diagnostics.hasAnyRecord) {
        return AlertDeliveryDiagnosticsUiModel(
            visible = false,
            tone = AlertDeliveryDiagnosticsTone.HIDDEN,
        )
    }

    val recordedItems = AlertForwardingChannel.entries.mapNotNull { channel ->
        val raw = diagnostics.forChannel(channel)
        if (!raw.hasAnyRecord) return@mapNotNull null
        val sanitized = AlertErrorSanitizer.sanitizeDiagnostic(raw, config = config)
        AlertChannelDiagnosticItemUiModel(
            channel = channel,
            channelDisplayName = channel.displayName,
            hasActiveFailure = sanitized.hasActiveFailure,
            lastSuccessAtEpochMillis = sanitized.lastSuccessAtEpochMillis,
            lastFailureAtEpochMillis = sanitized.lastFailureAtEpochMillis,
            sanitizedErrorSummary = sanitized.lastErrorSummary,
            lastEventTitleOrType = sanitized.lastEventTitleOrType,
        )
    }

    val failingItems = recordedItems
        .filter { it.hasActiveFailure }
        .sortedByDescending { it.lastFailureAtEpochMillis }
    val healthyItems = recordedItems
        .filter { !it.hasActiveFailure && it.lastSuccessAtEpochMillis > 0L }
        .sortedByDescending { it.lastSuccessAtEpochMillis }

    val tone = when {
        failingItems.isNotEmpty() -> AlertDeliveryDiagnosticsTone.FAILURE
        healthyItems.isNotEmpty() -> AlertDeliveryDiagnosticsTone.HEALTHY
        else -> AlertDeliveryDiagnosticsTone.IDLE_NO_RECORDS
    }

    val canRetest = isTelegramReadyForTest || config.bark.enabled || config.webhook.enabled

    return AlertDeliveryDiagnosticsUiModel(
        visible = true,
        tone = tone,
        failingItems = failingItems,
        healthyItems = healthyItems,
        latestSuccessAtEpochMillis = diagnostics.latestSuccessAtEpochMillis,
        latestFailureAtEpochMillis = diagnostics.latestFailureAtEpochMillis,
        canRetest = canRetest,
        isRetesting = isRetesting,
    )
}

/**
 * Restrained top diagnostic strip/card surfacing recent external alert forwarding health
 * (Telegram Bot / Bark / Webhook) so silent background delivery failures never go unnoticed.
 */
@Composable
fun AlertDeliveryDiagnosticsCard(
    model: AlertDeliveryDiagnosticsUiModel,
    onRetest: () -> Unit,
    onClearDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!model.visible || model.tone == AlertDeliveryDiagnosticsTone.HIDDEN) return

    when (model.tone) {
        AlertDeliveryDiagnosticsTone.FAILURE -> AlertDeliveryFailureCard(
            model = model,
            onRetest = onRetest,
            onClearDiagnostics = onClearDiagnostics,
            modifier = modifier,
        )

        AlertDeliveryDiagnosticsTone.HEALTHY -> AlertDeliveryHealthyStrip(
            model = model,
            onRetest = onRetest,
            modifier = modifier,
        )

        AlertDeliveryDiagnosticsTone.IDLE_NO_RECORDS -> AlertDeliveryIdleStrip(
            model = model,
            onRetest = onRetest,
            modifier = modifier,
        )

        AlertDeliveryDiagnosticsTone.HIDDEN -> Unit
    }
}

@Composable
private fun AlertDeliveryFailureCard(
    model: AlertDeliveryDiagnosticsUiModel,
    onRetest: () -> Unit,
    onClearDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = NodePulseThemeTokens.isDark
    val errorColor = MaterialTheme.colorScheme.error
    val iconShape = RoundedCornerShape(10.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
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
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(iconShape)
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = if (isDark) 0.72f else 0.9f))
                    .border(
                        width = 0.85.dp,
                        color = errorColor.copy(alpha = 0.4f),
                        shape = iconShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = errorColor,
                    modifier = Modifier.size(18.dp),
                )
            }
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
                        text = "最近外部推送异常",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val badgeLabel = if (model.failingItems.size == 1) {
                        model.failingItems.first().channelDisplayName
                    } else {
                        "${model.failingItems.size} 个通道异常"
                    }
                    PulseAccentPill(
                        text = badgeLabel,
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                if (model.latestFailureAtEpochMillis > 0L) {
                    val lastFailText = formatRelativeTimeChinese(model.latestFailureAtEpochMillis.toString())
                    val suffix = if (model.latestSuccessAtEpochMillis > 0L) {
                        " · 上次成功 ${formatRelativeTimeChinese(model.latestSuccessAtEpochMillis.toString())}"
                    } else {
                        ""
                    }
                    Text(
                        text = "最近失败 $lastFailText$suffix",
                        style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            model.failingItems.forEach { item ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.CodeBlock)
                        .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = if (isDark) 0.35f else 0.52f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = buildString {
                                append(item.channelDisplayName)
                                if (item.lastEventTitleOrType.isNotBlank()) {
                                    append(" · ")
                                    append(item.lastEventTitleOrType)
                                }
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (item.lastFailureAtEpochMillis > 0L) {
                            Text(
                                text = formatRelativeTimeChinese(item.lastFailureAtEpochMillis.toString()),
                                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    Text(
                        text = item.sanitizedErrorSummary?.takeIf { it.isNotBlank() } ?: "推送失败，请检查令牌、网络或反代配置",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (model.canRetest) {
                FilledTonalButton(
                    onClick = onRetest,
                    enabled = !model.isRetesting,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (model.isRetesting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "测试中…",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "测试重验",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onClearDiagnostics,
                shape = PulseArchitecturalShapes.MediumBadge,
                border = BorderStroke(0.85.dp, errorColor.copy(alpha = 0.45f)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                modifier = if (model.canRetest) Modifier.weight(1f) else Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ClearAll,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "清除告警",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AlertDeliveryHealthyStrip(
    model: AlertDeliveryDiagnosticsUiModel,
    onRetest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = model.healthyItems.firstOrNull() ?: return
    val channelSummary = model.healthyItems.joinToString(" / ") { it.channelDisplayName }
    val timeText = formatRelativeTimeChinese(primary.lastSuccessAtEpochMillis.toString())

    Row(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.EditorialCard,
                elevation = PulseElevation.None,
            )
            .padding(start = 13.dp, end = 6.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = "最近推送正常 · $timeText",
                style = MaterialTheme.typography.labelLarge.withTabularNumbers(),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = buildString {
                append(channelSummary)
                if (primary.lastEventTitleOrType.isNotBlank()) {
                    append(" · ")
                    append(primary.lastEventTitleOrType)
                }
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (model.canRetest) {
            TextButton(
                onClick = onRetest,
                enabled = !model.isRetesting,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                if (model.isRetesting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(
                        text = "测试",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun AlertDeliveryIdleStrip(
    model: AlertDeliveryDiagnosticsUiModel,
    onRetest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.EditorialCard,
                elevation = PulseElevation.None,
            )
            .padding(start = 13.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.MonitorHeart,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = "推送诊断 · 暂无本机投递记录",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (model.canRetest) {
            TextButton(
                onClick = onRetest,
                enabled = !model.isRetesting,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                if (model.isRetesting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Text(
                        text = "测试验证",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
