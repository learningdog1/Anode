@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.valuation

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nodeseek.app.di.LocalAppContainer
import com.nodeseek.app.domain.repository.ImageHostRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.valuation.TradeMarketReferenceState
import com.nodeseek.app.domain.valuation.VpsValuationResult
import com.nodeseek.app.ui.theme.NodePulseMotion
import com.nodeseek.app.ui.theme.NodePulseThemeTokens
import com.nodeseek.app.ui.theme.PulseArchitecturalShapes
import com.nodeseek.app.ui.theme.PulseBrushes
import com.nodeseek.app.ui.theme.PulseElevation
import com.nodeseek.app.ui.theme.PulseGradientDivider
import com.nodeseek.app.ui.theme.pulseBouncyClickable
import com.nodeseek.app.ui.topic.NodeImageApiKeySetupDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interactive Modal Bottom Sheet for previewing, theming, saving, sharing, and uploading a
 * high-DPI VPS Valuation / Market Reference Card PNG to NodeImage for forum replies or posts.
 */
@Composable
fun ValuationCardPreviewSheet(
    onCardUploaded: (markdownEmbed: String, imageUrl: String) -> Unit,
    onDismiss: () -> Unit,
    valuationResult: VpsValuationResult? = null,
    fxSourceNote: String = "参考汇率",
    marketReference: TradeMarketReferenceState? = null,
    topicTitleHint: String? = null,
    primaryActionLabel: String = "上传图片并回帖",
    initialTheme: ValuationCardTheme? = null,
    initialIncludeMarket: Boolean = true,
    initialIncludeSamples: Boolean = valuationResult == null,
    onFeedbackMessage: ((String) -> Unit)? = null,
    onBeforeUploadCheck: (() -> Boolean)? = null,
    imageHostRepository: ImageHostRepository? = if (LocalInspectionMode.current) {
        null
    } else {
        LocalAppContainer.current.imageHostRepository
    },
    settingsRepository: SettingsRepository? = if (LocalInspectionMode.current) {
        null
    } else {
        LocalAppContainer.current.settingsRepository
    },
) {
    val context = LocalContext.current
    val isAppDark = NodePulseThemeTokens.isDark
    val isInspection = LocalInspectionMode.current
    val ext = NodePulseThemeTokens.extendedColors
    val coroutineScope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val maxSheetHeight = (LocalConfiguration.current.screenHeightDp * 0.90f).dp.coerceAtLeast(420.dp)

    val hasMarketData = remember(marketReference) {
        AndroidValuationCardImageGenerator.hasRenderableMarketData(marketReference)
    }
    val hasMarketSamples = remember(marketReference) {
        val dist = marketReference?.distribution
        dist != null && (dist.observations.isNotEmpty() || dist.askOnlyObservations.isNotEmpty())
    }

    var selectedThemeName by rememberSaveable {
        mutableStateOf(
            (initialTheme ?: if (isAppDark) ValuationCardTheme.DARK else ValuationCardTheme.LIGHT).name,
        )
    }
    val selectedTheme = remember(selectedThemeName) { ValuationCardTheme.valueOf(selectedThemeName) }
    var includeMarket by rememberSaveable { mutableStateOf(initialIncludeMarket) }
    var includeSamples by rememberSaveable { mutableStateOf(initialIncludeSamples) }

    var isUploading by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var uploadError by remember { mutableStateOf<String?>(null) }
    var showApiKeyDialog by remember { mutableStateOf(false) }

    val uploadCoordinator = remember(imageHostRepository) {
        imageHostRepository?.let { ValuationCardUploadCoordinator(imageHostRepository = it) }
    }

    val cardRequest = remember(
        valuationResult,
        fxSourceNote,
        marketReference,
        hasMarketData,
        includeMarket,
        includeSamples,
        selectedTheme,
        topicTitleHint,
    ) {
        ValuationReferenceCardRequest(
            valuationResult = valuationResult,
            fxSourceNote = fxSourceNote,
            marketReference = marketReference,
            includeMarketReference = valuationResult == null || (hasMarketData && includeMarket),
            includeMarketSamples = hasMarketSamples && includeSamples && (valuationResult == null || includeMarket),
            theme = selectedTheme,
            topicTitleHint = topicTitleHint,
        )
    }

    val hasRenderableCard = remember(cardRequest) {
        AndroidValuationCardImageGenerator.buildPresentation(cardRequest) != null
    }

    fun launchUpload(skipKeyCheck: Boolean = false) {
        val coordinator = uploadCoordinator
        if (coordinator == null) {
            uploadError = "当前环境暂不支持图床上传"
            return
        }
        if (onBeforeUploadCheck != null && !onBeforeUploadCheck()) {
            return
        }
        if (!skipKeyCheck) {
            val configuredKey = settingsRepository?.settings?.value?.nodeImageApiKey?.trim().orEmpty()
            if (settingsRepository != null && configuredKey.isEmpty()) {
                showApiKeyDialog = true
                return
            }
        }
        coroutineScope.launch {
            isUploading = true
            uploadError = null
            try {
                val result = coordinator.renderAndUpload(cardRequest)
                result.fold(
                    onSuccess = { uploaded ->
                        isUploading = false
                        onFeedbackMessage?.invoke(
                            if (uploaded.fromCache) "已复用已上传的估值参考卡片" else "估值参考卡片已上传至 NodeImage",
                        )
                        onCardUploaded(uploaded.markdownEmbed, uploaded.imageUrl)
                    },
                    onFailure = { err ->
                        isUploading = false
                        uploadError = err.message?.takeIf { it.isNotBlank() } ?: "卡片上传失败，请检查网络或图床密钥"
                    },
                )
            } catch (ce: CancellationException) {
                isUploading = false
                throw ce
            } catch (t: Throwable) {
                isUploading = false
                uploadError = t.message?.takeIf { it.isNotBlank() } ?: "生成或上传估值卡片失败"
            }
        }
    }

    val sheetContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // ── Header ────────────────────────────────────────────────────────
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(PulseArchitecturalShapes.MediumBadge)
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .border(
                            width = 0.9.dp,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
                            shape = PulseArchitecturalShapes.MediumBadge,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(20.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (valuationResult == null) "同款市场参考卡片" else "VPS 估值参考卡片",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "高清 1000px PNG · 自动上传 NodeImage 生成图卡回帖",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(0.8.dp, ext.cardBorder, CircleShape)
                        .pulseBouncyClickable(
                            pressedScale = NodePulseMotion.chipPressScale,
                            role = Role.Button,
                            onClickLabel = "关闭卡片预览",
                            onClick = onDismiss,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            // ── Theme & Content Options (Single Compact Scrollable Rail) ──────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ValuationCardTheme.entries.forEach { theme ->
                    FilterChip(
                        selected = selectedTheme == theme,
                        onClick = {
                            selectedThemeName = theme.name
                            uploadError = null
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = if (theme == ValuationCardTheme.LIGHT) {
                                    Icons.Rounded.LightMode
                                } else {
                                    Icons.Rounded.DarkMode
                                },
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        },
                        label = {
                            Text(
                                text = theme.label,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }

                if (valuationResult != null && hasMarketData) {
                    FilterChip(
                        selected = includeMarket,
                        onClick = {
                            includeMarket = !includeMarket
                            uploadError = null
                        },
                        leadingIcon = if (includeMarket) {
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
                                text = "附带同款行情",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }

                if (hasMarketSamples && (valuationResult == null || includeMarket)) {
                    FilterChip(
                        selected = includeSamples,
                        onClick = {
                            includeSamples = !includeSamples
                            uploadError = null
                        },
                        leadingIcon = if (includeSamples) {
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
                                text = "附带参考样本",
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }

            // ── Live Card Preview Stage ───────────────────────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ValuationCardBitmapPreviewBox(
                    request = cardRequest,
                    modifier = Modifier.fillMaxWidth(),
                )

                uploadError?.let { err ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // ── Pinned Bottom Action Bar ──────────────────────────────────────
            PulseGradientDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Save PNG to Gallery
                Row(
                    modifier = Modifier
                        .height(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(0.9.dp, ext.cardBorder, CircleShape)
                        .pulseBouncyClickable(
                            enabled = hasRenderableCard && !isSaving && !isUploading,
                            pressedScale = NodePulseMotion.chipPressScale,
                            role = Role.Button,
                            onClick = {
                                coroutineScope.launch {
                                    isSaving = true
                                    val rendered = withContext(Dispatchers.Default) {
                                        AndroidValuationCardImageGenerator.renderCard(cardRequest)
                                    }
                                    val saved = if (rendered != null) {
                                        withContext(Dispatchers.IO) {
                                            AndroidValuationCardImageGenerator.saveToGallery(context, rendered)
                                        }
                                    } else {
                                        Result.failure(IllegalStateException("渲染估值卡片失败"))
                                    }
                                    isSaving = false
                                    saved.fold(
                                        onSuccess = { onFeedbackMessage?.invoke("估值卡片已保存至相册 Pictures/Anode") },
                                        onFailure = { err ->
                                            onFeedbackMessage?.invoke(err.message ?: "保存卡片失败")
                                        },
                                    )
                                }
                            },
                        )
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = "保存至相册",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = "保存",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                // System Share Icon Button
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(0.9.dp, ext.cardBorder, CircleShape)
                        .pulseBouncyClickable(
                            enabled = hasRenderableCard && !isSaving && !isUploading,
                            pressedScale = NodePulseMotion.chipPressScale,
                            role = Role.Button,
                            onClickLabel = "系统分享卡片",
                            onClick = {
                                coroutineScope.launch {
                                    val rendered = withContext(Dispatchers.Default) {
                                        AndroidValuationCardImageGenerator.renderCard(cardRequest)
                                    }
                                    if (rendered != null) {
                                        val shared = withContext(Dispatchers.IO) {
                                            AndroidValuationCardImageGenerator.shareCardImage(context, rendered)
                                        }
                                        if (shared.isFailure) {
                                            onFeedbackMessage?.invoke(shared.exceptionOrNull()?.message ?: "分享失败")
                                        }
                                    } else {
                                        onFeedbackMessage?.invoke("渲染估值卡片失败")
                                    }
                                }
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = "分享图片",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(17.dp),
                    )
                }

                // Primary CTA: Upload to NodeImage & Reply / Insert
                val canUpload = hasRenderableCard && !isUploading && (uploadCoordinator != null || isInspection)
                val ctaBg = if (canUpload) {
                    Modifier.background(PulseBrushes.brandGradient())
                } else {
                    Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                }
                val ctaTint = if (canUpload) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .then(
                            if (canUpload && !isAppDark) {
                                Modifier.shadow(
                                    elevation = PulseElevation.Card,
                                    shape = CircleShape,
                                    ambientColor = ext.softShadowColor,
                                    spotColor = ext.softShadowColor,
                                )
                            } else {
                                Modifier
                            },
                        )
                        .clip(CircleShape)
                        .then(ctaBg)
                        .pulseBouncyClickable(
                            enabled = canUpload,
                            pressedScale = NodePulseMotion.chipPressScale,
                            role = Role.Button,
                            onClick = { launchUpload() },
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (isUploading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "上传图卡中…",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = null,
                            tint = ctaTint,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(7.dp))
                        Text(
                            text = primaryActionLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = ctaTint,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (isInspection) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f)),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                shape = PulseArchitecturalShapes.BottomSheetTop,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    BottomSheetDefaults.DragHandle()
                    sheetContent()
                }
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            shape = PulseArchitecturalShapes.BottomSheetTop,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            sheetContent()
        }
    }

    if (showApiKeyDialog) {
        NodeImageApiKeySetupDialog(
            customMessage = "卡片图片回帖使用官方 NodeImage 图床（api.nodeimage.com）。请粘贴您的 X-API-Key，保存后将自动上传估值参考卡片。",
            onSaveAndContinue = { rawKey ->
                val trimmed = rawKey.trim()
                if (trimmed.isEmpty()) return@NodeImageApiKeySetupDialog
                showApiKeyDialog = false
                coroutineScope.launch {
                    settingsRepository?.setNodeImageApiKey(trimmed)
                    launchUpload(skipKeyCheck = true)
                }
            },
            onDismiss = { showApiKeyDialog = false },
        )
    }
}

/**
 * Reusable live-rendered PNG preview container for [ValuationReferenceCardRequest] with
 * clean asynchronous rendering and safe [Bitmap] lifecycle management.
 */
@Composable
internal fun ValuationCardBitmapPreviewBox(
    request: ValuationReferenceCardRequest,
    modifier: Modifier = Modifier,
    onExpandClick: (() -> Unit)? = null,
) {
    val isInspection = LocalInspectionMode.current
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isRendering by remember { mutableStateOf(!isInspection) }

    val inspectionBitmap = if (isInspection) {
        remember(request) { AndroidValuationCardImageGenerator.renderPreviewBitmap(request) }
    } else {
        null
    }

    DisposableEffect(Unit) {
        onDispose {
            previewBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            previewBitmap = null
        }
    }

    if (!isInspection) {
        LaunchedEffect(request) {
            isRendering = true
            val rendered = try {
                withContext(Dispatchers.Default) {
                    AndroidValuationCardImageGenerator.renderPreviewBitmap(request)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            val old = previewBitmap
            previewBitmap = rendered
            isRendering = false
            if (old != null && old !== rendered && !old.isRecycled) {
                old.recycle()
            }
        }
    }

    val stageBg = if (request.theme == ValuationCardTheme.DARK) {
        Color(0xFF0B0F13)
    } else {
        Color(0xFFE7EEF6)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(stageBg)
            .border(
                width = 0.85.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(16.dp),
            )
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val activeBitmap = (if (isInspection) inspectionBitmap else previewBitmap)
            ?.takeIf { !it.isRecycled }
        when {
            activeBitmap != null -> {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Image(
                        bitmap = activeBitmap.asImageBitmap(),
                        contentDescription = "估值参考卡片预览",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (onExpandClick != null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(6.dp)
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f))
                                .pulseBouncyClickable(
                                    pressedScale = NodePulseMotion.chipPressScale,
                                    role = Role.Button,
                                    onClickLabel = "全屏预览卡片",
                                    onClick = onExpandClick,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInFull,
                                contentDescription = "展开预览",
                                tint = Color.White,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }
            isRendering -> {
                Row(
                    modifier = Modifier.padding(vertical = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "正在渲染估值参考卡片…",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (request.theme == ValuationCardTheme.DARK) {
                            Color(0xFFB0BCC5)
                        } else {
                            Color(0xFF424E57)
                        },
                    )
                }
            }
            else -> {
                Text(
                    text = "暂无可生成的估值参考内容",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        }
    }
}
