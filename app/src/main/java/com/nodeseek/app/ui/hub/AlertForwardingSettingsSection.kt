@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.hub

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodeseek.app.domain.alerts.AlertEventCategory
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.AlertUrlValidator
import com.nodeseek.app.domain.alerts.BarkForwardConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.alerts.WebhookForwardConfig
import com.nodeseek.app.ui.telegram.resolveEffectiveTelegramNotificationTypes
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.pulseBouncyClickable
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.pulseHeroCard
import kotlinx.coroutines.launch
import java.net.URI

internal object AlertForwardingConfigValidator {
    fun validateTelegram(botToken: String, chatId: String): String? {
        val token = botToken.trim()
        val chat = chatId.trim()
        return when {
            token.isEmpty() -> "请填写 Telegram Bot Token"
            !AlertUrlValidator.isValidTelegramBotToken(token) -> "Bot Token 格式不正确（应为 数字:密钥）"
            chat.isEmpty() -> "请填写 Chat ID 或频道用户名"
            chat.any { it.isWhitespace() } -> "Chat ID 不能包含空格"
            else -> null
        }
    }

    fun validateBark(serverUrl: String, deviceKey: String): String? {
        val effectiveUrl = serverUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL }
        val key = deviceKey.trim()
        return when {
            validateHttpUrl(effectiveUrl, "Bark 服务端地址") != null ->
                validateHttpUrl(effectiveUrl, "Bark 服务端地址")
            key.isEmpty() -> "请填写 Bark Device Key"
            key.any { it.isWhitespace() } -> "Device Key 不能包含空格"
            else -> null
        }
    }

    fun validateWebhook(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return "请填写 Webhook 回调 URL"
        return validateHttpUrl(trimmed, "Webhook URL")
    }

    private fun validateHttpUrl(raw: String, label: String): String? {
        if (raw.any { it.isWhitespace() || it.isISOControl() }) {
            return "$label 不能包含空格或控制字符"
        }
        val uri = runCatching { URI(raw) }.getOrNull()
            ?: return "$label 格式无效，请输入完整的 http(s):// 地址"
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return "$label 仅支持 http:// 或 https:// 协议"
        }
        if (uri.host.isNullOrBlank()) {
            return "$label 缺少有效的域名或主机地址"
        }
        return null
    }
}

@Composable
fun AlertForwardingSettingsSection(
    alertForwarder: AlertForwarder,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    onOpenTelegramBot: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val config by alertForwarder.configFlow.collectAsStateWithLifecycle(
        initialValue = AlertForwardingConfig(),
    )

    var isSendingTest by remember { mutableStateOf(false) }
    var testResults by remember { mutableStateOf<List<ChannelDeliveryResult>>(emptyList()) }

    var telegramExpanded by rememberSaveable { mutableStateOf(false) }
    var barkExpanded by rememberSaveable { mutableStateOf(false) }
    var webhookExpanded by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "监控告警外部推送转发",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 2.dp),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .pulseCard(
                    shape = PulseArchitecturalShapes.ElevatedTile,
                    elevation = PulseElevation.Card,
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "启用外部推送转发",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = "同步转发探针掉线、流量超标、补货与雷达命中事件（Cookie 隔离请求）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = config.enabled,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            alertForwarder.updateConfig { it.copy(enabled = enabled) }
                        }
                    },
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "转发事件类型",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AlertEventCategory.entries.forEach { category ->
                        val selected = category in config.enabledEvents
                        FilterChip(
                            selected = selected,
                            onClick = {
                                scope.launch {
                                    alertForwarder.updateConfig { current ->
                                        val nextEvents = if (category in current.enabledEvents) {
                                            current.enabledEvents - category
                                        } else {
                                            current.enabledEvents + category
                                        }
                                        current.copy(enabledEvents = nextEvents)
                                    }
                                }
                            },
                            label = {
                                Text(
                                    text = category.displayName,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = if (selected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            TelegramBotCenterEntryBanner(
                config = config,
                onClick = onOpenTelegramBot,
            )

            TelegramChannelEditor(
                config = config.telegram,
                expanded = telegramExpanded,
                onToggleExpanded = { telegramExpanded = !telegramExpanded },
                onRequestExpand = { telegramExpanded = true },
                onOpenTelegramBot = onOpenTelegramBot,
                onSave = { updated ->
                    scope.launch {
                        alertForwarder.updateConfig { it.copy(telegram = updated) }
                        val hint = when {
                            !updated.enabled -> "（通道开关未开启）"
                            !config.enabled -> "（请在上方开启外部推送总开关）"
                            else -> ""
                        }
                        snackbarHostState.showSnackbar("已保存 Telegram Bot 转发配置$hint")
                    }
                },
            )

            BarkChannelEditor(
                config = config.bark,
                expanded = barkExpanded,
                onToggleExpanded = { barkExpanded = !barkExpanded },
                onRequestExpand = { barkExpanded = true },
                onSave = { updated ->
                    scope.launch {
                        alertForwarder.updateConfig { it.copy(bark = updated) }
                        val hint = when {
                            !updated.enabled -> "（通道开关未开启）"
                            !config.enabled -> "（请在上方开启外部推送总开关）"
                            else -> ""
                        }
                        snackbarHostState.showSnackbar("已保存 Bark 转发配置$hint")
                    }
                },
            )

            WebhookChannelEditor(
                config = config.webhook,
                expanded = webhookExpanded,
                onToggleExpanded = { webhookExpanded = !webhookExpanded },
                onRequestExpand = { webhookExpanded = true },
                onSave = { updated ->
                    scope.launch {
                        alertForwarder.updateConfig { it.copy(webhook = updated) }
                        val hint = when {
                            !updated.enabled -> "（通道开关未开启）"
                            !config.enabled -> "（请在上方开启外部推送总开关）"
                            else -> ""
                        }
                        snackbarHostState.showSnackbar("已保存 Webhook 转发配置$hint")
                    }
                },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = {
                        if (isSendingTest) return@FilledTonalButton
                        scope.launch {
                            isSendingTest = true
                            testResults = emptyList()
                            try {
                                val results = alertForwarder.sendTestAlert()
                                testResults = results
                                val summary = if (results.isEmpty()) {
                                    "请先开启至少一个推送通道（Telegram / Bark / Webhook）"
                                } else {
                                    val okCount = results.count { it.success }
                                    "测试告警已完成：$okCount/${results.size} 个通道成功"
                                }
                                snackbarHostState.showSnackbar(summary)
                            } finally {
                                isSendingTest = false
                            }
                        }
                    },
                    enabled = !isSendingTest,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    if (isSendingTest) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("发送中…")
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("发送测试告警")
                    }
                }
            }

            if (testResults.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.CodeBlock)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    testResults.forEach { result ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (result.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = if (result.success) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = buildString {
                                    append(result.channelName)
                                    append("：")
                                    if (result.success) {
                                        append("发送成功")
                                        result.httpStatus?.let { append(" (HTTP $it)") }
                                    } else {
                                        append(result.errorMessage ?: "发送失败")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelAccordionHeader(
    title: String,
    subtitle: String,
    enabled: Boolean,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .clickable(onClick = onToggleExpanded)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = onEnabledChange,
        )
    }
}

@Composable
private fun TelegramBotCenterEntryBanner(
    config: AlertForwardingConfig,
    onClick: () -> Unit,
) {
    val isDark = NodePulseThemeTokens.isDark
    val primary = MaterialTheme.colorScheme.primary
    val tg = config.telegram
    val isEffectivelyEnabled = config.enabled && tg.enabled
    val subscribedCount = resolveEffectiveTelegramNotificationTypes(config).size
    val totalCount = TelegramNotificationType.entries.size

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pulseHeroCard(
                accentColor = primary,
                shape = PulseArchitecturalShapes.CodeBlock,
                elevation = PulseElevation.Subtle,
            )
            .pulseBouncyClickable(
                role = Role.Button,
                onClickLabel = "打开 Telegram Bot 独立通知中心",
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(PulseArchitecturalShapes.MediumBadge)
                .background(primary.copy(alpha = if (isDark) 0.22f else 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = null,
                tint = primary,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "Telegram Bot 独立通知中心",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "一键获取 Chat ID 与 14 类通知分项订阅",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PulseAccentPill(
            text = if (isEffectivelyEnabled) {
                "已启用 $subscribedCount/$totalCount"
            } else if (tg.botToken.isNotBlank() && tg.chatId.isNotBlank()) {
                "管理订阅"
            } else {
                "向导接入"
            },
            containerColor = if (isEffectivelyEnabled) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            contentColor = if (isEffectivelyEnabled) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun TelegramChannelEditor(
    config: TelegramForwardConfig,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onRequestExpand: () -> Unit,
    onOpenTelegramBot: () -> Unit,
    onSave: (TelegramForwardConfig) -> Unit,
) {
    var botToken by remember { mutableStateOf(config.botToken) }
    var chatId by remember { mutableStateOf(config.chatId) }
    var silent by remember { mutableStateOf(config.disableNotification) }
    var showToken by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(config) {
        botToken = config.botToken
        chatId = config.chatId
        silent = config.disableNotification
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                PulseArchitecturalShapes.CodeBlock,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        ChannelAccordionHeader(
            title = "Telegram Bot",
            subtitle = when {
                config.botUsername.isNotBlank() && config.chatId.isNotBlank() -> {
                    val target = config.chatTitle.ifBlank { config.chatId }
                    "@${config.botUsername.removePrefix("@")} → $target"
                }
                config.chatId.isNotBlank() -> "Chat ID: ${config.chatId}"
                else -> "未配置 Bot Token / Chat ID"
            },
            enabled = config.enabled,
            expanded = expanded,
            onToggleExpanded = onToggleExpanded,
            onEnabledChange = { enabled ->
                if (enabled) {
                    val error = AlertForwardingConfigValidator.validateTelegram(botToken, chatId)
                    if (error != null) {
                        validationError = error
                        onRequestExpand()
                        return@ChannelAccordionHeader
                    }
                }
                validationError = null
                onSave(
                    config.copy(
                        enabled = enabled,
                        botToken = botToken.trim(),
                        chatId = chatId.trim(),
                        disableNotification = silent,
                    ),
                )
            },
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = botToken,
                    onValueChange = {
                        botToken = it
                        validationError = null
                    },
                    label = { Text("Bot Token") },
                    placeholder = { Text("123456:ABC-DEF...") },
                    singleLine = true,
                    isError = validationError != null && botToken.trim().let { it.isEmpty() || !it.contains(':') },
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showToken) "隐藏 Token" else "显示 Token",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = chatId,
                    onValueChange = {
                        chatId = it
                        validationError = null
                    },
                    label = { Text("Chat ID / 频道用户名") },
                    placeholder = { Text("例如 123456789 或 @my_channel") },
                    singleLine = true,
                    isError = validationError != null && chatId.trim().isEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("静默推送 (disable_notification)", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = silent, onCheckedChange = { silent = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            val error = AlertForwardingConfigValidator.validateTelegram(botToken, chatId)
                            if (error != null) {
                                validationError = error
                                return@OutlinedButton
                            }
                            validationError = null
                            onSave(
                                config.copy(
                                    botToken = botToken.trim(),
                                    chatId = chatId.trim(),
                                    disableNotification = silent,
                                ),
                            )
                        },
                    ) {
                        Text(
                            text = "保存 Telegram 配置",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    TextButton(onClick = onOpenTelegramBot) {
                        Text(
                            text = "打开向导中心",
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
private fun BarkChannelEditor(
    config: BarkForwardConfig,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onRequestExpand: () -> Unit,
    onSave: (BarkForwardConfig) -> Unit,
) {
    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var deviceKey by remember { mutableStateOf(config.deviceKey) }
    var group by remember { mutableStateOf(config.group) }
    var showKey by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(config) {
        serverUrl = config.serverUrl
        deviceKey = config.deviceKey
        group = config.group
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                PulseArchitecturalShapes.CodeBlock,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        ChannelAccordionHeader(
            title = "Bark (iOS / macOS)",
            subtitle = if (config.deviceKey.isNotBlank()) serverUrl.ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL } else "未配置 Device Key",
            enabled = config.enabled,
            expanded = expanded,
            onToggleExpanded = onToggleExpanded,
            onEnabledChange = { enabled ->
                if (enabled) {
                    val error = AlertForwardingConfigValidator.validateBark(serverUrl, deviceKey)
                    if (error != null) {
                        validationError = error
                        onRequestExpand()
                        return@ChannelAccordionHeader
                    }
                }
                validationError = null
                onSave(
                    config.copy(
                        enabled = enabled,
                        serverUrl = serverUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                        deviceKey = deviceKey.trim(),
                        group = group.trim().ifBlank { "Anode" },
                    ),
                )
            },
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = {
                        serverUrl = it
                        validationError = null
                    },
                    label = { Text("Bark 服务端地址") },
                    placeholder = { Text(BarkForwardConfig.DEFAULT_BARK_SERVER_URL) },
                    singleLine = true,
                    isError = validationError?.contains("服务端地址") == true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = deviceKey,
                    onValueChange = {
                        deviceKey = it
                        validationError = null
                    },
                    label = { Text("Device Key") },
                    singleLine = true,
                    isError = validationError?.contains("Device Key") == true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                imageVector = if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showKey) "隐藏 Key" else "显示 Key",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = group,
                    onValueChange = { group = it },
                    label = { Text("通知分组 (Group)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val error = AlertForwardingConfigValidator.validateBark(serverUrl, deviceKey)
                        if (error != null) {
                            validationError = error
                            return@OutlinedButton
                        }
                        validationError = null
                        onSave(
                            config.copy(
                                serverUrl = serverUrl.trim().ifBlank { BarkForwardConfig.DEFAULT_BARK_SERVER_URL },
                                deviceKey = deviceKey.trim(),
                                group = group.trim().ifBlank { "Anode" },
                            ),
                        )
                    },
                ) {
                    Text("保存 Bark 配置")
                }
            }
        }
    }
}

@Composable
private fun WebhookChannelEditor(
    config: WebhookForwardConfig,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onRequestExpand: () -> Unit,
    onSave: (WebhookForwardConfig) -> Unit,
) {
    var url by remember { mutableStateOf(config.url) }
    var secretHeaderName by remember { mutableStateOf(config.secretHeaderName) }
    var secretValue by remember { mutableStateOf(config.secretValue) }
    var showSecret by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(config) {
        url = config.url
        secretHeaderName = config.secretHeaderName
        secretValue = config.secretValue
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                PulseArchitecturalShapes.CodeBlock,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        ChannelAccordionHeader(
            title = "自定义 Webhook",
            subtitle = if (config.url.isNotBlank()) "已配置 HTTPS/HTTP JSON 回调" else "未配置回调 URL",
            enabled = config.enabled,
            expanded = expanded,
            onToggleExpanded = onToggleExpanded,
            onEnabledChange = { enabled ->
                if (enabled) {
                    val error = AlertForwardingConfigValidator.validateWebhook(url)
                    if (error != null) {
                        validationError = error
                        onRequestExpand()
                        return@ChannelAccordionHeader
                    }
                }
                validationError = null
                onSave(
                    config.copy(
                        enabled = enabled,
                        url = url.trim(),
                        secretHeaderName = secretHeaderName.trim().ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                        secretValue = secretValue.trim(),
                    ),
                )
            },
        )

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier.padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it
                        validationError = null
                    },
                    label = { Text("Webhook URL") },
                    placeholder = { Text("https://example.com/hooks/anode") },
                    singleLine = true,
                    isError = validationError != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secretHeaderName,
                    onValueChange = { secretHeaderName = it },
                    label = { Text("密钥 Header 名称（可选）") },
                    placeholder = { Text(WebhookForwardConfig.DEFAULT_SECRET_HEADER) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secretValue,
                    onValueChange = { secretValue = it },
                    label = { Text("密钥 / HMAC Secret（可选）") },
                    singleLine = true,
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { showSecret = !showSecret }) {
                            Icon(
                                imageVector = if (showSecret) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showSecret) "隐藏密钥" else "显示密钥",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(
                    onClick = {
                        val error = AlertForwardingConfigValidator.validateWebhook(url)
                        if (error != null) {
                            validationError = error
                            return@OutlinedButton
                        }
                        validationError = null
                        onSave(
                            config.copy(
                                url = url.trim(),
                                secretHeaderName = secretHeaderName.trim()
                                    .ifBlank { WebhookForwardConfig.DEFAULT_SECRET_HEADER },
                                secretValue = secretValue.trim(),
                            ),
                        )
                    },
                ) {
                    Text("保存 Webhook 配置")
                }
            }
        }
    }
}
