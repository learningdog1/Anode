@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.restock

import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.HourglassBottom
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodeseek.app.data.restock.MerchantLinkDetector
import com.nodeseek.app.data.restock.StockPageAnalyzer
import com.nodeseek.app.domain.restock.MerchantPanelType
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.RestockStockStatus
import com.nodeseek.app.domain.restock.RestockWatchDraft
import com.nodeseek.app.domain.restock.RestockWatchItem
import com.nodeseek.app.domain.restock.StockAnalysisResult
import com.nodeseek.app.ui.components.PulseTextField
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseAccentPill
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.pulseCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.UUID

internal val RESTOCK_POLL_INTERVAL_OPTIONS = listOf(1, 2, 5, 10, 15, 30, 60)

internal data class RestockUrlValidationResult(
    val isValid: Boolean,
    val resolvedUrl: String = "",
    val errorMessage: String? = null,
)

/**
 * Shared strict URL validator for restock watch quick-add, add/edit sheet save, and probe actions.
 * Rejects blank strings, embedded whitespace/newlines, non-http(s) schemes, and missing/malformed hosts.
 */
internal fun validateRestockWatchUrl(rawInput: String): RestockUrlValidationResult {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) {
        return RestockUrlValidationResult(
            isValid = false,
            errorMessage = "请先输入或粘贴商品链接",
        )
    }
    if (trimmed.any { it.isWhitespace() }) {
        return RestockUrlValidationResult(
            isValid = false,
            errorMessage = "链接中不能包含空格或换行，请仅保留商品网址",
        )
    }
    val resolved = MerchantLinkDetector.resolveOrderUrl(trimmed)
    val uri = runCatching { URI(resolved) }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    val host = uri?.host?.trim().orEmpty()
    val hasValidHost = host.isNotEmpty() &&
        !host.contains("..") &&
        !host.startsWith('.') &&
        !host.endsWith('.') &&
        (host.contains('.') || host.equals("localhost", ignoreCase = true) || host.startsWith("["))
    if ((scheme != "http" && scheme != "https") || !hasValidHost) {
        return RestockUrlValidationResult(
            isValid = false,
            resolvedUrl = resolved,
            errorMessage = "请输入有效的 http:// 或 https:// 商品链接（需包含完整域名）",
        )
    }
    return RestockUrlValidationResult(
        isValid = true,
        resolvedUrl = resolved,
    )
}

/**
 * Formats an order URL compactly as `host/path?query` without repeating the host or scheme.
 */
internal fun formatCompactOrderUrl(resolvedUrl: String): String {
    val trimmed = resolvedUrl.trim()
    if (trimmed.isEmpty()) return ""
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
    val host = uri.host?.trim()?.removePrefix("www.")?.takeIf { it.isNotEmpty() } ?: return trimmed
    val portSuffix = if (uri.port > 0 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
    val path = uri.rawPath.orEmpty().trimEnd('/')
    val query = uri.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
    return "$host$portSuffix$path$query"
}

/**
 * Reusable Material 3 Expressive bottom sheet for adding or editing a VPS restock watch item.
 *
 * Designed so it can be invoked from [RestockMonitorScreen], on long-press of merchant product
 * links in `TopicDetailScreen`, and from Black Friday / Overseas deal cards.
 */
@Composable
fun AddRestockWatchBottomSheet(
    onDismiss: () -> Unit,
    onSave: (RestockWatchDraft) -> Unit,
    initialUrl: String = "",
    initialTitle: String = "",
    initialPriceHint: String = "",
    sourceTopicId: Long? = null,
    editingItem: RestockWatchItem? = null,
    defaultPollIntervalMinutes: Int = RestockWatchItem.DEFAULT_POLL_INTERVAL_MINUTES,
    onProbeUrl: (suspend (url: String, customInStockKeyword: String, customOutOfStockKeyword: String) -> StockAnalysisResult)? = null,
    isCloudHosted: Boolean = false,
    defaultPollIntervalSeconds: Int = RestockWatchItem.clampPollInterval(defaultPollIntervalMinutes) * 60,
    onSaveWithProbe: ((draft: RestockWatchDraft, probeResult: StockAnalysisResult?) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val fallbackAnalyzer = remember(onProbeUrl == null) {
        if (onProbeUrl == null) StockPageAnalyzer() else null
    }
    val ext = NodePulseThemeTokens.extendedColors

    var urlText by rememberSaveable(editingItem?.id, initialUrl) {
        mutableStateOf(editingItem?.rawUrl ?: initialUrl)
    }
    var titleText by rememberSaveable(editingItem?.id, initialTitle) {
        mutableStateOf(editingItem?.title ?: initialTitle)
    }
    var priceHintText by rememberSaveable(editingItem?.id, initialPriceHint) {
        mutableStateOf(editingItem?.priceHint ?: initialPriceHint)
    }
    var selectedPanel by rememberSaveable(editingItem?.id) {
        mutableStateOf<MerchantPanelType?>(editingItem?.panelType)
    }
    var pollIntervalSeconds by rememberSaveable(editingItem?.id) {
        mutableIntStateOf(
            RestockWatchItem.clampPollIntervalSeconds(
                seconds = editingItem?.effectivePollIntervalSeconds ?: defaultPollIntervalSeconds,
                allowSubMinute = isCloudHosted,
            ),
        )
    }
    LaunchedEffect(isCloudHosted) {
        if (!isCloudHosted && pollIntervalSeconds < RestockWatchItem.MIN_LOCAL_POLL_INTERVAL_SECONDS) {
            pollIntervalSeconds = RestockWatchItem.MIN_LOCAL_POLL_INTERVAL_SECONDS
        }
    }
    var customInStockKeyword by rememberSaveable(editingItem?.id) {
        mutableStateOf(editingItem?.customInStockKeyword.orEmpty())
    }
    var customOutOfStockKeyword by rememberSaveable(editingItem?.id) {
        mutableStateOf(editingItem?.customOutOfStockKeyword.orEmpty())
    }
    var showAdvancedKeywords by rememberSaveable(editingItem?.id) {
        mutableStateOf(
            editingItem != null && (
                editingItem.customInStockKeyword.isNotBlank() ||
                    editingItem.customOutOfStockKeyword.isNotBlank()
                ),
        )
    }
    var isProbing by remember(editingItem?.id) { mutableStateOf(false) }
    var probeResult by remember(editingItem?.id) { mutableStateOf<StockAnalysisResult?>(null) }
    var urlError by remember(editingItem?.id) { mutableStateOf<String?>(null) }
    var isSubmitting by remember(editingItem?.id) { mutableStateOf(false) }
    var probeGeneration by remember(editingItem?.id) { mutableLongStateOf(0L) }
    var activeProbeJob by remember(editingItem?.id) { mutableStateOf<Job?>(null) }

    val invalidatePendingProbe: () -> Unit = {
        activeProbeJob?.cancel()
        activeProbeJob = null
        probeGeneration += 1L
        isProbing = false
        probeResult = null
    }

    val resolvedPreviewUrl = remember(urlText) {
        MerchantLinkDetector.resolveOrderUrl(urlText)
    }
    val wasUnwrapped = remember(urlText, resolvedPreviewUrl) {
        urlText.trim().isNotEmpty() &&
            resolvedPreviewUrl.isNotEmpty() &&
            !resolvedPreviewUrl.equals(urlText.trim(), ignoreCase = true)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = PulseArchitecturalShapes.BottomSheetTop,
        containerColor = ext.cardSurfaceElevated,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(PulseArchitecturalShapes.MediumBadge)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Radar,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (editingItem != null) "编辑补货监控" else "添加补货监控",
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
                        text = "自动识别 WHMCS / SolusVM / HostBill / VirtFusion 与缺货状态",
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.CodeBlock)
                    .background(ext.drumstickContainer.copy(alpha = 0.72f))
                    .border(
                        width = 0.85.dp,
                        color = ext.drumstickGoldEnd.copy(alpha = 0.42f),
                        shape = PulseArchitecturalShapes.CodeBlock,
                    )
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Science,
                    contentDescription = null,
                    tint = ext.onDrumstickContainer,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(15.dp),
                )
                Text(
                    text = "实验性功能（Beta）：商家模板与反爬规则差异较大，可能出现误判或漏报。建议先点「测试检测」核验，并为关键商品展开下方高级规则配置自定义关键词。",
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.onDrumstickContainer.copy(alpha = 0.92f),
                )
            }

            if (sourceTopicId != null && sourceTopicId > 0L) {
                Row(
                    modifier = Modifier
                        .clip(PulseArchitecturalShapes.SmallChip)
                        .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Forum,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "来源帖子 #$sourceTopicId",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            // Product URL input + 1-click Probe
            PulseTextField(
                value = urlText,
                onValueChange = {
                    urlText = it
                    urlError = null
                    invalidatePendingProbe()
                },
                modifier = Modifier.fillMaxWidth(),
                label = "商品 / 下单页链接",
                placeholder = "https://my.merchant.com/cart.php?a=add&pid=123",
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                ),
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Link,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                trailingIcon = {
                    if (urlText.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                urlText = ""
                                urlError = null
                                invalidatePendingProbe()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空链接",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        IconButton(
                            onClick = {
                                val pasted = readSheetClipboardText(context)?.trim().orEmpty()
                                if (pasted.isNotEmpty()) {
                                    urlText = pasted
                                    urlError = null
                                    invalidatePendingProbe()
                                } else {
                                    urlError = "剪贴板暂无可用链接"
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentPaste,
                                contentDescription = "粘贴剪贴板",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                isError = urlError != null,
                supportingContent = when {
                    urlError != null -> {
                        { Text(urlError!!) }
                    }
                    wasUnwrapped -> {
                        {
                            Text(
                                text = "已自动解包直达链接：$resolvedPreviewUrl",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    else -> null
                },
                singleLine = true,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = {
                        val trimmed = urlText.trim()
                        val validation = validateRestockWatchUrl(trimmed)
                        if (!validation.isValid) {
                            urlError = validation.errorMessage
                            return@FilledTonalButton
                        }
                        val capturedInKw = customInStockKeyword.trim()
                        val capturedOutKw = customOutOfStockKeyword.trim()
                        activeProbeJob?.cancel()
                        val currentGen = probeGeneration + 1L
                        probeGeneration = currentGen
                        activeProbeJob = coroutineScope.launch {
                            isProbing = true
                            urlError = null
                            try {
                                val result = if (onProbeUrl != null) {
                                    onProbeUrl(trimmed, capturedInKw, capturedOutKw)
                                } else {
                                    (fallbackAnalyzer ?: StockPageAnalyzer()).analyzeUrl(
                                        rawUrl = trimmed,
                                        customInStockKeyword = capturedInKw,
                                        customOutOfStockKeyword = capturedOutKw,
                                    )
                                }
                                if (probeGeneration != currentGen) return@launch
                                probeResult = result
                                if (titleText.isBlank() && result.detectedTitle.isNotBlank()) {
                                    titleText = result.detectedTitle
                                }
                                if (priceHintText.isBlank() && result.detectedPriceHint.isNotBlank()) {
                                    priceHintText = result.detectedPriceHint
                                }
                                if (selectedPanel == null && result.panelType != MerchantPanelType.GENERIC) {
                                    selectedPanel = result.panelType
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (error: Throwable) {
                                if (probeGeneration != currentGen) return@launch
                                probeResult = StockAnalysisResult(
                                    rawUrl = trimmed,
                                    resolvedOrderUrl = validation.resolvedUrl,
                                    finalUrl = validation.resolvedUrl,
                                    panelType = MerchantLinkDetector.inferPanelTypeFromUrl(validation.resolvedUrl),
                                    stockStatus = RestockStockStatus.CHECK_ERROR,
                                    matchedSignal = "检测异常",
                                    errorMessage = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "页面探测失败，请稍后重试",
                                    isTransientNetworkError = true,
                                )
                            } finally {
                                if (probeGeneration == currentGen) {
                                    isProbing = false
                                }
                            }
                        }
                    },
                    enabled = !isProbing && !isSubmitting,
                    shape = PulseArchitecturalShapes.MediumBadge,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                ) {
                    if (isProbing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "正在探测…",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Science,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "测试检测",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Text(
                    text = "一键探测面板类型、标题价格与当前库存",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }

            AnimatedVisibility(
                visible = probeResult != null,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                probeResult?.let { result ->
                    StockProbePreviewCard(result = result)
                }
            }

            // Title & Price inputs
            PulseTextField(
                value = titleText,
                onValueChange = { titleText = it },
                modifier = Modifier.fillMaxWidth(),
                label = "商品名称（留空自动提取）",
                placeholder = "例如：RackNerd 2C2G 年付特惠款",
                singleLine = true,
            )

            PulseTextField(
                value = priceHintText,
                onValueChange = { priceHintText = it },
                modifier = Modifier.fillMaxWidth(),
                label = "参考价格（可选）",
                placeholder = "例如：$10.98/年 或 ¥99/年",
                singleLine = true,
            )

            // Panel type selector
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "商城面板类型",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterChip(
                        selected = selectedPanel == null,
                        onClick = { selectedPanel = null },
                        label = { Text("自动识别") },
                    )
                    MerchantPanelType.entries.forEach { panel ->
                        FilterChip(
                            selected = selectedPanel == panel,
                            onClick = { selectedPanel = panel },
                            label = { Text(panel.displayName) },
                        )
                    }
                }
            }

            // Poll interval chips (unlocks 30s when VPS cloud-hosted)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = if (isCloudHosted) {
                            "云端巡检间隔（${formatRestockIntervalChinese(pollIntervalSeconds)}）"
                        } else {
                            "前台轮询间隔（${formatRestockIntervalChinese(pollIntervalSeconds)}）"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                RestockIntervalSecondsSelector(
                    selectedSeconds = pollIntervalSeconds,
                    isCloudHosted = isCloudHosted,
                    onSelectSeconds = { pollIntervalSeconds = it },
                )
            }

            PulseGradientDivider()

            // Collapsible custom keyword override section
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PulseArchitecturalShapes.SmallChip)
                    .clickable { showAdvancedKeywords = !showAdvancedKeywords }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "自定义关键词覆盖（可选）",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (showAdvancedKeywords) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(
                visible = showAdvancedKeywords,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PulseTextField(
                        value = customInStockKeyword,
                        onValueChange = {
                            customInStockKeyword = it
                            invalidatePendingProbe()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = "自定义有货关键词（逗号分隔）",
                        placeholder = "例如：Order Now, 立即下单, 现货",
                        singleLine = true,
                    )
                    PulseTextField(
                        value = customOutOfStockKeyword,
                        onValueChange = {
                            customOutOfStockKeyword = it
                            invalidatePendingProbe()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = "自定义缺货关键词（逗号分隔）",
                        placeholder = "例如：Out of Stock, 已售罄, 补货中",
                        supportingText = "多个关键词用逗号分隔，不区分大小写；同时命中时缺货词优先",
                        singleLine = true,
                    )
                }
            }

            // Confirm button
            Button(
                onClick = {
                    if (isSubmitting) return@Button
                    val trimmed = urlText.trim()
                    val validation = validateRestockWatchUrl(trimmed)
                    if (!validation.isValid) {
                        urlError = validation.errorMessage
                        return@Button
                    }
                    isSubmitting = true
                    val resolved = validation.resolvedUrl
                    val currentProbe = probeResult
                    val finalPanel = selectedPanel
                        ?: currentProbe?.panelType
                        ?: MerchantLinkDetector.inferPanelTypeFromUrl(resolved)
                    val finalTitle = titleText.trim()
                        .ifBlank { currentProbe?.detectedTitle.orEmpty() }
                        .ifBlank {
                            runCatching { URI(resolved).host }.getOrNull()
                                ?.removePrefix("www.")
                                ?.takeIf { it.isNotBlank() }
                                ?.let { "$it VPS" }
                                ?: "VPS 商品监控"
                        }

                    val targetChangedWithoutProbe = editingItem != null && currentProbe == null && (
                        !resolved.equals(editingItem.resolvedOrderUrl, ignoreCase = true) ||
                            customInStockKeyword.trim() != editingItem.customInStockKeyword ||
                            customOutOfStockKeyword.trim() != editingItem.customOutOfStockKeyword
                        )
                    val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                        seconds = pollIntervalSeconds,
                        allowSubMinute = isCloudHosted,
                    )
                    val draft = RestockWatchDraft(
                        rawUrl = trimmed,
                        title = finalTitle,
                        panelType = finalPanel,
                        priceHint = priceHintText.trim().ifBlank { currentProbe?.detectedPriceHint.orEmpty() },
                        customInStockKeyword = customInStockKeyword.trim(),
                        customOutOfStockKeyword = customOutOfStockKeyword.trim(),
                        pollIntervalMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds),
                        isEnabled = editingItem?.isEnabled ?: true,
                        sourceTopicId = sourceTopicId ?: editingItem?.sourceTopicId,
                        initialStockStatus = when {
                            currentProbe != null -> currentProbe.stockStatus
                            targetChangedWithoutProbe -> RestockStockStatus.UNKNOWN
                            else -> editingItem?.stockStatus ?: RestockStockStatus.UNKNOWN
                        },
                        initialEvidenceSummary = when {
                            currentProbe != null -> currentProbe.matchedSignal
                            targetChangedWithoutProbe -> ""
                            else -> editingItem?.lastEvidenceSummary.orEmpty()
                        },
                        editingId = editingItem?.id,
                        pollIntervalSeconds = clampedSeconds,
                        hasFreshProbe = currentProbe != null,
                        initialErrorMessage = currentProbe?.errorMessage,
                    )
                    if (onSaveWithProbe != null) {
                        onSaveWithProbe(draft, currentProbe)
                    } else {
                        onSave(draft)
                    }
                },
                enabled = !isSubmitting,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = PulseArchitecturalShapes.MediumBadge,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (editingItem != null) "保存监控设置" else "开始蹲守补货",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Convenience wrapper for `@integrator` call sites (such as `TopicDetailScreen` long-press menus
 * and Black Friday / Overseas deal cards) that directly saves into [repository] and triggers an
 * initial check through [controller].
 */
@Composable
fun AddRestockWatchBottomSheet(
    repository: RestockRepository,
    controller: RestockMonitorController,
    onDismiss: () -> Unit,
    initialUrl: String = "",
    initialTitle: String = "",
    initialPriceHint: String = "",
    sourceTopicId: Long? = null,
    onWatchSaved: (RestockWatchItem) -> Unit = {},
) {
    val settings by repository.settingsFlow.collectAsStateWithLifecycle()
    val isCloudHosted = settings.cloudHost.enabled
    val defaultSeconds = RestockWatchItem.clampPollInterval(settings.defaultPollIntervalMinutes) * 60
    val coroutineScope = rememberCoroutineScope()
    var isSaving by remember { mutableStateOf(false) }
    AddRestockWatchBottomSheet(
        onDismiss = onDismiss,
        initialUrl = initialUrl,
        initialTitle = initialTitle,
        initialPriceHint = initialPriceHint,
        sourceTopicId = sourceTopicId,
        defaultPollIntervalMinutes = settings.defaultPollIntervalMinutes,
        isCloudHosted = isCloudHosted,
        defaultPollIntervalSeconds = defaultSeconds,
        onProbeUrl = { url, inKw, outKw ->
            controller.probeUrl(
                rawUrl = url,
                customInStockKeyword = inKw,
                customOutOfStockKeyword = outKw,
            )
        },
        onSave = {},
        onSaveWithProbe = { draft, probe ->
            if (!isSaving) {
                isSaving = true
                coroutineScope.launch {
                    val saved = withContext(NonCancellable) {
                        val now = System.currentTimeMillis()
                        val resolved = MerchantLinkDetector.resolveOrderUrl(draft.rawUrl)
                        val clampedSeconds = RestockWatchItem.clampPollIntervalSeconds(
                            seconds = draft.effectivePollIntervalSeconds,
                            allowSubMinute = isCloudHosted,
                        )
                        val isProbeError = draft.initialStockStatus == RestockStockStatus.CHECK_ERROR
                        val errorMsg = if (isProbeError) {
                            probe?.errorMessage?.trim()?.takeIf { it.isNotEmpty() }
                                ?: draft.initialEvidenceSummary.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                        val item = RestockWatchItem(
                            id = UUID.randomUUID().toString(),
                            title = draft.title,
                            rawUrl = draft.rawUrl,
                            resolvedOrderUrl = resolved,
                            panelType = draft.panelType ?: MerchantLinkDetector.inferPanelTypeFromUrl(resolved),
                            priceHint = draft.priceHint,
                            customInStockKeyword = draft.customInStockKeyword,
                            customOutOfStockKeyword = draft.customOutOfStockKeyword,
                            pollIntervalMinutes = RestockWatchItem.minutesFromSeconds(clampedSeconds),
                            isEnabled = true,
                            stockStatus = draft.initialStockStatus,
                            lastCheckedEpochMillis = if (draft.initialStockStatus != RestockStockStatus.UNKNOWN) now else 0L,
                            consecutiveErrors = if (isProbeError) 1 else 0,
                            lastErrorMessage = errorMsg,
                            lastEvidenceSummary = draft.initialEvidenceSummary,
                            sourceTopicId = draft.sourceTopicId,
                            createdAtEpochMillis = now,
                            alertWaveArmed = draft.initialStockStatus == RestockStockStatus.OUT_OF_STOCK,
                            pollIntervalSeconds = clampedSeconds,
                            targetModifiedAtEpochMillis = now,
                        )
                        val persisted = repository.addOrUpdateWatch(item)
                        if (probe == null || draft.initialStockStatus == RestockStockStatus.UNKNOWN) {
                            controller.triggerCheckSingle(persisted.id)
                        }
                        persisted
                    }
                    onWatchSaved(saved)
                    onDismiss()
                }
            }
        },
    )
}

@Composable
internal fun StockProbePreviewCard(
    result: StockAnalysisResult,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .pulseCard(shape = PulseArchitecturalShapes.MediumBadge)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            RestockStatusPill(status = result.stockStatus)
            PanelTypeBadge(panelType = result.panelType)
            if (result.detectedPriceHint.isNotBlank()) {
                PriceHintBadge(priceHint = result.detectedPriceHint)
            }
            if (result.usedFlareSolverr) {
                Row(
                    modifier = Modifier
                        .clip(PulseArchitecturalShapes.SmallChip)
                        .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = "CF 已解盾",
                        style = NodePulseThemeTokens.extraTypography.microLabel,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                    )
                }
            }
        }
        if (result.detectedTitle.isNotBlank()) {
            Text(
                text = result.detectedTitle,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val detail = result.errorMessage ?: result.matchedSignal
        if (detail.isNotBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = if (result.stockStatus == RestockStockStatus.CHECK_ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        if (result.stockStatus == RestockStockStatus.UNKNOWN) {
            Text(
                text = "未命中默认库存关键词，可展开下方「自定义关键词覆盖」指定该页面的有货/缺货文本。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun readSheetClipboardText(context: Context): String? {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

internal data class RestockStatusColors(
    val container: Color,
    val content: Color,
    val border: Color,
    val icon: ImageVector,
)

@Composable
internal fun restockStatusAccentColor(status: RestockStockStatus): Color = when (status) {
    RestockStockStatus.IN_STOCK -> MaterialTheme.colorScheme.primary
    RestockStockStatus.OUT_OF_STOCK -> MaterialTheme.colorScheme.onSurfaceVariant
    RestockStockStatus.CHECK_ERROR -> MaterialTheme.colorScheme.error
    RestockStockStatus.UNKNOWN -> MaterialTheme.colorScheme.outline
}

@Composable
internal fun rememberRestockStatusColors(status: RestockStockStatus): RestockStatusColors = when (status) {
    RestockStockStatus.IN_STOCK -> RestockStatusColors(
        container = MaterialTheme.colorScheme.primaryContainer,
        content = MaterialTheme.colorScheme.onPrimaryContainer,
        border = MaterialTheme.colorScheme.primary.copy(alpha = 0.30f),
        icon = Icons.Rounded.CheckCircle,
    )
    RestockStockStatus.OUT_OF_STOCK -> RestockStatusColors(
        container = MaterialTheme.colorScheme.surfaceContainerHigh,
        content = MaterialTheme.colorScheme.onSurfaceVariant,
        border = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        icon = Icons.Rounded.HourglassBottom,
    )
    RestockStockStatus.CHECK_ERROR -> RestockStatusColors(
        container = MaterialTheme.colorScheme.errorContainer,
        content = MaterialTheme.colorScheme.onErrorContainer,
        border = MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
        icon = Icons.Rounded.ErrorOutline,
    )
    RestockStockStatus.UNKNOWN -> RestockStatusColors(
        container = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.62f),
        content = MaterialTheme.colorScheme.onSecondaryContainer,
        border = MaterialTheme.colorScheme.secondary.copy(alpha = 0.28f),
        icon = Icons.Rounded.Schedule,
    )
}

@Composable
fun RestockStatusPill(
    status: RestockStockStatus,
    modifier: Modifier = Modifier,
) {
    val colors = rememberRestockStatusColors(status)
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(colors.container)
            .border(width = 0.8.dp, color = colors.border, shape = CircleShape)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = colors.icon,
            contentDescription = null,
            tint = colors.content,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = status.displayName,
            style = NodePulseThemeTokens.extraTypography.microLabel,
            color = colors.content,
            maxLines = 1,
        )
    }
}

@Composable
internal fun PanelTypeBadge(
    panelType: MerchantPanelType,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    Row(
        modifier = modifier
            .clip(PulseArchitecturalShapes.SmallChip)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 0.75.dp,
                color = ext.cardBorder,
                shape = PulseArchitecturalShapes.SmallChip,
            )
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = panelType.displayName,
            style = NodePulseThemeTokens.extraTypography.microLabel,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
internal fun PriceHintBadge(
    priceHint: String,
    modifier: Modifier = Modifier,
) {
    val ext = NodePulseThemeTokens.extendedColors
    Row(
        modifier = modifier
            .clip(PulseArchitecturalShapes.SmallChip)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 0.75.dp,
                color = ext.cardBorder,
                shape = PulseArchitecturalShapes.SmallChip,
            )
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = priceHint,
            style = NodePulseThemeTokens.extraTypography.microLabel.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
