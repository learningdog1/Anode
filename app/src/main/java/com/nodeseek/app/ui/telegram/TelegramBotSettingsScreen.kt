@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.telegram

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nodeseek.app.di.LocalAppContainer
import com.nodeseek.app.domain.alerts.AlertForwardingConfig
import com.nodeseek.app.domain.alerts.ChannelDeliveryResult
import com.nodeseek.app.domain.alerts.TelegramBotProfile
import com.nodeseek.app.domain.alerts.TelegramDetectedChat
import com.nodeseek.app.domain.alerts.TelegramForwardConfig
import com.nodeseek.app.domain.alerts.TelegramNotificationGroup
import com.nodeseek.app.domain.alerts.TelegramNotificationType
import com.nodeseek.app.domain.restock.CloudHostHealthState
import com.nodeseek.app.domain.restock.CloudRestockHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorState
import com.nodeseek.app.domain.tgcloud.TgCloudHealthState
import com.nodeseek.app.domain.tgcloud.TgCloudHostSettings
import com.nodeseek.app.domain.tgcloud.TgCloudModuleId
import com.nodeseek.app.domain.tgcloud.TgCloudModuleRuntimeSnapshot
import com.nodeseek.app.domain.tgcloud.TgCloudModuleStatus
import com.nodeseek.app.domain.tgcloud.TgCloudPollingTier
import com.nodeseek.app.ui.components.PulseSnackbarHost
import com.nodeseek.app.ui.components.PulseTextField
import com.nodeseek.app.ui.theme.NodePulseMotion
import com.nodeseek.app.ui.theme.NodePulseTheme
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.PulseStaggeredEntrance
import com.nodeseek.app.ui.theme.PulseThemeMode
import com.nodeseek.app.ui.theme.pulseBouncyClickable
import com.nodeseek.app.ui.theme.pulseCard
import com.nodeseek.app.ui.theme.pulseHeroCard
import com.nodeseek.app.ui.theme.withTabularNumbers
import kotlinx.coroutines.launch

private const val BOT_FATHER_URL = "https://t.me/BotFather"

@Composable
fun TelegramBotSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenRestockMonitor: () -> Unit = {},
    onOpenLiteSsh: () -> Unit = {},
    previewUiState: TelegramBotUiState? = null,
    viewModel: TelegramBotViewModel? = null,
) {
    val resolvedViewModel: TelegramBotViewModel? = if (previewUiState != null) {
        null
    } else {
        viewModel ?: viewModel(
            factory = TelegramBotViewModel.factory(LocalAppContainer.current),
        )
    }

    val observedUiState = resolvedViewModel?.uiState?.collectAsStateWithLifecycle()?.value
    val uiState = previewUiState ?: observedUiState ?: TelegramBotUiState()
    val isCloudWizardOpen = resolvedViewModel?.isCloudWizardOpen?.collectAsStateWithLifecycle()?.value ?: false
    val cloudWizardUiState = resolvedViewModel?.cloudWizardUiState?.collectAsStateWithLifecycle()?.value
        ?: TgCloudWizardUiState()

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    LaunchedEffect(resolvedViewModel) {
        resolvedViewModel?.events?.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val openExternalUrl: (String, String) -> Unit = { url, fallbackHint ->
        val opened = runCatching {
            uriHandler.openUri(url)
            true
        }.getOrElse {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
        if (!opened) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar(fallbackHint)
            }
        }
    }

    val readClipboardText: () -> String? = {
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    val navBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val ext = NodePulseThemeTokens.extendedColors
    val isDark = NodePulseThemeTokens.isDark
    val extraType = NodePulseThemeTokens.extraTypography

    val effectiveSelectedTypes = uiState.effectiveSelectedTypes
    val totalTypeCount = TelegramNotificationType.entries.size

    var showBotToken by rememberSaveable { mutableStateOf(false) }
    var advancedExpanded by rememberSaveable {
        mutableStateOf(uiState.hasAdvancedOptionsConfigured)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            PulseSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding(),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                ext.heroTintStart.copy(alpha = if (isDark) 0.22f else 0.14f),
                                ext.heroTintEnd.copy(alpha = if (isDark) 0.08f else 0.05f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = 36.dp + navBottomInset,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item(key = "telegram_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(top = 8.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "返回",
                                tint = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                        ) {
                            Text(
                                text = "Telegram 通知机器人",
                                style = extraType.heroHeadline,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Bot 引导接入、自动识别会话与 14 类通知分项订阅",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // ── Card 1: Connection Status & Master Switch Card ──
                item(key = "telegram_status_card") {
                    PulseStaggeredEntrance(index = 0) {
                        TelegramStatusHeroCard(
                            uiState = uiState,
                            selectedCount = effectiveSelectedTypes.size,
                            totalCount = totalTypeCount,
                            onMasterToggle = { enabled ->
                                resolvedViewModel?.setTelegramEnabled(enabled)
                            },
                        )
                    }
                }

                // ── Card 1.5: Recent External Push Delivery Diagnostics Strip / Alert Card ──
                val diagnosticsModel = uiState.deliveryDiagnosticsCardModel
                if (diagnosticsModel.visible) {
                    item(key = "telegram_delivery_diagnostics_card") {
                        AlertDeliveryDiagnosticsCard(
                            model = diagnosticsModel,
                            onRetest = { resolvedViewModel?.retestDeliveryFromDiagnostics() },
                            onClearDiagnostics = { resolvedViewModel?.clearDeliveryDiagnostics() },
                        )
                    }
                }

                // ── Card 2: 24/7 VPS Telegram Cloud Monitor Hosting Status Card ──
                item(key = "telegram_cloud_status_card") {
                    PulseStaggeredEntrance(index = 1) {
                        TgCloudStatusCard(
                            model = uiState.cloudStatusCardModel,
                            onOpenWizard = { resolvedViewModel?.openCloudWizard() },
                            onSyncNow = { resolvedViewModel?.syncCloudNow() },
                            onCheckHealth = { resolvedViewModel?.checkCloudHealthNow(force = true) },
                            onOpenRestockMonitor = onOpenRestockMonitor,
                        )
                    }
                }

                // ── Card 3: Guided 3-Step Bot Setup Card ──
                item(key = "telegram_setup_card") {
                    PulseStaggeredEntrance(index = 2) {
                        TelegramSetupWizardCard(
                            uiState = uiState,
                            showToken = showBotToken,
                            onToggleShowToken = { showBotToken = !showBotToken },
                            advancedExpanded = advancedExpanded,
                            onToggleAdvancedExpanded = { advancedExpanded = !advancedExpanded },
                            onBotTokenChange = { resolvedViewModel?.onBotTokenChange(it) },
                            onPasteBotToken = {
                                val pasted = readClipboardText()
                                if (pasted != null) {
                                    resolvedViewModel?.onBotTokenChange(pasted)
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar("已粘贴 Bot Token")
                                    }
                                } else {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar("剪贴板暂无可粘贴的文本")
                                    }
                                }
                            },
                            onOpenBotFather = {
                                openExternalUrl(
                                    BOT_FATHER_URL,
                                    "无法打开 Telegram，请手动搜索 @BotFather 获取 Token",
                                )
                            },
                            onVerifyBot = { resolvedViewModel?.verifyBotToken() },
                            onOpenBotStart = { url ->
                                openExternalUrl(
                                    url,
                                    "无法拉起 Telegram，请直接访问 $url 发送 /start",
                                )
                            },
                            onChatIdChange = { resolvedViewModel?.onChatIdChange(it) },
                            onDetectChats = { resolvedViewModel?.detectChats() },
                            onSelectDetectedChat = { chat ->
                                resolvedViewModel?.selectDetectedChat(chat)
                                if ((chat.messageThreadId ?: 0L) > 0L) {
                                    advancedExpanded = true
                                }
                            },
                            onDisableNotificationChange = {
                                resolvedViewModel?.onDisableNotificationChange(it)
                            },
                            onMessageThreadIdChange = {
                                resolvedViewModel?.onMessageThreadIdChange(it)
                            },
                            onApiBaseUrlChange = {
                                resolvedViewModel?.onApiBaseUrlChange(it)
                            },
                            onSelectTestType = {
                                resolvedViewModel?.selectTestNotificationType(it)
                            },
                            onSaveConnection = {
                                resolvedViewModel?.saveConnectionConfig()
                            },
                            onSendTestNotification = {
                                resolvedViewModel?.sendTestNotification()
                            },
                        )
                    }
                }

                // ── Card 4: Notification Type Subscription Section ──
                item(key = "telegram_subscriptions_header") {
                    PulseStaggeredEntrance(index = 3) {
                        TelegramSubscriptionPresetsHeader(
                            selectedTypes = effectiveSelectedTypes,
                            totalCount = totalTypeCount,
                            onApplyPreset = { preset ->
                                resolvedViewModel?.applyNotificationPreset(preset)
                            },
                        )
                    }
                }

                items(
                    items = TelegramNotificationGroup.entries,
                    key = { group -> "telegram_group_${group.name}" },
                ) { group ->
                    val groupTypes = remember(group) {
                        TelegramNotificationType.entries.filter { it.group == group }
                    }
                    TelegramNotificationGroupCard(
                        group = group,
                        types = groupTypes,
                        selectedTypes = effectiveSelectedTypes,
                        executionBadgeFor = { type -> uiState.executionBadgeFor(type) },
                        onToggleGroupAll = { selectAll ->
                            resolvedViewModel?.setGroupNotificationSelected(group, selectAll)
                        },
                        onToggleType = { type ->
                            resolvedViewModel?.toggleNotificationType(type)
                        },
                    )
                }

                item(key = "telegram_background_note") {
                    TelegramBackgroundSourceNoteCard(
                        cloudHealthState = uiState.cloudStatusCardModel.healthState,
                    )
                }
            }
        }
    }

    val activeViewModel = resolvedViewModel
    if (activeViewModel != null && isCloudWizardOpen) {
        TgCloudWizardSheet(
            state = cloudWizardUiState,
            onDismiss = activeViewModel::dismissCloudWizard,
            onSelectServer = activeViewModel::selectCloudServer,
            onSwitchServerConnectionMode = { serverId, mode ->
                activeViewModel.switchCloudServerConnectionMode(serverId = serverId, mode = mode)
            },
            onProbeSelectedServer = activeViewModel::probeSelectedCloudServer,
            onOpenLiteSsh = {
                activeViewModel.dismissCloudWizard()
                onOpenLiteSsh()
            },
            onSelectPollingTier = activeViewModel::selectCloudPollingTier,
            onToggleSeekMailCloudOtp = activeViewModel::setCloudSeekMailOtpEnabled,
            onToggleInteractiveStatusCommand = activeViewModel::setCloudInteractiveStatusEnabled,
            onToggleManualCookieOverride = activeViewModel::setCloudUseManualCookieOverride,
            onManualCookieChange = activeViewModel::onCloudManualCookieChange,
            onPasteManualCookie = {
                val pasted = readClipboardText()
                if (pasted != null) {
                    activeViewModel.onCloudManualCookieChange(pasted)
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar("已粘贴 Cookie Header")
                    }
                } else {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar("剪贴板暂无可粘贴的文本")
                    }
                }
            },
            onManualUserAgentChange = activeViewModel::onCloudManualUserAgentChange,
            onOutboundProxyChange = activeViewModel::onCloudOutboundProxyChange,
            onToggleCredentialUploadConsent = activeViewModel::setCloudCredentialUploadConsent,
            onSendRemoteTestPush = activeViewModel::sendCloudRemoteTestPush,
            onConfirmDeployOrSync = activeViewModel::confirmDeployOrSyncCloudHost,
            onMigrateToServer = activeViewModel::migrateCloudHost,
            onUninstallAndWipe = { activeViewModel.uninstallAndDisableCloudHost() },
        )
    }
}

@Composable
private fun TelegramStatusHeroCard(
    uiState: TelegramBotUiState,
    selectedCount: Int,
    totalCount: Int,
    onMasterToggle: (Boolean) -> Unit,
) {
    val isDark = NodePulseThemeTokens.isDark
    val primary = MaterialTheme.colorScheme.primary
    val iconShape = RoundedCornerShape(13.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pulseHeroCard(
                accentColor = primary,
                shape = PulseArchitecturalShapes.ElevatedTile,
                elevation = PulseElevation.CardElevated,
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(iconShape)
                    .background(primary.copy(alpha = if (isDark) 0.22f else 0.14f))
                    .border(
                        width = 0.85.dp,
                        color = primary.copy(alpha = if (isDark) 0.38f else 0.24f),
                        shape = iconShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = null,
                    tint = primary,
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "Telegram Bot 推送",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                PulseAccentPill(
                    text = uiState.statusBadgeText,
                    icon = if (uiState.isEffectivelyEnabled) Icons.Rounded.CheckCircle else null,
                    containerColor = when {
                        uiState.isEffectivelyEnabled -> MaterialTheme.colorScheme.primaryContainer
                        uiState.isConfigured -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = when {
                        uiState.isEffectivelyEnabled -> MaterialTheme.colorScheme.onPrimaryContainer
                        uiState.isConfigured -> MaterialTheme.colorScheme.onSecondaryContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            Switch(
                checked = uiState.isEffectivelyEnabled,
                onCheckedChange = onMasterToggle,
                enabled = !uiState.isSavingConnection,
                thumbContent = if (uiState.isEffectivelyEnabled) {
                    {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(SwitchDefaults.IconSize),
                        )
                    }
                } else {
                    null
                },
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PulseAccentPill(
                text = "已选 $selectedCount / $totalCount 类通知",
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )

            val savedChatId = uiState.config.telegram.chatId.trim()
            if (savedChatId.isNotBlank()) {
                val targetLabel = uiState.config.telegram.chatTitle.trim().ifBlank { savedChatId }
                val threadSuffix = uiState.config.telegram.messageThreadId
                    ?.takeIf { it > 0L }
                    ?.let { " · #$it" }
                    .orEmpty()
                PulseAccentPill(
                    text = "目标：$targetLabel$threadSuffix",
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (uiState.hasUnsavedConnectionChanges) {
                PulseAccentPill(
                    text = "连接配置待保存",
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }

        AnimatedVisibility(
            visible = !uiState.connectionValidationError.isNullOrBlank(),
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f))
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
                    text = uiState.connectionValidationError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TelegramSetupWizardCard(
    uiState: TelegramBotUiState,
    showToken: Boolean,
    onToggleShowToken: () -> Unit,
    advancedExpanded: Boolean,
    onToggleAdvancedExpanded: () -> Unit,
    onBotTokenChange: (String) -> Unit,
    onPasteBotToken: () -> Unit,
    onOpenBotFather: () -> Unit,
    onVerifyBot: () -> Unit,
    onOpenBotStart: (String) -> Unit,
    onChatIdChange: (String) -> Unit,
    onDetectChats: () -> Unit,
    onSelectDetectedChat: (TelegramDetectedChat) -> Unit,
    onDisableNotificationChange: (Boolean) -> Unit,
    onMessageThreadIdChange: (String) -> Unit,
    onApiBaseUrlChange: (String) -> Unit,
    onSelectTestType: (TelegramNotificationType) -> Unit,
    onSaveConnection: () -> Unit,
    onSendTestNotification: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "三步完成 Bot 连接",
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // ── Step 1: Bot Token + getMe ──
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StepHeaderRow(
                    stepNumber = "1",
                    title = "填入并验证 Bot Token",
                    subtitle = "向 @BotFather 申请机器人令牌",
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.CodeBlock)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "在 Telegram 搜索 @BotFather 发送 /newbot 创建机器人后复制 Token。所有推送均使用独立无 Cookie 客户端。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onOpenBotFather,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "@BotFather",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                PulseTextField(
                    value = uiState.botTokenInput,
                    onValueChange = onBotTokenChange,
                    label = "Bot Token",
                    placeholder = "123456789:ABC-DEF1234ghIkl-zyx57W2v1u123ew11",
                    singleLine = true,
                    isError = uiState.verifyError != null ||
                        uiState.connectionValidationError?.contains("Token") == true,
                    visualTransformation = if (showToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = onPasteBotToken,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = "粘贴 Token",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            IconButton(
                                onClick = onToggleShowToken,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = if (showToken) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = if (showToken) "隐藏 Token" else "显示 Token",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onVerifyBot,
                        enabled = !uiState.isVerifyingBot,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        if (uiState.isVerifyingBot) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "验证中…",
                                maxLines = 1,
                                softWrap = false,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.VerifiedUser,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "验证 Token (getMe)",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    val startUrl = uiState.startBotDeepLinkUrl
                    if (startUrl != null) {
                        OutlinedButton(
                            onClick = { onOpenBotStart(startUrl) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "打开 Telegram 发送 /start",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                val verifiedProfile = uiState.verifiedProfile
                val botUsername = uiState.effectiveBotUsername
                if (verifiedProfile != null || botUsername.isNotBlank()) {
                    val chipText = when {
                        verifiedProfile != null && verifiedProfile.username.isNotBlank() ->
                            "@${verifiedProfile.username} (${verifiedProfile.displayName})"
                        verifiedProfile != null -> verifiedProfile.displayName
                        else -> "@$botUsername"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(PulseArchitecturalShapes.CodeBlock)
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(17.dp),
                        )
                        Text(
                            text = if (verifiedProfile != null) "已验证 Bot：$chipText" else "当前 Bot：$chipText",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (!uiState.verifyError.isNullOrBlank()) {
                    Text(
                        text = uiState.verifyError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            PulseGradientDivider()

            // ── Step 2: Chat ID + getUpdates auto-discovery ──
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StepHeaderRow(
                    stepNumber = "2",
                    title = "绑定目标会话 (Chat ID)",
                    subtitle = "支持私聊、群组、超级群组话题与公开频道",
                )

                PulseTextField(
                    value = uiState.chatIdInput,
                    onValueChange = onChatIdChange,
                    label = "目标 Chat ID / @频道用户名",
                    placeholder = "例如 123456789、-100xxxx 或 @my_channel",
                    supportingText = uiState.chatTitle.takeIf { it.isNotBlank() }?.let { "已选会话：$it" },
                    singleLine = true,
                    isError = uiState.connectionValidationError?.contains("Chat ID") == true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = onDetectChats,
                        enabled = !uiState.isDetectingChats,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        if (uiState.isDetectingChats) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "扫描会话中…",
                                maxLines = 1,
                                softWrap = false,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "自动获取会话 (getUpdates)",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (!uiState.detectChatsError.isNullOrBlank()) {
                    Text(
                        text = uiState.detectChatsError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (uiState.hasAttemptedChatDetection &&
                    uiState.detectedChats.isEmpty() &&
                    uiState.detectChatsError.isNullOrBlank()
                ) {
                    Text(
                        text = "未扫描到最近会话。请先点击上方「打开 Telegram 发送 /start」（或将 Bot 加入群组并发送一条消息），然后重新获取。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(PulseArchitecturalShapes.CodeBlock)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }

                if (uiState.detectedChats.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "检测到的会话（点击自动填入 Chat ID 与话题 ID）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        uiState.detectedChats.forEach { chat ->
                            val isSelected = uiState.chatIdInput.trim() == chat.chatId &&
                                uiState.messageThreadIdInput.trim() ==
                                (chat.messageThreadId?.takeIf { it > 0L }?.toString().orEmpty())
                            DetectedChatCard(
                                chat = chat,
                                selected = isSelected,
                                onClick = { onSelectDetectedChat(chat) },
                            )
                        }
                    }
                }
            }

            PulseGradientDivider()

            // ── Step 3: Collapsible Advanced Push Options ──
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PulseArchitecturalShapes.CodeBlock)
                        .clickable(role = Role.Button, onClick = onToggleAdvancedExpanded)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "高级推送选项",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "静默推送、群组话题 Thread ID、自定义反代地址",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (uiState.hasAdvancedOptionsConfigured && !advancedExpanded) {
                        PulseAccentPill(
                            text = "已配置",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Icon(
                        imageVector = if (advancedExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (advancedExpanded) "收起高级选项" else "展开高级选项",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }

                AnimatedVisibility(
                    visible = advancedExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(
                        modifier = Modifier.padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(PulseArchitecturalShapes.CodeBlock)
                                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                .clickable(role = Role.Switch) {
                                    onDisableNotificationChange(!uiState.disableNotification)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "静默无声推送 (disable_notification)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "送达时不触发 Telegram 提示音与震动",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = uiState.disableNotification,
                                onCheckedChange = onDisableNotificationChange,
                            )
                        }

                        PulseTextField(
                            value = uiState.messageThreadIdInput,
                            onValueChange = onMessageThreadIdChange,
                            label = "群组话题 Thread ID（可选）",
                            placeholder = "例如 42，用于 Forum 超级群组指定话题",
                            singleLine = true,
                            isError = uiState.connectionValidationError?.contains("Thread ID") == true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        PulseTextField(
                            value = uiState.apiBaseUrlInput,
                            onValueChange = onApiBaseUrlChange,
                            label = "自定义 Bot API 地址（可选反代）",
                            placeholder = TelegramForwardConfig.DEFAULT_API_BASE_URL,
                            supportingText = "留空默认使用官方接口；填写反代域名可用于无法直连 Telegram API 的网络环境",
                            singleLine = true,
                            isError = uiState.connectionValidationError?.contains("API 地址") == true ||
                                uiState.verifyError?.contains("API 地址") == true ||
                                uiState.detectChatsError?.contains("API 地址") == true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            PulseGradientDivider()

            // ── Save & Test Notification Section ──
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "测试通知样本类型",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    items(
                        items = TelegramNotificationType.entries,
                        key = { it.name },
                    ) { type ->
                        val selected = uiState.selectedTestType == type
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectTestType(type) },
                            label = {
                                Text(
                                    text = type.displayName,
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
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onSaveConnection,
                        enabled = !uiState.isSavingConnection,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        if (uiState.isSavingConnection) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "保存中…",
                                maxLines = 1,
                                softWrap = false,
                            )
                        } else {
                            Text(
                                text = "保存连接配置",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    FilledTonalButton(
                        onClick = onSendTestNotification,
                        enabled = !uiState.isSendingTest,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        if (uiState.isSendingTest) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "发送中…",
                                maxLines = 1,
                                softWrap = false,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "发送测试通知",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                uiState.lastTestResult?.let { result ->
                    TestDeliveryResultCard(
                        result = result,
                        sampleType = uiState.lastTestType,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepHeaderRow(
    stepNumber: String,
    title: String,
    subtitle: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stepNumber,
                style = MaterialTheme.typography.labelSmall.withTabularNumbers(),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DetectedChatCard(
    chat: TelegramDetectedChat,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        ext.cardBorder.copy(alpha = 0.75f)
    }
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .background(containerColor)
            .border(
                width = if (selected) 1.25.dp else 0.85.dp,
                color = borderColor,
                shape = PulseArchitecturalShapes.CodeBlock,
            )
            .pulseBouncyClickable(
                pressedScale = NodePulseMotion.chipPressScale,
                role = Role.Button,
                onClickLabel = "选择会话 ${chat.title}",
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = chat.title.ifBlank { chat.chatId },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            PulseAccentPill(
                text = formatTelegramChatTypeLabel(chat.chatType),
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "已选中",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "ID: ${chat.chatId}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace).withTabularNumbers(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (chat.username.isNotBlank()) {
                Text(
                    text = "@${chat.username.removePrefix("@")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
            chat.messageThreadId?.takeIf { it > 0L }?.let { threadId ->
                PulseAccentPill(
                    text = "话题 #$threadId",
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }

        if (chat.lastMessagePreview.isNotBlank()) {
            Text(
                text = "最近消息：${chat.lastMessagePreview}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TestDeliveryResultCard(
    result: ChannelDeliveryResult,
    sampleType: TelegramNotificationType?,
) {
    val containerColor = if (result.success) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f)
    }
    val contentColor = if (result.success) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.CodeBlock)
            .background(containerColor)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (result.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = if (result.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = buildString {
                if (sampleType != null) {
                    append("「${sampleType.displayName}」")
                }
                if (result.success) {
                    append("测试通知发送成功")
                    result.httpStatus?.let { append(" (HTTP $it)") }
                } else {
                    append("发送失败：")
                    append(result.errorMessage ?: "请检查配置、网络连接或反代地址")
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TelegramSubscriptionPresetsHeader(
    selectedTypes: Set<TelegramNotificationType>,
    totalCount: Int,
    onApplyPreset: (TelegramNotificationPreset) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "选择接收的通知类型",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            PulseAccentPill(
                text = "${selectedTypes.size} / $totalCount",
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TelegramNotificationPreset.entries.forEach { preset ->
                val isSelected = selectedTypes == preset.types
                FilterChip(
                    selected = isSelected,
                    onClick = { onApplyPreset(preset) },
                    label = {
                        Text(
                            text = "${preset.label} (${preset.types.size})",
                            style = MaterialTheme.typography.labelMedium.withTabularNumbers(),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = if (isSelected) {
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
                    colors = FilterChipDefaults.filterChipColors(),
                )
            }
        }
    }
}

@Composable
private fun TelegramNotificationGroupCard(
    group: TelegramNotificationGroup,
    types: List<TelegramNotificationType>,
    selectedTypes: Set<TelegramNotificationType>,
    executionBadgeFor: (TelegramNotificationType) -> TelegramTypeExecutionBadge,
    onToggleGroupAll: (Boolean) -> Unit,
    onToggleType: (TelegramNotificationType) -> Unit,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val selectedInGroup = types.count { it in selectedTypes }
    val allSelectedInGroup = types.isNotEmpty() && selectedInGroup == types.size

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pulseCard(
                shape = PulseArchitecturalShapes.ElevatedTile,
                elevation = PulseElevation.Card,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = iconForTelegramGroup(group),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = group.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    PulseAccentPill(
                        text = "$selectedInGroup/${types.size}",
                        containerColor = if (selectedInGroup > 0) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (selectedInGroup > 0) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Text(
                    text = group.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = { onToggleGroupAll(!allSelectedInGroup) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = if (allSelectedInGroup) "取消" else "全选",
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        types.forEachIndexed { index, type ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(0.6.dp)
                    .background(ext.cardBorder.copy(alpha = if (index == 0) 0.75f else 0.55f)),
            )

            val checked = type in selectedTypes
            TelegramNotificationTypeRow(
                type = type,
                checked = checked,
                executionBadge = executionBadgeFor(type),
                onCheckedChange = { onToggleType(type) },
            )
        }
    }
}

@Composable
private fun TelegramNotificationTypeRow(
    type: TelegramNotificationType,
    checked: Boolean,
    executionBadge: TelegramTypeExecutionBadge,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Switch) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                Text(
                    text = type.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TelegramExecutionModeMicroBadge(badge = executionBadge)
            }
            Text(
                text = type.description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!type.sensitiveHint.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .clip(PulseArchitecturalShapes.SmallChip)
                        .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = type.sensitiveHint.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }

        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            thumbContent = if (checked) {
                {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(SwitchDefaults.IconSize),
                    )
                }
            } else {
                null
            },
        )
    }
}

@Composable
private fun TelegramExecutionModeMicroBadge(
    badge: TelegramTypeExecutionBadge,
) {
    val ext = NodePulseThemeTokens.extendedColors
    val (containerColor, contentColor) = when (badge.tone) {
        TelegramTypeExecutionBadgeTone.CLOUD_ACTIVE ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer

        TelegramTypeExecutionBadgeTone.CLOUD_DEGRADED ->
            ext.drumstickContainer to ext.onDrumstickContainer

        TelegramTypeExecutionBadgeTone.INDEPENDENT_CLOUD ->
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer

        TelegramTypeExecutionBadgeTone.LOCAL_DIRECT ->
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer

        TelegramTypeExecutionBadgeTone.LOCAL_ONLY ->
            MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = Modifier
            .clip(PulseArchitecturalShapes.SmallChip)
            .background(containerColor)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = badge.label,
            style = NodePulseThemeTokens.extraTypography.microLabel,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TelegramBackgroundSourceNoteCard(
    cloudHealthState: TgCloudHealthState = TgCloudHealthState.UNCONFIGURED,
) {
    val bodyText = when (cloudHealthState) {
        TgCloudHealthState.HEALTHY ->
            "推送说明：当前已启用 VPS 7×24 云端守护，已订阅的社区互动、脉搏雷达、探针流量、资产续费/域名证书、海外促销、社区活动与可选 Seek 验证码由你的 VPS 独立直推 Telegram（无需打开 App、手机关机照常秒推）；手机本机仅负责在 VPS 失联时自动兜底，不重复推送。VPS 补货有货由独立补货云端/本机通道触发，SSH 测机完成由手机端即时直推。"

        TgCloudHealthState.PARTIAL_DEGRADED ->
            "推送说明：VPS 7×24 云端守护正常运行公开模块（无需打开 App、手机关机照常秒推）；仅因 Cookie 过期或机房 IP 验证而暂停的主站会话模块已自动切回本机兜底，待「同步续期」或配置出口代理后即可恢复全量云端直推。"

        TgCloudHealthState.OFFLINE_FALLBACK ->
            "推送说明：主托管 VPS 当前不可达，已自动回退本机 WorkManager 临时轮询兜底（受 Android 省电与 ≥15 分钟最小后台间隔限制）。VPS 恢复或切换新主机后，将自动恢复无需 App 在线的 7×24 秒推。"

        TgCloudHealthState.DEPLOYING,
        TgCloudHealthState.UNCONFIGURED,
        ->
            "推送说明：未开启 VPS 7×24 云端守护时，各类通知依赖手机前台或 Android WorkManager 后台轮询（划掉 App 或触发系统省电冻结后可能延迟/中断）。将轻量守护部署至你的常用 VPS 后，即可由 VPS 独立直推 Telegram——无需打开 App、手机关机照常秒推（VPS 补货采用独立补货云端，SSH 测机完成由手机即时直推）。"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(PulseArchitecturalShapes.EditorialCard)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp),
        )
        Text(
            text = bodyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun iconForTelegramGroup(group: TelegramNotificationGroup): ImageVector = when (group) {
    TelegramNotificationGroup.COMMUNITY -> Icons.Rounded.Forum
    TelegramNotificationGroup.RADAR -> Icons.Rounded.Radar
    TelegramNotificationGroup.FLEET -> Icons.Rounded.Dns
    TelegramNotificationGroup.DEALS_AND_TOOLS -> Icons.Rounded.Bolt
}

internal fun formatTelegramChatTypeLabel(chatType: String): String = when (chatType.lowercase()) {
    "private" -> "私聊"
    "group" -> "群组"
    "supergroup" -> "超级群组"
    "channel" -> "频道"
    else -> chatType.ifBlank { "会话" }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 960)
@Composable
private fun TelegramBotSettingsScreenLightPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.PAPER_LIGHT) {
        TelegramBotSettingsScreen(
            onBack = {},
            previewUiState = TelegramBotUiState(
                config = AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:ABC-DEF",
                        chatId = "-1001987654321",
                        botUsername = "anode_notify_bot",
                        chatTitle = "Anode Ops Group",
                        messageThreadId = 42L,
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = TelegramNotificationType.DEFAULT_ENABLED,
                    ),
                ),
                botTokenInput = "123456:ABC-DEF",
                chatIdInput = "-1001987654321",
                messageThreadIdInput = "42",
                botUsername = "anode_notify_bot",
                botDisplayName = "Anode Notifier",
                chatTitle = "Anode Ops Group",
                verifiedProfile = TelegramBotProfile(
                    botId = 123456L,
                    username = "anode_notify_bot",
                    displayName = "Anode Notifier",
                ),
                detectedChats = listOf(
                    TelegramDetectedChat(
                        chatId = "10086123",
                        title = "NodeSeeker",
                        chatType = "private",
                        username = "nodeseeker",
                        lastMessagePreview = "/start anode",
                    ),
                    TelegramDetectedChat(
                        chatId = "-1001987654321",
                        title = "Anode Ops Group",
                        chatType = "supergroup",
                        messageThreadId = 42L,
                        lastMessagePreview = "probe alerts topic",
                    ),
                ),
                lastTestResult = ChannelDeliveryResult(
                    channelName = "Telegram Bot",
                    success = true,
                    httpStatus = 200,
                ),
                lastTestType = TelegramNotificationType.FORUM_REPLY,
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
                    ),
                ),
                restockCloudSettings = CloudRestockHostSettings(
                    enabled = true,
                    hostedServerId = "srv-2",
                    hostedServerAliasSnapshot = "RackNerd-SJ",
                    healthState = CloudHostHealthState.HEALTHY,
                ),
            ),
        )
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 960)
@Composable
private fun TelegramBotSettingsScreenDarkPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.OBSIDIAN_DARK) {
        TelegramBotSettingsScreen(
            onBack = {},
            previewUiState = TelegramBotUiState(),
        )
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 960)
@Composable
private fun TelegramBotSettingsScreenAmoledDegradedPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.OBSIDIAN_DARK, purePitchAmoled = true) {
        TelegramBotSettingsScreen(
            onBack = {},
            previewUiState = TelegramBotUiState(
                config = AlertForwardingConfig(
                    enabled = true,
                    telegram = TelegramForwardConfig(
                        enabled = true,
                        botToken = "123456:ABC-DEF",
                        chatId = "10086123",
                        useCustomNotificationTypes = true,
                        selectedNotificationTypes = TelegramNotificationType.DEFAULT_ENABLED,
                    ),
                ),
                cloudState = TgCloudCoordinatorState(
                    settings = TgCloudHostSettings(
                        enabled = true,
                        hostedServerId = "srv-jp",
                        hostedServerAlias = "JP-Tokyo",
                        pollingTier = TgCloudPollingTier.FAST,
                        healthState = TgCloudHealthState.PARTIAL_DEGRADED,
                        keepAliveModeLabel = "systemd",
                    ),
                    moduleSnapshots = mapOf(
                        TgCloudModuleId.INBOX to TgCloudModuleRuntimeSnapshot(
                            moduleId = TgCloudModuleId.INBOX,
                            status = TgCloudModuleStatus.PAUSED_CF_CHALLENGE,
                        ),
                    ),
                ),
            ),
        )
    }
}
