package com.nodeseek.app.ui.valuation

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.nodeseek.app.domain.repository.ImageHostRepository
import com.nodeseek.app.domain.valuation.DealSpreadStatus
import com.nodeseek.app.domain.valuation.TradeAskPriceObservation
import com.nodeseek.app.domain.valuation.TradeMarketReferenceState
import com.nodeseek.app.domain.valuation.TradePremiumDistribution
import com.nodeseek.app.domain.valuation.TradePremiumObservation
import com.nodeseek.app.domain.valuation.TransferPricingBasis
import com.nodeseek.app.domain.valuation.ValuationCurrency
import com.nodeseek.app.domain.valuation.ValuationMode
import com.nodeseek.app.domain.valuation.VpsValuationEngine
import com.nodeseek.app.domain.valuation.VpsValuationResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Visual theme for exported VPS Valuation & Market Reference PNG cards.
 */
enum class ValuationCardTheme(val label: String) {
    LIGHT("纸白清雾"),
    DARK("墨曜深蓝"),
}

/**
 * Semantic accent tone for card headers, progress gauges, and status badges.
 */
enum class ValuationCardTone {
    PRIMARY,
    DISCOUNT,
    PAR,
    PREMIUM,
    EXPIRED,
}

/**
 * Complete input request for rendering a VPS Valuation and/or Same-Model Market Reference card PNG.
 *
 * At least one of [valuationResult] or a populated [marketReference] should be provided.
 */
data class ValuationReferenceCardRequest(
    val valuationResult: VpsValuationResult? = null,
    val fxSourceNote: String = "参考汇率",
    val marketReference: TradeMarketReferenceState? = null,
    val includeMarketReference: Boolean = true,
    val includeMarketSamples: Boolean = false,
    val maxMarketSamples: Int = 4,
    val theme: ValuationCardTheme = ValuationCardTheme.LIGHT,
    val topicTitleHint: String? = null,
    val generatedDateLabel: String? = null,
)

/**
 * Offscreen-rendered PNG snapshot of a VPS Valuation / Market Reference Card,
 * proportioned for NodeSeek forum post & reply columns (`1000px` wide @ `2x` Retina).
 */
data class RenderedValuationCardImage(
    val pngBytes: ByteArray,
    val fileName: String,
    val widthPx: Int,
    val heightPx: Int,
    val cacheKey: String,
    val altText: String,
) {
    fun toMarkdownEmbed(imageUrl: String): String =
        formatValuationCardMarkdownImage(imageUrl = imageUrl, altText = altText)
}

/**
 * Formats an uploaded card image URL into clean, safe NodeSeek Markdown image syntax.
 */
fun formatValuationCardMarkdownImage(
    imageUrl: String,
    altText: String = "VPS 估值参考卡",
): String {
    val cleanUrl = imageUrl.trim().replace("\r", "").replace("\n", "")
    val safeAlt = sanitizeValuationCardAltText(altText)
    return "![$safeAlt]($cleanUrl)"
}

internal fun sanitizeValuationCardAltText(raw: String): String {
    val cleaned = raw
        .replace('\r', ' ')
        .replace('\n', ' ')
        .replace("[", "")
        .replace("]", "")
        .replace("(", "")
        .replace(")", "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .take(48)
    return cleaned.ifBlank { "VPS 估值参考卡" }
}

// ── Pure-Kotlin Presentation Model ───────────────────────────────────────────────────────────

data class ValuationCardKpiCell(
    val label: String,
    val value: String,
    val subline: String,
    val highlighted: Boolean = false,
)

data class ValuationHeroModel(
    val primaryLabel: String,
    val currencyPrefix: String,
    val primaryNumericText: String,
    val primaryCombinedText: String,
    val sublineText: String,
    val remainingRatio: Float,
    val gaugePercentText: String,
    val gaugeCaptionText: String,
    val dateRangeText: String,
    val remainingSummaryText: String,
    val parameterTiles: List<ValuationCardKpiCell>,
)

data class ValuationTransferModel(
    val basisBadgeText: String,
    val metrics: List<ValuationCardKpiCell>,
    val feeSummaryText: String?,
)

data class ValuationWhiskerModel(
    val titleText: String,
    val positioningText: String,
    val minLabel: String,
    val medianLabel: String,
    val maxLabel: String,
    val p25Fraction: Float,
    val medianFraction: Float,
    val p75Fraction: Float,
    val currentMarkerFraction: Float?,
    val currentMarkerLabel: String?,
    val currentMarkerTone: ValuationCardTone,
)

data class ValuationMarketSampleItem(
    val badgeText: String,
    val badgeTone: ValuationCardTone,
    val title: String,
    val metaText: String,
)

data class ValuationMarketModel(
    val queryBadge: String,
    val sourceBadge: String,
    val currentTopicHeadline: String?,
    val currentTopicDetail: String?,
    val spreadMetric: ValuationCardKpiCell?,
    val spreadTone: ValuationCardTone,
    val askMetric: ValuationCardKpiCell?,
    val whisker: ValuationWhiskerModel?,
    val premiumCount: Int,
    val parCount: Int,
    val discountCount: Int,
    val coverageSummaryText: String,
    val samples: List<ValuationMarketSampleItem>,
)

data class ValuationCardPresentationModel(
    val title: String,
    val subtitle: String,
    val headerPillText: String,
    val headerTone: ValuationCardTone,
    val isMarketOnly: Boolean,
    val altText: String,
    val hero: ValuationHeroModel?,
    val transfer: ValuationTransferModel?,
    val market: ValuationMarketModel?,
    val footerBrandText: String,
    val footerDateText: String,
    val footerDisclaimerText: String,
) {
    fun fingerprintPayload(theme: ValuationCardTheme): String = buildString {
        append("valcard_v1|theme=").append(theme.name)
        append("|title=").append(title)
        append("|sub=").append(subtitle)
        append("|pill=").append(headerPillText)
        append("|tone=").append(headerTone.name)
        hero?.let { h ->
            append("|hero=").append(h.primaryLabel).append(':').append(h.primaryCombinedText)
            append('|').append(h.sublineText)
            append('|').append(h.gaugePercentText)
            append('|').append(h.dateRangeText)
            append('|').append(h.remainingSummaryText)
            h.parameterTiles.forEach { t ->
                append('|').append(t.label).append('=').append(t.value).append('/').append(t.subline)
            }
        }
        transfer?.let { tr ->
            append("|tr=").append(tr.basisBadgeText)
            tr.metrics.forEach { m ->
                append('|').append(m.label).append('=').append(m.value).append('/').append(m.subline)
            }
            append("|fee=").append(tr.feeSummaryText.orEmpty())
        }
        market?.let { mk ->
            append("|mk=").append(mk.queryBadge).append('|').append(mk.sourceBadge)
            append("|cur=").append(mk.currentTopicHeadline.orEmpty()).append('/').append(mk.currentTopicDetail.orEmpty())
            mk.spreadMetric?.let { s ->
                append("|sp=").append(s.value).append('/').append(s.subline)
            }
            mk.askMetric?.let { a ->
                append("|ask=").append(a.value).append('/').append(a.subline)
            }
            mk.whisker?.let { w ->
                append("|wh=").append(w.positioningText).append('/').append(w.currentMarkerLabel.orEmpty())
            }
            append("|cnt=").append(mk.premiumCount).append(',').append(mk.parCount).append(',').append(mk.discountCount)
            append("|cov=").append(mk.coverageSummaryText)
            mk.samples.forEach { row ->
                append("|s=").append(row.badgeText).append(':').append(row.title).append(':').append(row.metaText)
            }
        }
        append("|foot=").append(footerDateText)
    }

    fun allDisplayTexts(): List<String> = buildList {
        add(title)
        add(subtitle)
        add(headerPillText)
        hero?.let { h ->
            add(h.primaryLabel)
            add(h.primaryCombinedText)
            add(h.sublineText)
            add(h.gaugePercentText)
            add(h.gaugeCaptionText)
            add(h.dateRangeText)
            add(h.remainingSummaryText)
            h.parameterTiles.forEach { t ->
                add(t.label)
                add(t.value)
                add(t.subline)
            }
        }
        transfer?.let { tr ->
            add("交易溢价核算")
            add(tr.basisBadgeText)
            tr.metrics.forEach { m ->
                add(m.label)
                add(m.value)
                add(m.subline)
            }
            tr.feeSummaryText?.let(::add)
        }
        market?.let { mk ->
            if (!isMarketOnly) {
                add("同款市场溢价参考")
                if (mk.queryBadge.isNotBlank()) add(mk.queryBadge)
                add(mk.sourceBadge)
            }
            mk.currentTopicHeadline?.let {
                add("本帖估算")
                add(it)
            }
            mk.currentTopicDetail?.let(::add)
            mk.spreadMetric?.let { s ->
                add(s.label)
                add(s.value)
                add(s.subline)
            }
            mk.askMetric?.let { a ->
                add(a.label)
                add(a.value)
                add(a.subline)
            }
            mk.whisker?.let { w ->
                add(w.titleText)
                add(w.positioningText)
                add(w.minLabel)
                add(w.medianLabel)
                add(w.maxLabel)
            }
            if (mk.premiumCount + mk.parCount + mk.discountCount > 0) {
                add("溢价 ${mk.premiumCount}")
                add("平出 ${mk.parCount}")
                add("折价 ${mk.discountCount}")
            }
            add(mk.coverageSummaryText)
            if (mk.samples.isNotEmpty()) {
                add("近期同款参考样本")
                mk.samples.forEach { row ->
                    add(row.badgeText)
                    add(row.title)
                    if (row.metaText.isNotBlank()) add(row.metaText)
                }
            }
        }
        add(footerBrandText)
        add(footerDateText)
        add(footerDisclaimerText)
    }
}

/**
 * Abstraction for rendering VPS valuation & market reference card images.
 * Enables deterministic JVM unit tests while using offscreen Android Canvas rendering in production.
 */
interface ValuationCardImageGenerator {
    fun buildPresentation(request: ValuationReferenceCardRequest): ValuationCardPresentationModel?
    fun computeCacheKey(request: ValuationReferenceCardRequest): String?
    fun renderCard(request: ValuationReferenceCardRequest): RenderedValuationCardImage?
}

/**
 * Coordinator handling offscreen card rendering, fingerprint-keyed NodeImage URL caching,
 * and Markdown image embed formatting.
 */
class ValuationCardUploadCoordinator(
    private val imageHostRepository: ImageHostRepository,
    private val cardGenerator: ValuationCardImageGenerator = AndroidValuationCardImageGenerator,
    private val renderDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val uploadedUrlCache = LinkedHashMap<String, String>()

    suspend fun renderAndUpload(
        request: ValuationReferenceCardRequest,
    ): Result<UploadedValuationCardResult> {
        val model = cardGenerator.buildPresentation(request)
            ?: return Result.failure(IllegalStateException("暂无可生成的估值参考数据"))
        val cacheKey = cardGenerator.computeCacheKey(request)
            ?: return Result.failure(IllegalStateException("无法计算卡片内容指纹"))

        uploadedUrlCache[cacheKey]?.let { cachedUrl ->
            return Result.success(
                UploadedValuationCardResult(
                    imageUrl = cachedUrl,
                    markdownEmbed = formatValuationCardMarkdownImage(
                        imageUrl = cachedUrl,
                        altText = model.altText,
                    ),
                    cacheKey = cacheKey,
                    fromCache = true,
                ),
            )
        }

        val rendered = withContext(renderDispatcher) {
            cardGenerator.renderCard(request)
        } ?: return Result.failure(IllegalStateException("生成估值参考卡片图片失败"))

        if (rendered.pngBytes.isEmpty()) {
            return Result.failure(IllegalStateException("生成的卡片图片为空"))
        }

        return imageHostRepository.uploadImage(
            bytes = rendered.pngBytes,
            mimeType = "image/png",
            fileName = rendered.fileName,
        ).map { url ->
            uploadedUrlCache[rendered.cacheKey] = url
            UploadedValuationCardResult(
                imageUrl = url,
                markdownEmbed = rendered.toMarkdownEmbed(url),
                cacheKey = rendered.cacheKey,
                fromCache = false,
            )
        }
    }

    fun clearCache() {
        uploadedUrlCache.clear()
    }
}

data class UploadedValuationCardResult(
    val imageUrl: String,
    val markdownEmbed: String,
    val cacheKey: String,
    val fromCache: Boolean,
)

// ── High-DPI Android Canvas Card Renderer ────────────────────────────────────────────────────

/**
 * Editorial, high-DPI (`1000px`-wide @ `2x` Retina) Android [Canvas] renderer for Anode VPS
 * Valuation & Same-Model Market Reference cards.
 *
 * Designed in Anode's "Cool Mist Light & Slate Steel Telemetry" visual system with:
 * - Semantic top gradient ribbon & subtle atmospheric hero wash
 * - Oversized tabular hero pricing + crisp circular remaining-cycle arc gauge
 * - Bento parameter & transfer-deal breakdown tiles
 * - Market median metrics, box-and-whisker spread positioning chart, sentiment proportion bar,
 *   and compact listing sample rows
 * - Deterministic pure-JVM text-extraction testing support via [extractRenderedCardTexts]
 */
object AndroidValuationCardImageGenerator : ValuationCardImageGenerator {

    private const val LOGICAL_WIDTH_DP = 500f
    private const val DENSITY_SCALE = 2.0f
    private const val OUTER_INSET_DP = 4f
    private const val CARD_CORNER_DP = 20f
    private const val CARD_PAD_H_DP = 20f
    private const val CARD_PAD_TOP_DP = 20f
    private const val CARD_PAD_BOTTOM_DP = 16f
    private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    override fun buildPresentation(
        request: ValuationReferenceCardRequest,
    ): ValuationCardPresentationModel? {
        val result = request.valuationResult
        val usableMarket = request.marketReference
            ?.takeIf { request.includeMarketReference || result == null }
            ?.takeIf { hasRenderableMarketData(it) }

        if (result == null && usableMarket == null) return null

        val isMarketOnly = result == null
        val dateLabel = request.generatedDateLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: result?.let { VpsValuationEngine.formatDateTime(it.valuationDateTime, it.preciseToMinute) }
            ?: DATE_FMT.format(VpsValuationEngine.todayInShanghai())

        val title = resolveCardTitle(
            valuationResult = result,
            marketReference = usableMarket,
            topicTitleHint = request.topicTitleHint,
        )

        val (subtitle, headerPill, headerTone) = resolveHeaderMeta(
            valuationResult = result,
            marketReference = usableMarket,
            dateLabel = dateLabel,
        )

        val heroModel = result?.let { buildHeroModel(it, request.fxSourceNote) }
        val transferModel = result?.transferBreakdown?.let { buildTransferModel(result, it) }
        val marketModel = usableMarket?.let {
            buildMarketModel(
                state = it,
                valuationResult = result,
                includeCurrentTopicBanner = isMarketOnly,
                includeSamples = request.includeMarketSamples,
                maxSamples = request.maxMarketSamples.coerceIn(1, 6),
            )
        }

        val altBase = when {
            isMarketOnly && usableMarket?.query?.isNotBlank() == true ->
                "${usableMarket.query} 同款市场估值参考卡"
            isMarketOnly -> "同款市场估值参考卡"
            result != null && result.machineLabel.isNotBlank() ->
                "${result.machineLabel} VPS 估值参考卡"
            else -> "VPS 估值参考卡"
        }

        return ValuationCardPresentationModel(
            title = title,
            subtitle = subtitle,
            headerPillText = headerPill,
            headerTone = headerTone,
            isMarketOnly = isMarketOnly,
            altText = sanitizeValuationCardAltText(altBase),
            hero = heroModel,
            transfer = transferModel,
            market = marketModel,
            footerBrandText = "Anode · VPS 估值参考卡",
            footerDateText = dateLabel,
            footerDisclaimerText = "数据仅供参考 · 请以实际交易为准",
        )
    }

    override fun computeCacheKey(request: ValuationReferenceCardRequest): String? {
        val model = buildPresentation(request) ?: return null
        return sha256Short(model.fingerprintPayload(request.theme))
    }

    override fun renderCard(request: ValuationReferenceCardRequest): RenderedValuationCardImage? {
        val model = buildPresentation(request) ?: return null
        val cacheKey = sha256Short(model.fingerprintPayload(request.theme))
        val palette = paletteFor(request.theme)
        val bitmap = renderModelToBitmap(model, palette) ?: return null

        return try {
            val stream = ByteArrayOutputStream(48_000)
            val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            val bytes = stream.toByteArray()
            if (!ok || bytes.isEmpty()) return null
            val prefix = if (model.isMarketOnly) "anode_market_ref" else "anode_vps_valuation"
            RenderedValuationCardImage(
                pngBytes = bytes,
                fileName = "${prefix}_${cacheKey.take(8)}.png",
                widthPx = bitmap.width,
                heightPx = bitmap.height,
                cacheKey = cacheKey,
                altText = model.altText,
            )
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * Renders a crisp preview [Bitmap] for inline Compose display. Caller owns recycling.
     */
    fun renderPreviewBitmap(request: ValuationReferenceCardRequest): Bitmap? {
        val model = buildPresentation(request) ?: return null
        return renderModelToBitmap(model, paletteFor(request.theme))
    }

    /**
     * Executes the exact Canvas draw pipeline against a recording text sink so pure-JVM
     * unit tests can verify every drawn string across Light & Dark themes.
     */
    internal fun extractRenderedCardTexts(
        request: ValuationReferenceCardRequest,
    ): List<String> {
        val model = buildPresentation(request) ?: return emptyList()
        val palette = paletteFor(request.theme)
        val recorded = mutableListOf<String>()
        val logicalHeight = measureCardLogicalHeight(model)
        drawFullCard(
            canvas = Canvas(),
            model = model,
            palette = palette,
            logicalHeight = logicalHeight,
            recordedTexts = recorded,
        )
        return recorded
    }

    /**
     * Saves [image] to `Pictures/Anode` in the public system gallery.
     */
    fun saveToGallery(
        context: Context,
        image: RenderedValuationCardImage,
    ): Result<Unit> = runCatching {
        if (image.pngBytes.isEmpty()) error("没有可保存的图片数据")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, image.fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Anode")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册图片文件")
            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    out.write(image.pngBytes)
                    out.flush()
                } ?: error("无法写入相册图片")
                val publish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(itemUri, publish, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val targetDir = File(picturesDir, "Anode").apply {
                if (!exists() && !mkdirs()) error("无法创建 Pictures/Anode 目录")
            }
            val outFile = File(targetDir, image.fileName)
            outFile.writeBytes(image.pngBytes)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/png"),
                null,
            )
        }
    }

    /**
     * Launches the Android system share chooser for [image].
     */
    fun shareCardImage(
        context: Context,
        image: RenderedValuationCardImage,
    ): Result<Unit> = runCatching {
        if (image.pngBytes.isEmpty()) error("没有可分享的图片数据")
        val dir = File(context.cacheDir, "shared_cards").apply { mkdirs() }
        val outFile = File(dir, image.fileName)
        outFile.writeBytes(image.pngBytes)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            outFile,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "分享估值参考卡片").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    // ── Model Construction Helpers ───────────────────────────────────────────────────────────

    internal fun hasRenderableMarketData(state: TradeMarketReferenceState?): Boolean {
        if (state == null) return false
        val dist = state.distribution
        val hasPriced = dist != null && (dist.sampleCount > 0 || (dist.askSampleCount > 0 && dist.askMedianCny != null))
        val hasCurrentPricing = state.currentTopicPricing?.let(::formatCurrentTopicPricingSummary) != null
        return hasPriced || hasCurrentPricing
    }

    private fun resolveCardTitle(
        valuationResult: VpsValuationResult?,
        marketReference: TradeMarketReferenceState?,
        topicTitleHint: String?,
    ): String {
        val label = valuationResult?.machineLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (label != null) return sanitizeSingleLine(label, 64)
        val query = marketReference?.query?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null) return sanitizeSingleLine(query, 64)
        val hint = topicTitleHint?.trim()?.takeIf { it.isNotEmpty() }
        if (hint != null) return sanitizeSingleLine(hint, 64)
        return if (valuationResult != null) "VPS 估值折算参考" else "同款市场溢价参考"
    }

    private fun resolveHeaderMeta(
        valuationResult: VpsValuationResult?,
        marketReference: TradeMarketReferenceState?,
        dateLabel: String,
    ): Triple<String, String, ValuationCardTone> {
        if (valuationResult != null) {
            val deal = valuationResult.transferBreakdown
            val subtitle = "${valuationResult.mode.label} · 基准 $dateLabel"
            if (valuationResult.isExpired) {
                return Triple(subtitle, "服务已到期", ValuationCardTone.EXPIRED)
            }
            if (deal != null) {
                val tone = toneForSpread(deal.spreadStatus)
                val pillText = when (deal.spreadStatus) {
                    DealSpreadStatus.PAR -> "平出 0.00%"
                    else -> {
                        val amt = VpsValuationEngine.formatSignedCny(deal.buyerPremiumCny)
                        val pct = deal.buyerPremiumPercent?.let {
                            " (${VpsValuationEngine.formatSignedPercent(it)})"
                        }.orEmpty()
                        "${deal.spreadStatus.label} $amt$pct"
                    }
                }
                return Triple(subtitle, pillText, tone)
            }
            val remDays = VpsValuationEngine.formatDaysNumber(valuationResult.remainingDays)
            val pct = "${valuationResult.remainingRatioPercent.toPlainString()}%"
            return Triple(subtitle, "余 $remDays 天 · $pct", ValuationCardTone.PRIMARY)
        }

        val dist = marketReference?.distribution
        val sourceText = if (marketReference?.hasRemoteResults == true) "本地+全站" else "本地缓存"
        val subtitle = "同款市场溢价参考 · $sourceText · $dateLabel"
        val pill = when {
            dist != null && dist.pricedTopicCount > 0 -> "计价 ${dist.pricedTopicCount} 帖"
            dist != null && dist.matchedTopicCount > 0 -> "匹配 ${dist.matchedTopicCount} 帖"
            else -> "本帖估算"
        }
        val tone = when {
            dist?.medianCny != null -> toneForDelta(dist.medianCny)
            marketReference?.currentTopicPricing?.spreadStatus != null ->
                toneForSpread(marketReference.currentTopicPricing.spreadStatus)
            else -> ValuationCardTone.PRIMARY
        }
        return Triple(subtitle, pill, tone)
    }

    private fun buildHeroModel(
        result: VpsValuationResult,
        fxSourceNote: String,
    ): ValuationHeroModel {
        val bySpreadDeal = result.transferBreakdown?.takeIf {
            it.pricingBasis == TransferPricingBasis.BY_SPREAD
        }
        val primaryLabel = if (bySpreadDeal != null) "推算挂牌总价 (CNY)" else "净剩余价值 (CNY)"
        val primaryNumeric = if (bySpreadDeal != null) {
            bySpreadDeal.askingPriceCny.toPlainString()
        } else {
            result.remainingValueCny.toPlainString()
        }
        val dailyStr = formatDailyCost(
            result.dailyOfficialCostCny,
            result.dailyOfficialCostHighPrecisionCny,
        )
        val subline = if (bySpreadDeal != null) {
            "净残值 ¥${result.remainingValueCny.toPlainString()} · 官方日均 ¥$dailyStr/天"
        } else {
            val origPart = if (result.currency != ValuationCurrency.CNY) {
                "原币 ${result.remainingValueOriginal.toPlainString()} ${result.currency.code} · "
            } else {
                ""
            }
            "${origPart}官方日均 ¥$dailyStr/天"
        }

        val valStr = VpsValuationEngine.formatDateTime(result.valuationDateTime, result.preciseToMinute)
        val expStr = VpsValuationEngine.formatDateTime(result.expiryDateTime, result.preciseToMinute)
        val remDaysStr = VpsValuationEngine.formatDaysNumber(result.remainingDays)
        val cycDaysStr = VpsValuationEngine.formatDaysNumber(result.effectiveCycleDays)
        val overCycle = if (result.remainingDays > result.effectiveCycleDays) " (含续费)" else ""
        val remSummary = if (result.isExpired) {
            "当前周期已到期 · ${result.cycleDescription}"
        } else {
            "余 $remDaysStr / $cycDaysStr 天$overCycle · ${result.cycleDescription}"
        }

        val renewalTile = if (result.currency == ValuationCurrency.CNY) {
            ValuationCardKpiCell(
                label = "周期续费",
                value = "¥${result.cycleRenewalCny.toPlainString()}",
                subline = result.cycleDescription,
            )
        } else {
            ValuationCardKpiCell(
                label = "周期续费",
                value = "${result.renewalAmountOriginal.toPlainString()} ${result.currency.code}",
                subline = "折合 ¥${result.cycleRenewalCny.toPlainString()} / ${result.cyclePreset.shortLabel}",
            )
        }

        val cleanFxNote = sanitizeSingleLine(fxSourceNote, 40).ifBlank { "参考汇率" }
        val fxTile = if (result.currency == ValuationCurrency.CNY) {
            ValuationCardKpiCell(
                label = "结算币种",
                value = "CNY 本币",
                subline = "无需汇率折算",
            )
        } else {
            ValuationCardKpiCell(
                label = "汇率口径",
                value = "1 ${result.currency.code} = ¥${VpsValuationEngine.formatFxRate(result.fxRateToCny)}",
                subline = cleanFxNote,
            )
        }

        val dailyTile = ValuationCardKpiCell(
            label = "官方日均",
            value = "¥$dailyStr/天",
            subline = "到期 ${VpsValuationEngine.formatDateTime(result.expiryDateTime, preciseToMinute = false)}",
        )

        return ValuationHeroModel(
            primaryLabel = primaryLabel,
            currencyPrefix = "¥",
            primaryNumericText = primaryNumeric,
            primaryCombinedText = "¥$primaryNumeric",
            sublineText = subline,
            remainingRatio = result.remainingRatio.coerceIn(0f, 1f),
            gaugePercentText = "${result.remainingRatioPercent.toPlainString()}%",
            gaugeCaptionText = if (result.isExpired) "已到期" else "剩余周期",
            dateRangeText = "$valStr 至 $expStr",
            remainingSummaryText = remSummary,
            parameterTiles = listOf(renewalTile, fxTile, dailyTile),
        )
    }

    private fun buildTransferModel(
        result: VpsValuationResult,
        deal: com.nodeseek.app.domain.valuation.TransferDealBreakdown,
    ): ValuationTransferModel {
        val askLabel = if (deal.pricingBasis == TransferPricingBasis.BY_SPREAD) "推算总价" else "出让总价"
        val pureSpread = deal.askingPriceCny
            .subtract(result.remainingValueCny)
            .setScale(2, RoundingMode.HALF_UP)
        val askSub = if (deal.pricingBasis == TransferPricingBasis.BY_SPREAD) {
            "净残值 ${VpsValuationEngine.formatSignedCny(deal.targetSpreadCny)}"
        } else {
            "标价差 ${VpsValuationEngine.formatSignedCny(pureSpread)}"
        }

        val buyerDailySub = deal.buyerEffectiveDailyCostCny?.let { daily ->
            val fmt = formatDailyCost(daily, deal.buyerEffectiveDailyCostHighPrecisionCny ?: BigDecimal.ZERO)
            "持仓日均 ¥$fmt/天"
        } ?: "已到期，无日均"

        val sellerSub = "相对残值 ${VpsValuationEngine.formatSignedCny(deal.sellerPremiumCny)}"

        val feeParts = buildList {
            if (deal.pushFeeTotalCny > BigDecimal.ZERO) {
                val orig = if (deal.pushFeeCurrency != ValuationCurrency.CNY) {
                    "${deal.pushFeeOriginal.toPlainString()} ${deal.pushFeeCurrency.code} / "
                } else {
                    ""
                }
                add("Push ${orig}¥${deal.pushFeeTotalCny.toPlainString()} (${deal.pushFeePayer.label})")
            }
            if (deal.middlemanEnabled && deal.middlemanFeeTotalCny > BigDecimal.ZERO) {
                add("中介 ¥${deal.middlemanFeeTotalCny.toPlainString()} (${deal.middlemanFeePayer.label})")
            }
        }

        return ValuationTransferModel(
            basisBadgeText = deal.pricingBasis.label,
            metrics = listOf(
                ValuationCardKpiCell(
                    label = askLabel,
                    value = "¥${deal.askingPriceCny.toPlainString()}",
                    subline = askSub,
                ),
                ValuationCardKpiCell(
                    label = "买家实付",
                    value = "¥${deal.buyerTotalCostCny.toPlainString()}",
                    subline = buyerDailySub,
                    highlighted = true,
                ),
                ValuationCardKpiCell(
                    label = "卖家净收",
                    value = "¥${deal.sellerNetProceedsCny.toPlainString()}",
                    subline = sellerSub,
                ),
            ),
            feeSummaryText = feeParts.takeIf { it.isNotEmpty() }?.let {
                "交易费用：${it.joinToString(" · ")}"
            },
        )
    }

    private fun buildMarketModel(
        state: TradeMarketReferenceState,
        valuationResult: VpsValuationResult?,
        includeCurrentTopicBanner: Boolean,
        includeSamples: Boolean,
        maxSamples: Int,
    ): ValuationMarketModel? {
        val dist = state.distribution
        val currentSummary = if (includeCurrentTopicBanner) {
            state.currentTopicPricing?.let(::formatCurrentTopicPricingSummary)
        } else {
            null
        }

        val spreadMedian = dist?.medianCny?.takeIf { dist.sampleCount > 0 }
        val askMedian = dist?.askMedianCny?.takeIf { dist.askSampleCount > 0 }
        if (spreadMedian == null && askMedian == null && currentSummary == null) return null

        val spreadMetric = if (spreadMedian != null && dist != null) {
            val medianStr = VpsValuationEngine.formatSignedCny(spreadMedian)
            val p25Str = dist.p25Cny?.let(VpsValuationEngine::formatSignedCny)
            val p75Str = dist.p75Cny?.let(VpsValuationEngine::formatSignedCny)
            val minStr = dist.minCny?.let(VpsValuationEngine::formatSignedCny)
            val maxStr = dist.maxCny?.let(VpsValuationEngine::formatSignedCny)
            val detail = when {
                dist.sampleCount == 1 -> "单样本参考 · 共 1 条"
                dist.sampleCount == 2 && minStr != null && maxStr != null -> "参考区间 $minStr ~ $maxStr"
                p25Str != null && p75Str != null -> "P25~P75：$p25Str ~ $p75Str"
                else -> "共 ${dist.sampleCount} 条溢价样本"
            }
            ValuationCardKpiCell(
                label = "溢价中位 (${dist.sampleCount}条)",
                value = medianStr,
                subline = detail,
                highlighted = true,
            )
        } else {
            null
        }

        val askMetric = if (askMedian != null && dist != null) {
            val p25 = dist.askP25Cny ?: dist.askMinCny ?: askMedian
            val p75 = dist.askP75Cny ?: dist.askMaxCny ?: askMedian
            val min = dist.askMinCny ?: p25
            val max = dist.askMaxCny ?: p75
            val detail = when {
                dist.askSampleCount == 1 -> "单样本参考 · 共 1 条"
                dist.askSampleCount == 2 -> "区间 ¥${formatCompactCny(min)} ~ ¥${formatCompactCny(max)}"
                else -> "P25~P75：¥${formatCompactCny(p25)} ~ ¥${formatCompactCny(p75)}"
            }
            ValuationCardKpiCell(
                label = "总价中位 (${dist.askSampleCount}条)",
                value = "¥${formatCompactCny(askMedian)}",
                subline = detail,
            )
        } else {
            null
        }

        val currentSpreadForWhisker = valuationResult?.transferBreakdown?.buyerPremiumCny
            ?: state.currentTopicPricing?.spreadDeltaCny
        val whisker = if (spreadMedian != null && dist != null) {
            buildWhiskerModel(
                dist = dist,
                currentSpreadCny = currentSpreadForWhisker,
                currentMarkerLabel = if (valuationResult?.transferBreakdown != null) "当前核算" else "本帖报价",
            )
        } else {
            null
        }

        val coverage = if (dist != null) {
            val (localCnt, remoteCnt) = computePricedSourceCounts(dist)
            val matched = maxOf(dist.matchedTopicCount, dist.pricedTopicCount)
            "匹配 $matched 帖 · 可计价 ${dist.pricedTopicCount} 帖（本地 $localCnt / 全站 $remoteCnt）"
        } else {
            "仅包含本帖自动估算信息"
        }

        val samples = if (includeSamples && dist != null) {
            buildMarketSampleItems(dist, maxSamples)
        } else {
            emptyList()
        }

        return ValuationMarketModel(
            queryBadge = sanitizeSingleLine(state.query, 28),
            sourceBadge = if (state.hasRemoteResults) "本地+全站" else "本地缓存",
            currentTopicHeadline = currentSummary?.first,
            currentTopicDetail = currentSummary?.second,
            spreadMetric = spreadMetric,
            spreadTone = dist?.medianCny?.let(::toneForDelta) ?: ValuationCardTone.PRIMARY,
            askMetric = askMetric,
            whisker = whisker,
            premiumCount = dist?.premiumCount ?: 0,
            parCount = dist?.parCount ?: 0,
            discountCount = dist?.discountCount ?: 0,
            coverageSummaryText = coverage,
            samples = samples,
        )
    }

    private fun buildWhiskerModel(
        dist: TradePremiumDistribution,
        currentSpreadCny: BigDecimal?,
        currentMarkerLabel: String,
    ): ValuationWhiskerModel? {
        val min = dist.minCny ?: return null
        val max = dist.maxCny ?: return null
        val median = dist.medianCny ?: return null
        val p25 = dist.p25Cny ?: min
        val p75 = dist.p75Cny ?: max
        if (dist.sampleCount < 2) return null

        val domainMin = if (currentSpreadCny != null && currentSpreadCny < min) currentSpreadCny else min
        val domainMax = if (currentSpreadCny != null && currentSpreadCny > max) currentSpreadCny else max
        val span = domainMax.subtract(domainMin)
        if (span.compareTo(BigDecimal.ZERO) <= 0) return null

        fun frac(v: BigDecimal): Float =
            v.subtract(domainMin)
                .divide(span, 6, RoundingMode.HALF_UP)
                .toFloat()
                .coerceIn(0f, 1f)

        val currentFraction = currentSpreadCny?.let(::frac)
        val positioningText = if (currentSpreadCny != null) {
            val verdict = when {
                currentSpreadCny < p25 -> "低于 P25 · 具性价比"
                currentSpreadCny > p75 -> "高于 P75 · 偏高区间"
                else -> "位于 P25~P75 主流区间"
            }
            "$currentMarkerLabel ${VpsValuationEngine.formatSignedCny(currentSpreadCny)} · $verdict"
        } else {
            "区间 ${VpsValuationEngine.formatSignedCny(min)} ~ ${VpsValuationEngine.formatSignedCny(max)}"
        }

        val markerTone = currentSpreadCny?.let { cur ->
            when {
                cur < p25 -> ValuationCardTone.DISCOUNT
                cur > p75 -> ValuationCardTone.PREMIUM
                else -> ValuationCardTone.PRIMARY
            }
        } ?: ValuationCardTone.PRIMARY

        return ValuationWhiskerModel(
            titleText = "市场溢价分布区间",
            positioningText = positioningText,
            minLabel = "最低 ${VpsValuationEngine.formatSignedCny(min)}",
            medianLabel = "中位 ${VpsValuationEngine.formatSignedCny(median)}",
            maxLabel = "最高 ${VpsValuationEngine.formatSignedCny(max)}",
            p25Fraction = frac(p25),
            medianFraction = frac(median),
            p75Fraction = frac(p75),
            currentMarkerFraction = currentFraction,
            currentMarkerLabel = currentSpreadCny?.let { currentMarkerLabel },
            currentMarkerTone = markerTone,
        )
    }

    private fun buildMarketSampleItems(
        dist: TradePremiumDistribution,
        maxSamples: Int,
    ): List<ValuationMarketSampleItem> {
        val rows = ArrayList<ValuationMarketSampleItem>(maxSamples)
        for (obs in dist.observations) {
            if (rows.size >= maxSamples) break
            rows += formatSpreadSampleItem(obs)
        }
        if (rows.size < maxSamples) {
            for (askObs in dist.askOnlyObservations) {
                if (rows.size >= maxSamples) break
                rows += formatAskSampleItem(askObs)
            }
        }
        return rows
    }

    private fun formatSpreadSampleItem(obs: TradePremiumObservation): ValuationMarketSampleItem {
        val metaParts = buildList {
            obs.askPriceCny?.let { ask ->
                add(if (obs.isAskDerived) "约¥${formatCompactCny(ask)}" else "总¥${formatCompactCny(ask)}")
            }
            if (obs.isDerived) add("推算")
            if (obs.isClosedSold) add("已出") else add(obs.source.label)
        }
        return ValuationMarketSampleItem(
            badgeText = VpsValuationEngine.formatSignedCny(obs.premiumDeltaCny),
            badgeTone = toneForSpread(obs.spreadStatus),
            title = sanitizeSingleLine(obs.title, 48),
            metaText = metaParts.joinToString(" · "),
        )
    }

    private fun formatAskSampleItem(obs: TradeAskPriceObservation): ValuationMarketSampleItem {
        val metaParts = buildList {
            if (obs.isClosedSold) add("已出") else add(obs.source.label)
            if (obs.isAskDerived) add("推算")
        }
        val prefix = if (obs.isAskDerived) "约¥" else "¥"
        return ValuationMarketSampleItem(
            badgeText = "$prefix${formatCompactCny(obs.askPriceCny)}",
            badgeTone = ValuationCardTone.PAR,
            title = sanitizeSingleLine(obs.title, 48),
            metaText = metaParts.joinToString(" · "),
        )
    }

    // ── Bitmap Creation & Layout Height Measurement ──────────────────────────────────────────

    internal fun measureCardLogicalHeight(model: ValuationCardPresentationModel): Float {
        var h = OUTER_INSET_DP * 2f + CARD_PAD_TOP_DP + CARD_PAD_BOTTOM_DP
        h += 42f // Masthead header
        h += 14f // Post-header spacing

        if (model.hero != null) {
            h += 134f // Hero KPI + Radial Gauge + Cycle Timeline box
            h += 10f
            h += 54f // 3-column parameter tiles
            h += 12f
        }

        model.transfer?.let { tr ->
            h += 20f // Section title row
            h += 7f
            h += 58f // 3-column transfer deal tiles
            if (!tr.feeSummaryText.isNullOrBlank()) {
                h += 7f + 28f
            }
            h += 12f
        }

        model.market?.let { mk ->
            if (!model.isMarketOnly) {
                h += 11f // Divider + gap
                h += 22f // Market section header
                h += 8f
            }
            if (mk.currentTopicHeadline != null) {
                h += 46f + 8f
            }
            if (mk.spreadMetric != null || mk.askMetric != null) {
                h += 68f + 8f
            }
            if (mk.whisker != null) {
                h += 56f + 8f
            }
            if (mk.premiumCount + mk.parCount + mk.discountCount > 0) {
                h += 32f + 6f
            } else {
                h += 18f + 4f
            }
            if (mk.samples.isNotEmpty()) {
                h += 18f // Samples header
                h += mk.samples.size * 34f // 30dp row + 4dp gap
                h += 4f
            }
            h += 6f
        }

        h += 26f // Hairline divider + editorial footer
        return h.coerceAtLeast(220f)
    }

    private fun renderModelToBitmap(
        model: ValuationCardPresentationModel,
        palette: CardPalette,
    ): Bitmap? {
        val logicalHeight = measureCardLogicalHeight(model)
        val widthPx = (LOGICAL_WIDTH_DP * DENSITY_SCALE).roundToInt().coerceAtLeast(1)
        val heightPx = (logicalHeight * DENSITY_SCALE).roundToInt().coerceAtLeast(1)
        val bitmap: Bitmap? = runCatching {
            Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (bitmap == null) return null
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)
        canvas.scale(DENSITY_SCALE, DENSITY_SCALE)
        drawFullCard(
            canvas = canvas,
            model = model,
            palette = palette,
            logicalHeight = logicalHeight,
            recordedTexts = null,
        )
        return bitmap
    }

    private fun drawFullCard(
        canvas: Canvas,
        model: ValuationCardPresentationModel,
        palette: CardPalette,
        logicalHeight: Float,
        recordedTexts: MutableList<String>?,
    ) {
        val session = TextDrawSession(recordedTexts)
        val cardRect = RectF(
            OUTER_INSET_DP,
            OUTER_INSET_DP,
            LOGICAL_WIDTH_DP - OUTER_INSET_DP,
            logicalHeight - OUTER_INSET_DP,
        )
        val accentPair = accentGradientFor(model.headerTone, palette)

        // Base rounded card fill
        drawFilledRoundRect(canvas, cardRect, CARD_CORNER_DP, palette.cardSurface)

        // Clipped top atmospheric wash + semantic top accent ribbon
        val clipPath = Path().apply {
            addRoundRect(cardRect, CARD_CORNER_DP, CARD_CORNER_DP, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)

        val washRect = RectF(cardRect.left, cardRect.top, cardRect.right, cardRect.top + 128f)
        val washPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                cardRect.left,
                cardRect.top,
                cardRect.left,
                washRect.bottom,
                withAlpha(accentPair.first, palette.topWashAlpha),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(washRect, washPaint)

        val ribbonRect = RectF(cardRect.left, cardRect.top, cardRect.right, cardRect.top + 4f)
        val ribbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                ribbonRect.left,
                ribbonRect.top,
                ribbonRect.right,
                ribbonRect.top,
                accentPair.first,
                accentPair.second,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(ribbonRect, ribbonPaint)
        canvas.restore()

        // Crisp architectural outer hairline border
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.cardBorder
            style = Paint.Style.STROKE
            strokeWidth = 1.1f
        }
        canvas.drawRoundRect(cardRect, CARD_CORNER_DP, CARD_CORNER_DP, borderPaint)

        val contentLeft = OUTER_INSET_DP + CARD_PAD_H_DP
        val contentWidth = LOGICAL_WIDTH_DP - (OUTER_INSET_DP + CARD_PAD_H_DP) * 2f
        var y = OUTER_INSET_DP + CARD_PAD_TOP_DP

        // ── 1. Editorial Header Masthead ──────────────────────────────────────────
        drawHeaderMasthead(
            canvas = canvas,
            left = contentLeft,
            top = y,
            width = contentWidth,
            model = model,
            palette = palette,
            session = session,
        )
        y += 42f + 14f

        // ── 2. Hero Valuation Panel & Parameter Strip ─────────────────────────────
        model.hero?.let { hero ->
            drawHeroValuationPanel(
                canvas = canvas,
                left = contentLeft,
                top = y,
                width = contentWidth,
                hero = hero,
                tone = model.headerTone,
                palette = palette,
                session = session,
            )
            y += 134f + 10f

            drawThreeColumnKpiRow(
                canvas = canvas,
                left = contentLeft,
                top = y,
                width = contentWidth,
                height = 54f,
                cells = hero.parameterTiles,
                accentTone = model.headerTone,
                palette = palette,
                session = session,
            )
            y += 54f + 12f
        }

        // ── 3. Transfer Deal Breakdown ────────────────────────────────────────────
        model.transfer?.let { transfer ->
            y = drawTransferSection(
                canvas = canvas,
                left = contentLeft,
                top = y,
                width = contentWidth,
                transfer = transfer,
                tone = model.headerTone,
                palette = palette,
                session = session,
            )
            y += 12f
        }

        // ── 4. Same-Model Market Reference Section ────────────────────────────────
        model.market?.let { market ->
            if (!model.isMarketOnly) {
                drawHairlineDivider(canvas, contentLeft, y, contentWidth, palette)
                y += 11f
            }
            y = drawMarketSection(
                canvas = canvas,
                left = contentLeft,
                top = y,
                width = contentWidth,
                market = market,
                showSectionHeader = !model.isMarketOnly,
                palette = palette,
                session = session,
            )
            y += 6f
        }

        // ── 5. Editorial Footer ───────────────────────────────────────────────────
        val footerTop = (logicalHeight - OUTER_INSET_DP - CARD_PAD_BOTTOM_DP - 22f).coerceAtLeast(y)
        drawFooter(
            canvas = canvas,
            left = contentLeft,
            top = footerTop,
            width = contentWidth,
            model = model,
            palette = palette,
            session = session,
        )
    }

    // ── Section Drawing Implementations ──────────────────────────────────────────────────────

    private fun drawHeaderMasthead(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        model: ValuationCardPresentationModel,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val accent = accentColorFor(model.headerTone, palette)
        val (pillBg, pillFg) = pillColorsFor(model.headerTone, palette)

        // Icon squircle
        val iconSize = 38f
        val iconRect = RectF(left, top + 2f, left + iconSize, top + 2f + iconSize)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = iconRect,
            radius = 11f,
            fillColor = withAlpha(accent, palette.iconTileFillAlpha),
            strokeColor = withAlpha(accent, palette.iconTileBorderAlpha),
            strokeWidth = 0.9f,
        )
        if (model.isMarketOnly) {
            drawMarketChartIcon(canvas, iconRect.centerX(), iconRect.centerY(), accent)
        } else {
            drawValuationCalcIcon(canvas, iconRect.centerX(), iconRect.centerY(), accent)
        }

        // Semantic status pill on right
        val pillMaxW = 192f
        val pillH = 25f
        val measuredPillW = measurePillWidth(model.headerPillText, 10.6f, padH = 11f).coerceIn(66f, pillMaxW)
        val pillLeft = left + width - measuredPillW
        val pillTop = top + (42f - pillH) / 2f
        drawTagPillAutoFit(
            canvas = canvas,
            left = pillLeft,
            top = pillTop,
            width = measuredPillW,
            height = pillH,
            text = model.headerPillText,
            preferredSp = 10.6f,
            minSp = 8.6f,
            bgColor = pillBg,
            fgColor = pillFg,
            borderColor = withAlpha(accent, 0.24f),
            cornerRadius = pillH / 2f,
            session = session,
        )

        // Title + Subtitle
        val textLeft = left + iconSize + 11f
        val textMaxW = (pillLeft - textLeft - 10f).coerceAtLeast(110f)
        drawEllipsizedText(
            canvas = canvas,
            text = model.title,
            x = textLeft,
            centerY = top + 13.5f,
            maxWidth = textMaxW,
            textSp = 15.2f,
            color = palette.onSurface,
            bold = true,
            session = session,
        )
        drawEllipsizedText(
            canvas = canvas,
            text = model.subtitle,
            x = textLeft,
            centerY = top + 31.5f,
            maxWidth = textMaxW,
            textSp = 10.3f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    private fun drawHeroValuationPanel(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        hero: ValuationHeroModel,
        tone: ValuationCardTone,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val height = 134f
        val rect = RectF(left, top, left + width, top + height)
        val accentPair = accentGradientFor(tone, palette)
        val accent = accentPair.first

        // Subtle tinted gradient surface
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                rect.left,
                rect.top,
                rect.right,
                rect.bottom,
                palette.heroSurfaceStart,
                palette.heroSurfaceEnd,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRoundRect(rect, 15f, 15f, bgPaint)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = withAlpha(accent, palette.heroBorderAlpha)
            style = Paint.Style.STROKE
            strokeWidth = 0.95f
        }
        canvas.drawRoundRect(rect, 15f, 15f, strokePaint)

        val innerLeft = left + 16f
        val innerRight = left + width - 16f
        val innerWidth = innerRight - innerLeft

        // Right circular progress gauge
        val gaugeDiameter = 64f
        val gaugeCx = innerRight - gaugeDiameter / 2f
        val gaugeCy = top + 14f + gaugeDiameter / 2f
        drawRadialCycleGauge(
            canvas = canvas,
            cx = gaugeCx,
            cy = gaugeCy,
            diameter = gaugeDiameter,
            ratio = hero.remainingRatio,
            percentText = hero.gaugePercentText,
            captionText = hero.gaugeCaptionText,
            accentStart = accentPair.first,
            accentEnd = accentPair.second,
            palette = palette,
            session = session,
        )

        // Left Hero KPI value
        val heroTextMaxW = (innerWidth - gaugeDiameter - 16f).coerceAtLeast(160f)
        drawEllipsizedText(
            canvas = canvas,
            text = hero.primaryLabel,
            x = innerLeft,
            centerY = top + 20f,
            maxWidth = heroTextMaxW,
            textSp = 10.4f,
            color = palette.onSurfaceVariant,
            bold = true,
            session = session,
        )

        // Split currency prefix + oversized tabular numeral
        session.recordOnly(hero.primaryCombinedText)
        val prefixPaint = textPaint(19f, accent, bold = true)
        var numSp = 30f
        var numPaint = textPaint(numSp, palette.onSurface, bold = true)
        val prefixW = prefixPaint.measureText(hero.currencyPrefix)
        while (numSp > 20f && (prefixW + 2.5f + numPaint.measureText(hero.primaryNumericText)) > heroTextMaxW) {
            numSp -= 1f
            numPaint = textPaint(numSp, palette.onSurface, bold = true)
        }
        val numBaseline = baselineForCenterY(numPaint, top + 47f)
        canvas.drawText(hero.currencyPrefix, innerLeft, numBaseline - 1.5f, prefixPaint)
        canvas.drawText(hero.primaryNumericText, innerLeft + prefixW + 2.5f, numBaseline, numPaint)

        drawEllipsizedText(
            canvas = canvas,
            text = hero.sublineText,
            x = innerLeft,
            centerY = top + 73f,
            maxWidth = heroTextMaxW,
            textSp = 10.3f,
            color = palette.onSurfaceVariant,
            bold = false,
            session = session,
        )

        // Divider + Cycle Timeline Footer inside Hero
        val divY = top + 92f
        drawHairlineDivider(canvas, innerLeft, divY, innerWidth, palette)

        // Subtle progress bar micro-track along the bottom edge of divider
        val barTop = divY + 10f
        val dotCy = barTop + 10f
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            style = Paint.Style.FILL
        }
        canvas.drawCircle(innerLeft + 3.5f, dotCy, 3f, dotPaint)

        val dateMaxW = innerWidth * 0.48f
        drawEllipsizedText(
            canvas = canvas,
            text = hero.dateRangeText,
            x = innerLeft + 11f,
            centerY = dotCy,
            maxWidth = dateMaxW,
            textSp = 10.3f,
            color = palette.onSurfaceVariant,
            bold = false,
            session = session,
        )
        drawRightAlignedText(
            canvas = canvas,
            text = hero.remainingSummaryText,
            rightX = innerRight,
            centerY = dotCy,
            maxWidth = innerWidth - dateMaxW - 16f,
            textSp = 10.3f,
            color = accent,
            bold = true,
            session = session,
        )
    }

    private fun drawRadialCycleGauge(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        diameter: Float,
        ratio: Float,
        percentText: String,
        captionText: String,
        accentStart: Int,
        accentEnd: Int,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val strokeW = 5.4f
        val r = (diameter - strokeW) / 2f
        val arcRect = RectF(cx - r, cy - r, cx + r, cy + r)

        // Subtle inner disk
        val diskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.cardSurface
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, r - strokeW * 0.4f, diskPaint)

        // Background track ring
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.gaugeTrack
            style = Paint.Style.STROKE
            strokeWidth = strokeW
        }
        canvas.drawCircle(cx, cy, r, trackPaint)

        // Active sweep arc
        val clamped = ratio.coerceIn(0f, 1f)
        if (clamped > 0.004f) {
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                strokeCap = Paint.Cap.ROUND
                shader = LinearGradient(
                    cx - r,
                    cy - r,
                    cx + r,
                    cy + r,
                    accentStart,
                    accentEnd,
                    Shader.TileMode.CLAMP,
                )
            }
            val sweepAngle = (clamped * 360f).coerceAtLeast(4f)
            canvas.drawArc(arcRect, -90f, sweepAngle, false, arcPaint)
        }

        drawAutoFitCenteredText(
            canvas = canvas,
            text = percentText,
            centerX = cx,
            centerY = cy - 4.5f,
            maxWidth = diameter - strokeW * 2f - 6f,
            preferredSp = 11.8f,
            minSp = 9.0f,
            color = palette.onSurface,
            bold = true,
            session = session,
        )
        drawAutoFitCenteredText(
            canvas = canvas,
            text = captionText,
            centerX = cx,
            centerY = cy + 9.5f,
            maxWidth = diameter - strokeW * 2f - 4f,
            preferredSp = 8.2f,
            minSp = 7.2f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    private fun drawThreeColumnKpiRow(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        cells: List<ValuationCardKpiCell>,
        accentTone: ValuationCardTone,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        if (cells.isEmpty()) return
        val gap = 8f
        val colW = (width - gap * (cells.size - 1)) / cells.size.toFloat()
        val accent = accentColorFor(accentTone, palette)

        cells.forEachIndexed { idx, cell ->
            val cellLeft = left + idx * (colW + gap)
            val rect = RectF(cellLeft, top, cellLeft + colW, top + height)
            val fill = if (cell.highlighted) {
                withAlpha(accent, palette.highlightTileAlpha)
            } else {
                palette.surfaceLow
            }
            val border = if (cell.highlighted) {
                withAlpha(accent, 0.34f)
            } else {
                palette.outlineSubtle
            }
            drawFilledStrokedRoundRect(
                canvas = canvas,
                rect = rect,
                radius = 11f,
                fillColor = fill,
                strokeColor = border,
                strokeWidth = if (cell.highlighted) 0.95f else 0.75f,
            )

            val padH = 10f
            val innerMaxW = (colW - padH * 2f).coerceAtLeast(40f)
            drawEllipsizedText(
                canvas = canvas,
                text = cell.label,
                x = cellLeft + padH,
                centerY = top + 12.5f,
                maxWidth = innerMaxW,
                textSp = 9.4f,
                color = if (cell.highlighted) accent else palette.onSurfaceMuted,
                bold = cell.highlighted,
                session = session,
            )
            drawAutoFitText(
                canvas = canvas,
                text = cell.value,
                x = cellLeft + padH,
                centerY = top + 29.5f,
                maxWidth = innerMaxW,
                preferredSp = 13.0f,
                minSp = 10.0f,
                color = palette.onSurface,
                bold = true,
                session = session,
            )
            drawAutoFitText(
                canvas = canvas,
                text = cell.subline,
                x = cellLeft + padH,
                centerY = top + height - 10.5f,
                maxWidth = innerMaxW,
                preferredSp = 9.0f,
                minSp = 7.6f,
                color = palette.onSurfaceVariant,
                bold = false,
                session = session,
            )
        }
    }

    private fun drawTransferSection(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        transfer: ValuationTransferModel,
        tone: ValuationCardTone,
        palette: CardPalette,
        session: TextDrawSession,
    ): Float {
        var y = top
        val accent = accentColorFor(tone, palette)

        drawSectionBarHeader(
            canvas = canvas,
            left = left,
            top = y,
            width = width,
            title = "交易溢价核算",
            accentColor = accent,
            rightBadges = listOf(
                Triple(transfer.basisBadgeText, palette.surfaceHigh, palette.onSurfaceVariant),
            ),
            palette = palette,
            session = session,
        )
        y += 20f + 7f

        drawThreeColumnKpiRow(
            canvas = canvas,
            left = left,
            top = y,
            width = width,
            height = 58f,
            cells = transfer.metrics,
            accentTone = tone,
            palette = palette,
            session = session,
        )
        y += 58f

        transfer.feeSummaryText?.takeIf { it.isNotBlank() }?.let { feeText ->
            y += 7f
            val barRect = RectF(left, y, left + width, y + 28f)
            drawFilledStrokedRoundRect(
                canvas = canvas,
                rect = barRect,
                radius = 9f,
                fillColor = palette.surfaceLow,
                strokeColor = palette.outlineSubtle,
                strokeWidth = 0.75f,
            )
            drawAutoFitText(
                canvas = canvas,
                text = feeText,
                x = left + 10f,
                centerY = barRect.centerY(),
                maxWidth = width - 20f,
                preferredSp = 9.8f,
                minSp = 8.4f,
                color = palette.onSurfaceVariant,
                bold = false,
                session = session,
            )
            y += 28f
        }

        return y
    }

    private fun drawMarketSection(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        market: ValuationMarketModel,
        showSectionHeader: Boolean,
        palette: CardPalette,
        session: TextDrawSession,
    ): Float {
        var y = top

        if (showSectionHeader) {
            val badges = buildList {
                if (market.queryBadge.isNotBlank()) {
                    add(Triple(market.queryBadge, palette.tradeContainer, palette.onTradeContainer))
                }
                add(Triple(market.sourceBadge, palette.surfaceHigh, palette.onSurfaceVariant))
            }
            drawSectionBarHeader(
                canvas = canvas,
                left = left,
                top = y,
                width = width,
                title = "同款市场溢价参考",
                accentColor = palette.tradeAccent,
                rightBadges = badges,
                palette = palette,
                session = session,
            )
            y += 22f + 8f
        }

        // Optional Current Topic Pricing Banner (Market-Only mode)
        if (market.currentTopicHeadline != null) {
            val boxH = 46f
            val boxRect = RectF(left, y, left + width, y + boxH)
            drawFilledStrokedRoundRect(
                canvas = canvas,
                rect = boxRect,
                radius = 11f,
                fillColor = withAlpha(palette.primary, palette.highlightTileAlpha),
                strokeColor = withAlpha(palette.primary, 0.25f),
                strokeWidth = 0.85f,
            )
            val stripeRect = RectF(left + 6f, y + 8f, left + 9.5f, y + boxH - 8f)
            drawFilledRoundRect(canvas, stripeRect, 2f, palette.primary)

            val pillW = measurePillWidth("本帖估算", 9.0f, padH = 7f)
            drawTagPillAutoFit(
                canvas = canvas,
                left = left + 16f,
                top = y + 7f,
                width = pillW,
                height = 17f,
                text = "本帖估算",
                preferredSp = 9.0f,
                minSp = 8.0f,
                bgColor = palette.primaryContainer,
                fgColor = palette.onPrimaryContainer,
                borderColor = Color.TRANSPARENT,
                cornerRadius = 8.5f,
                session = session,
            )
            drawEllipsizedText(
                canvas = canvas,
                text = market.currentTopicHeadline,
                x = left + 16f + pillW + 7f,
                centerY = y + 15.5f,
                maxWidth = width - 26f - pillW - 7f,
                textSp = 11.4f,
                color = palette.onSurface,
                bold = true,
                session = session,
            )
            market.currentTopicDetail?.let { detail ->
                drawEllipsizedText(
                    canvas = canvas,
                    text = detail,
                    x = left + 16f,
                    centerY = y + 34.5f,
                    maxWidth = width - 26f,
                    textSp = 9.8f,
                    color = palette.onSurfaceVariant,
                    bold = false,
                    session = session,
                )
            }
            y += boxH + 8f
        }

        // Market KPI Bento Tiles (Spread Median + Ask Median)
        val spreadMetric = market.spreadMetric
        val askMetric = market.askMetric
        if (spreadMetric != null || askMetric != null) {
            val boxH = 68f
            when {
                spreadMetric != null && askMetric != null -> {
                    val gap = 10f
                    val halfW = (width - gap) / 2f
                    drawMarketMetricBento(
                        canvas = canvas,
                        left = left,
                        top = y,
                        width = halfW,
                        height = boxH,
                        metric = spreadMetric,
                        valueColor = accentColorFor(market.spreadTone, palette),
                        accentColor = accentColorFor(market.spreadTone, palette),
                        palette = palette,
                        session = session,
                    )
                    drawMarketMetricBento(
                        canvas = canvas,
                        left = left + halfW + gap,
                        top = y,
                        width = halfW,
                        height = boxH,
                        metric = askMetric,
                        valueColor = palette.onSurface,
                        accentColor = palette.primary,
                        palette = palette,
                        session = session,
                    )
                }
                spreadMetric != null -> {
                    drawMarketMetricBento(
                        canvas = canvas,
                        left = left,
                        top = y,
                        width = width,
                        height = boxH,
                        metric = spreadMetric,
                        valueColor = accentColorFor(market.spreadTone, palette),
                        accentColor = accentColorFor(market.spreadTone, palette),
                        palette = palette,
                        session = session,
                    )
                }
                askMetric != null -> {
                    drawMarketMetricBento(
                        canvas = canvas,
                        left = left,
                        top = y,
                        width = width,
                        height = boxH,
                        metric = askMetric,
                        valueColor = palette.primary,
                        accentColor = palette.primary,
                        palette = palette,
                        session = session,
                    )
                }
            }
            y += boxH + 8f
        }

        // Box-and-Whisker Market Positioning Plot
        market.whisker?.let { whisker ->
            drawWhiskerPlotBox(
                canvas = canvas,
                left = left,
                top = y,
                width = width,
                height = 56f,
                whisker = whisker,
                palette = palette,
                session = session,
            )
            y += 56f + 8f
        }

        // Sentiment Proportion Bar + Coverage Metadata
        val totalSentiment = market.premiumCount + market.parCount + market.discountCount
        if (totalSentiment > 0) {
            drawSentimentDistributionBar(
                canvas = canvas,
                left = left,
                top = y,
                width = width,
                premiumCount = market.premiumCount,
                parCount = market.parCount,
                discountCount = market.discountCount,
                coverageText = market.coverageSummaryText,
                palette = palette,
                session = session,
            )
            y += 32f + 6f
        } else {
            drawEllipsizedText(
                canvas = canvas,
                text = market.coverageSummaryText,
                x = left,
                centerY = y + 9f,
                maxWidth = width,
                textSp = 9.6f,
                color = palette.onSurfaceMuted,
                bold = false,
                session = session,
            )
            y += 18f + 4f
        }

        // Compact Recent Sample Listing Rows
        if (market.samples.isNotEmpty()) {
            drawEllipsizedText(
                canvas = canvas,
                text = "近期同款参考样本",
                x = left,
                centerY = y + 7f,
                maxWidth = width,
                textSp = 9.8f,
                color = palette.onSurfaceMuted,
                bold = true,
                session = session,
            )
            y += 18f

            for (sample in market.samples) {
                drawSampleRow(
                    canvas = canvas,
                    left = left,
                    top = y,
                    width = width,
                    height = 30f,
                    sample = sample,
                    palette = palette,
                    session = session,
                )
                y += 34f
            }
            y += 4f
        }

        return y
    }

    private fun drawMarketMetricBento(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        metric: ValuationCardKpiCell,
        valueColor: Int,
        accentColor: Int,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val rect = RectF(left, top, left + width, top + height)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = rect,
            radius = 12f,
            fillColor = if (metric.highlighted) {
                withAlpha(accentColor, palette.highlightTileAlpha)
            } else {
                palette.surfaceLow
            },
            strokeColor = if (metric.highlighted) {
                withAlpha(accentColor, 0.28f)
            } else {
                palette.outlineSubtle
            },
            strokeWidth = 0.85f,
        )

        val padH = 12f
        val innerW = (width - padH * 2f).coerceAtLeast(60f)
        drawEllipsizedText(
            canvas = canvas,
            text = metric.label,
            x = left + padH,
            centerY = top + 14f,
            maxWidth = innerW,
            textSp = 9.8f,
            color = palette.onSurfaceVariant,
            bold = true,
            session = session,
        )
        drawAutoFitText(
            canvas = canvas,
            text = metric.value,
            x = left + padH,
            centerY = top + 36f,
            maxWidth = innerW,
            preferredSp = 20.5f,
            minSp = 15.0f,
            color = valueColor,
            bold = true,
            session = session,
        )
        drawEllipsizedText(
            canvas = canvas,
            text = metric.subline,
            x = left + padH,
            centerY = top + height - 11.5f,
            maxWidth = innerW,
            textSp = 9.4f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    private fun drawWhiskerPlotBox(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        whisker: ValuationWhiskerModel,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val rect = RectF(left, top, left + width, top + height)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = rect,
            radius = 11f,
            fillColor = palette.surfaceLow,
            strokeColor = palette.outlineSubtle,
            strokeWidth = 0.8f,
        )

        val padH = 12f
        val innerLeft = left + padH
        val innerRight = left + width - padH
        val innerW = innerRight - innerLeft

        // Top row: Title on left, positioning badge/text on right
        val titleMaxW = innerW * 0.36f
        drawEllipsizedText(
            canvas = canvas,
            text = whisker.titleText,
            x = innerLeft,
            centerY = top + 12.5f,
            maxWidth = titleMaxW,
            textSp = 9.5f,
            color = palette.onSurfaceMuted,
            bold = true,
            session = session,
        )
        val posColor = if (whisker.currentMarkerFraction != null) {
            accentColorFor(whisker.currentMarkerTone, palette)
        } else {
            palette.onSurfaceVariant
        }
        drawRightAlignedText(
            canvas = canvas,
            text = whisker.positioningText,
            rightX = innerRight,
            centerY = top + 12.5f,
            maxWidth = innerW - titleMaxW - 8f,
            textSp = 9.5f,
            color = posColor,
            bold = whisker.currentMarkerFraction != null,
            session = session,
        )

        // Track geometry
        val trackLeft = innerLeft + 4f
        val trackRight = innerRight - 4f
        val trackW = (trackRight - trackLeft).coerceAtLeast(40f)
        val trackY = top + 30f

        // Full min-max slim rail
        val railRect = RectF(trackLeft, trackY - 2f, trackRight, trackY + 2f)
        drawFilledRoundRect(canvas, railRect, 2f, palette.surfaceHighest)

        // P25..P75 IQR highlighted band
        val p25X = trackLeft + trackW * whisker.p25Fraction.coerceIn(0f, 1f)
        val p75X = trackLeft + trackW * whisker.p75Fraction.coerceIn(0f, 1f)
        val bandLeft = minOf(p25X, p75X)
        val bandRight = maxOf(p25X, p75X).coerceAtLeast(bandLeft + 4f)
        val iqrRect = RectF(bandLeft, trackY - 4.8f, bandRight, trackY + 4.8f)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = iqrRect,
            radius = 4.8f,
            fillColor = withAlpha(palette.primary, 0.24f),
            strokeColor = withAlpha(palette.primary, 0.55f),
            strokeWidth = 0.85f,
        )

        // Median vertical marker
        val medX = trackLeft + trackW * whisker.medianFraction.coerceIn(0f, 1f)
        val medPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.primary
            strokeWidth = 2.0f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(medX, trackY - 7f, medX, trackY + 7f, medPaint)

        // Optional current valuation/topic pin
        whisker.currentMarkerFraction?.let { frac ->
            val pinX = trackLeft + trackW * frac.coerceIn(0f, 1f)
            val pinColor = accentColorFor(whisker.currentMarkerTone, palette)
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = withAlpha(pinColor, 0.25f)
                style = Paint.Style.FILL
            }
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = pinColor
                style = Paint.Style.FILL
            }
            val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.cardSurface
                style = Paint.Style.FILL
            }
            canvas.drawCircle(pinX, trackY, 7.6f, haloPaint)
            canvas.drawCircle(pinX, trackY, 4.3f, dotPaint)
            canvas.drawCircle(pinX, trackY, 1.7f, corePaint)
        }

        // Bottom scale labels (align median tick label smoothly with median marker)
        val labelY = top + height - 10f
        val thirdW = innerW / 3f
        val clampedMedLabelX = medX.coerceIn(innerLeft + thirdW * 0.85f, innerRight - thirdW * 0.85f)
        drawEllipsizedText(
            canvas = canvas,
            text = whisker.minLabel,
            x = innerLeft,
            centerY = labelY,
            maxWidth = thirdW,
            textSp = 8.8f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
        drawAutoFitCenteredText(
            canvas = canvas,
            text = whisker.medianLabel,
            centerX = clampedMedLabelX,
            centerY = labelY,
            maxWidth = thirdW,
            preferredSp = 8.8f,
            minSp = 7.8f,
            color = palette.primary,
            bold = true,
            session = session,
        )
        drawRightAlignedText(
            canvas = canvas,
            text = whisker.maxLabel,
            rightX = innerRight,
            centerY = labelY,
            maxWidth = thirdW,
            textSp = 8.8f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    private fun drawSentimentDistributionBar(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        premiumCount: Int,
        parCount: Int,
        discountCount: Int,
        coverageText: String,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val total = (premiumCount + parCount + discountCount).coerceAtLeast(1)
        val segments = buildList {
            if (premiumCount > 0) add(premiumCount to palette.premiumAccent)
            if (parCount > 0) add(parCount to palette.primary)
            if (discountCount > 0) add(discountCount to palette.discountAccent)
        }

        val barH = 7f
        val gap = if (segments.size > 1) 2.5f else 0f
        val usableW = (width - gap * (segments.size - 1)).coerceAtLeast(20f)
        var sx = left
        segments.forEachIndexed { idx, (count, color) ->
            val segW = if (idx == segments.lastIndex) {
                (left + width - sx).coerceAtLeast(4f)
            } else {
                (usableW * (count.toFloat() / total.toFloat())).coerceAtLeast(6f)
            }
            drawFilledRoundRect(canvas, RectF(sx, top, sx + segW, top + barH), barH / 2f, color)
            sx += segW + gap
        }

        // Legend on left + coverage on right
        val legendY = top + 20f
        var lx = left
        val legendItems = listOf(
            Triple(palette.premiumAccent, "溢价 $premiumCount", premiumCount),
            Triple(palette.primary, "平出 $parCount", parCount),
            Triple(palette.discountAccent, "折价 $discountCount", discountCount),
        )
        val legendPaint = textPaint(9.4f, palette.onSurfaceVariant, bold = false)
        for ((dotColor, label, _) in legendItems) {
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = dotColor
                style = Paint.Style.FILL
            }
            canvas.drawCircle(lx + 3.2f, legendY, 3.0f, dotPaint)
            val safe = session.prepare(label)
            canvas.drawText(safe, lx + 9f, baselineForCenterY(legendPaint, legendY), legendPaint)
            lx += 9f + legendPaint.measureText(safe).coerceAtLeast(28f) + 10f
        }

        val covMaxW = (left + width - lx - 6f).coerceAtLeast(110f)
        drawRightAlignedText(
            canvas = canvas,
            text = coverageText,
            rightX = left + width,
            centerY = legendY,
            maxWidth = covMaxW,
            textSp = 9.2f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    private fun drawSampleRow(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        sample: ValuationMarketSampleItem,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val rect = RectF(left, top, left + width, top + height)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = rect,
            radius = 9f,
            fillColor = palette.surfaceLow,
            strokeColor = palette.outlineSubtle,
            strokeWidth = 0.7f,
        )

        val (pillBg, pillFg) = pillColorsFor(sample.badgeTone, palette)
        val badgeW = 64f
        val badgeH = 19f
        drawTagPillAutoFit(
            canvas = canvas,
            left = left + 7f,
            top = top + (height - badgeH) / 2f,
            width = badgeW,
            height = badgeH,
            text = sample.badgeText,
            preferredSp = 9.4f,
            minSp = 8.0f,
            bgColor = pillBg,
            fgColor = pillFg,
            borderColor = Color.TRANSPARENT,
            cornerRadius = 6.5f,
            session = session,
        )

        val rightMetaW = if (sample.metaText.isNotBlank()) {
            val mp = textPaint(9.0f, palette.onSurfaceMuted, bold = false)
            mp.measureText(sample.metaText).coerceIn(48f, 118f)
        } else {
            0f
        }
        val titleLeft = left + 7f + badgeW + 8f
        val titleMaxW = (left + width - 9f - rightMetaW - (if (rightMetaW > 0f) 8f else 0f) - titleLeft)
            .coerceAtLeast(80f)

        drawEllipsizedText(
            canvas = canvas,
            text = sample.title,
            x = titleLeft,
            centerY = top + height / 2f,
            maxWidth = titleMaxW,
            textSp = 10.2f,
            color = palette.onSurface,
            bold = false,
            session = session,
        )

        if (sample.metaText.isNotBlank()) {
            drawRightAlignedText(
                canvas = canvas,
                text = sample.metaText,
                rightX = left + width - 9f,
                centerY = top + height / 2f,
                maxWidth = rightMetaW + 4f,
                textSp = 9.0f,
                color = palette.onSurfaceMuted,
                bold = false,
                session = session,
            )
        }
    }

    private fun drawSectionBarHeader(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        title: String,
        accentColor: Int,
        rightBadges: List<Triple<String, Int, Int>>,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        val cy = top + 10f
        val barRect = RectF(left, cy - 6f, left + 3.2f, cy + 6f)
        drawFilledRoundRect(canvas, barRect, 1.6f, accentColor)

        var rightCursor = left + width
        for ((badgeText, bg, fg) in rightBadges.asReversed()) {
            val bw = measurePillWidth(badgeText, 9.2f, padH = 8f).coerceIn(42f, 138f)
            val bh = 18.5f
            val bl = rightCursor - bw
            drawTagPillAutoFit(
                canvas = canvas,
                left = bl,
                top = cy - bh / 2f,
                width = bw,
                height = bh,
                text = badgeText,
                preferredSp = 9.2f,
                minSp = 8.0f,
                bgColor = bg,
                fgColor = fg,
                borderColor = Color.TRANSPARENT,
                cornerRadius = bh / 2f,
                session = session,
            )
            rightCursor = bl - 6f
        }

        val titleLeft = left + 9f
        val titleMaxW = (rightCursor - titleLeft - 6f).coerceAtLeast(100f)
        drawEllipsizedText(
            canvas = canvas,
            text = title,
            x = titleLeft,
            centerY = cy,
            maxWidth = titleMaxW,
            textSp = 11.8f,
            color = palette.onSurface,
            bold = true,
            session = session,
        )
    }

    private fun drawFooter(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        model: ValuationCardPresentationModel,
        palette: CardPalette,
        session: TextDrawSession,
    ) {
        drawHairlineDivider(canvas, left, top, width, palette)
        val cy = top + 14.5f

        // Minimalist Anode pulse emblem dot
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = withAlpha(palette.primary, 0.24f)
            style = Paint.Style.FILL
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.primary
            style = Paint.Style.FILL
        }
        canvas.drawCircle(left + 4.5f, cy, 4.5f, ringPaint)
        canvas.drawCircle(left + 4.5f, cy, 2.3f, dotPaint)

        val brandText = session.prepare(model.footerBrandText)
        val brandPaint = textPaint(9.4f, palette.onSurfaceVariant, bold = true)
        canvas.drawText(brandText, left + 13f, baselineForCenterY(brandPaint, cy), brandPaint)

        val dateRaw = " · ${model.footerDateText}"
        session.recordOnly(model.footerDateText)
        val datePaint = textPaint(9.2f, palette.onSurfaceMuted, bold = false)
        val brandW = brandPaint.measureText(brandText)
        canvas.drawText(dateRaw, left + 13f + brandW, baselineForCenterY(datePaint, cy), datePaint)

        drawRightAlignedText(
            canvas = canvas,
            text = model.footerDisclaimerText,
            rightX = left + width,
            centerY = cy,
            maxWidth = width * 0.48f,
            textSp = 9.0f,
            color = palette.onSurfaceMuted,
            bold = false,
            session = session,
        )
    }

    // ── Vector Glyph Drawings ────────────────────────────────────────────────────────────────

    private fun drawValuationCalcIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.65f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val body = RectF(cx - 7.5f, cy - 9f, cx + 7.5f, cy + 9f)
        canvas.drawRoundRect(body, 2.6f, 2.6f, stroke)
        // Display screen strip
        val screen = RectF(cx - 4.5f, cy - 6f, cx + 4.5f, cy - 2.6f)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(screen, 1.0f, 1.0f, fill)
        // 2x2 keypad dots
        val dotXs = floatArrayOf(cx - 3.3f, cx, cx + 3.3f)
        val dotYs = floatArrayOf(cy + 1.2f, cy + 5.0f)
        for (dy in dotYs) {
            for (dx in dotXs) {
                canvas.drawCircle(dx, dy, 1.15f, fill)
            }
        }
    }

    private fun drawMarketChartIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val baseY = cy + 7.5f
        canvas.drawRoundRect(RectF(cx - 8f, cy + 1f, cx - 4.2f, baseY), 1.4f, 1.4f, fill)
        canvas.drawRoundRect(RectF(cx - 1.9f, cy - 3.5f, cx + 1.9f, baseY), 1.4f, 1.4f, fill)
        canvas.drawRoundRect(RectF(cx + 4.2f, cy - 7.5f, cx + 8f, baseY), 1.4f, 1.4f, fill)
    }

    // ── Canvas Primitives & Text Helpers ─────────────────────────────────────────────────────

    private class TextDrawSession(
        private val sink: MutableList<String>?,
    ) {
        fun prepare(raw: String): String {
            sink?.add(raw)
            return raw
        }

        fun recordOnly(raw: String) {
            sink?.add(raw)
        }
    }

    private fun drawFilledRoundRect(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        fillColor: Int,
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    private fun drawFilledStrokedRoundRect(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        fillColor: Int,
        strokeColor: Int,
        strokeWidth: Float,
    ) {
        drawFilledRoundRect(canvas, rect, radius, fillColor)
        if (Color.alpha(strokeColor) > 0 && strokeWidth > 0f) {
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
            }
            canvas.drawRoundRect(rect, radius, radius, stroke)
        }
    }

    private fun drawHairlineDivider(
        canvas: Canvas,
        left: Float,
        y: Float,
        width: Float,
        palette: CardPalette,
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 0.85f
            shader = LinearGradient(
                left,
                y,
                left + width,
                y,
                intArrayOf(
                    Color.TRANSPARENT,
                    palette.outlineSubtle,
                    palette.outlineSubtle,
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.10f, 0.90f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawLine(left, y, left + width, y, paint)
    }

    private fun measurePillWidth(text: String, textSp: Float, padH: Float): Float {
        val p = textPaint(textSp, Color.BLACK, bold = true)
        return p.measureText(text) + padH * 2f
    }

    private fun drawTagPillAutoFit(
        canvas: Canvas,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        text: String,
        preferredSp: Float,
        minSp: Float,
        bgColor: Int,
        fgColor: Int,
        borderColor: Int,
        cornerRadius: Float,
        session: TextDrawSession,
    ) {
        val rect = RectF(left, top, left + width, top + height)
        drawFilledStrokedRoundRect(
            canvas = canvas,
            rect = rect,
            radius = cornerRadius,
            fillColor = bgColor,
            strokeColor = borderColor,
            strokeWidth = 0.75f,
        )
        drawAutoFitCenteredText(
            canvas = canvas,
            text = text,
            centerX = left + width / 2f,
            centerY = top + height / 2f,
            maxWidth = (width - 10f).coerceAtLeast(24f),
            preferredSp = preferredSp,
            minSp = minSp,
            color = fgColor,
            bold = true,
            session = session,
        )
    }

    private fun textPaint(textSp: Float, color: Int, bold: Boolean): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.textSize = textSp
            this.color = color
            this.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            this.fontFeatureSettings = "tnum"
        }

    private fun baselineForCenterY(paint: Paint, centerY: Float): Float {
        val fm = paint.fontMetrics ?: return centerY
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    private fun drawAutoFitCenteredText(
        canvas: Canvas,
        text: String,
        centerX: Float,
        centerY: Float,
        maxWidth: Float,
        preferredSp: Float,
        minSp: Float,
        color: Int,
        bold: Boolean,
        session: TextDrawSession,
    ) {
        val safeText = session.prepare(text)
        var sp = preferredSp
        var paint = textPaint(sp, color, bold)
        while (sp > minSp && paint.measureText(safeText) > maxWidth) {
            sp = (sp - 0.5f).coerceAtLeast(minSp)
            paint = textPaint(sp, color, bold)
        }
        val fitted = ellipsizeToWidth(safeText, paint, maxWidth)
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(fitted, centerX, baselineForCenterY(paint, centerY), paint)
    }

    private fun drawAutoFitText(
        canvas: Canvas,
        text: String,
        x: Float,
        centerY: Float,
        maxWidth: Float,
        preferredSp: Float,
        minSp: Float,
        color: Int,
        bold: Boolean,
        session: TextDrawSession,
    ) {
        val safeText = session.prepare(text)
        var sp = preferredSp
        var paint = textPaint(sp, color, bold)
        while (sp > minSp && paint.measureText(safeText) > maxWidth) {
            sp = (sp - 0.5f).coerceAtLeast(minSp)
            paint = textPaint(sp, color, bold)
        }
        val fitted = ellipsizeToWidth(safeText, paint, maxWidth)
        canvas.drawText(fitted, x, baselineForCenterY(paint, centerY), paint)
    }

    private fun drawEllipsizedText(
        canvas: Canvas,
        text: String,
        x: Float,
        centerY: Float,
        maxWidth: Float,
        textSp: Float,
        color: Int,
        bold: Boolean,
        session: TextDrawSession,
    ) {
        val safeText = session.prepare(text)
        val paint = textPaint(textSp, color, bold)
        val fitted = ellipsizeToWidth(safeText, paint, maxWidth)
        canvas.drawText(fitted, x, baselineForCenterY(paint, centerY), paint)
    }

    private fun drawRightAlignedText(
        canvas: Canvas,
        text: String,
        rightX: Float,
        centerY: Float,
        maxWidth: Float,
        textSp: Float,
        color: Int,
        bold: Boolean,
        session: TextDrawSession,
    ) {
        val safeText = session.prepare(text)
        val paint = textPaint(textSp, color, bold)
        val fitted = ellipsizeToWidth(safeText, paint, maxWidth)
        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText(fitted, rightX, baselineForCenterY(paint, centerY), paint)
    }

    private fun ellipsizeToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (maxWidth <= 0f || text.isEmpty()) return ""
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        val budget = (maxWidth - paint.measureText(ellipsis)).coerceAtLeast(0f)
        val count = paint.breakText(text, true, budget, null)
        return if (count <= 0) ellipsis else text.substring(0, count).trimEnd() + ellipsis
    }

    // ── Formatting & Palette Helpers ─────────────────────────────────────────────────────────

    private fun formatDailyCost(scale2: BigDecimal, scale4: BigDecimal): String =
        if (scale2.compareTo(BigDecimal.ZERO) == 0 && scale4.compareTo(BigDecimal.ZERO) > 0) {
            scale4.stripTrailingZeros().toPlainString()
        } else {
            scale2.toPlainString()
        }

    private fun sanitizeSingleLine(raw: String, maxLength: Int): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(maxLength)

    private fun toneForSpread(status: DealSpreadStatus): ValuationCardTone = when (status) {
        DealSpreadStatus.DISCOUNT -> ValuationCardTone.DISCOUNT
        DealSpreadStatus.PAR -> ValuationCardTone.PAR
        DealSpreadStatus.PREMIUM -> ValuationCardTone.PREMIUM
    }

    private fun toneForDelta(delta: BigDecimal): ValuationCardTone = when {
        delta.compareTo(BigDecimal.ZERO) < 0 -> ValuationCardTone.DISCOUNT
        delta.compareTo(BigDecimal.ZERO) > 0 -> ValuationCardTone.PREMIUM
        else -> ValuationCardTone.PAR
    }

    private fun accentColorFor(tone: ValuationCardTone, palette: CardPalette): Int = when (tone) {
        ValuationCardTone.PRIMARY, ValuationCardTone.PAR -> palette.primary
        ValuationCardTone.DISCOUNT -> palette.discountAccent
        ValuationCardTone.PREMIUM -> palette.premiumAccent
        ValuationCardTone.EXPIRED -> palette.error
    }

    private fun accentGradientFor(tone: ValuationCardTone, palette: CardPalette): Pair<Int, Int> = when (tone) {
        ValuationCardTone.PRIMARY, ValuationCardTone.PAR -> palette.primary to palette.primaryGradientEnd
        ValuationCardTone.DISCOUNT -> palette.discountAccent to palette.discountGradientEnd
        ValuationCardTone.PREMIUM -> palette.premiumAccent to palette.premiumGradientEnd
        ValuationCardTone.EXPIRED -> palette.error to palette.errorGradientEnd
    }

    private fun pillColorsFor(tone: ValuationCardTone, palette: CardPalette): Pair<Int, Int> = when (tone) {
        ValuationCardTone.PRIMARY, ValuationCardTone.PAR -> palette.primaryContainer to palette.onPrimaryContainer
        ValuationCardTone.DISCOUNT -> palette.discountContainer to palette.onDiscountContainer
        ValuationCardTone.PREMIUM -> palette.premiumContainer to palette.onPremiumContainer
        ValuationCardTone.EXPIRED -> palette.errorContainer to palette.onErrorContainer
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) {
            sb.append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun withAlpha(argb: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }

    private fun paletteFor(theme: ValuationCardTheme): CardPalette = when (theme) {
        ValuationCardTheme.LIGHT -> CardPalette.Light
        ValuationCardTheme.DARK -> CardPalette.Dark
    }

    private data class CardPalette(
        val cardSurface: Int,
        val cardBorder: Int,
        val heroSurfaceStart: Int,
        val heroSurfaceEnd: Int,
        val heroBorderAlpha: Float,
        val topWashAlpha: Float,
        val iconTileFillAlpha: Float,
        val iconTileBorderAlpha: Float,
        val highlightTileAlpha: Float,
        val gaugeTrack: Int,
        val primary: Int,
        val primaryGradientEnd: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val discountAccent: Int,
        val discountGradientEnd: Int,
        val discountContainer: Int,
        val onDiscountContainer: Int,
        val premiumAccent: Int,
        val premiumGradientEnd: Int,
        val premiumContainer: Int,
        val onPremiumContainer: Int,
        val tradeAccent: Int,
        val tradeContainer: Int,
        val onTradeContainer: Int,
        val error: Int,
        val errorGradientEnd: Int,
        val errorContainer: Int,
        val onErrorContainer: Int,
        val surfaceLow: Int,
        val surfaceHigh: Int,
        val surfaceHighest: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val onSurfaceMuted: Int,
        val outlineSubtle: Int,
    ) {
        companion object {
            val Light = CardPalette(
                cardSurface = 0xFFFFFFFF.toInt(),
                cardBorder = 0xD0C2CBD3.toInt(),
                heroSurfaceStart = 0xFFF2F7FC.toInt(),
                heroSurfaceEnd = 0xFFF8FAFD.toInt(),
                heroBorderAlpha = 0.24f,
                topWashAlpha = 0.085f,
                iconTileFillAlpha = 0.13f,
                iconTileBorderAlpha = 0.26f,
                highlightTileAlpha = 0.08f,
                gaugeTrack = 0xFFE2E8F0.toInt(),
                primary = 0xFF2D637E.toInt(),
                primaryGradientEnd = 0xFF0EA5E9.toInt(),
                primaryContainer = 0xFFD5ECFC.toInt(),
                onPrimaryContainer = 0xFF082E42.toInt(),
                discountAccent = 0xFF0B875B.toInt(),
                discountGradientEnd = 0xFF14B8A6.toInt(),
                discountContainer = 0xFFD7F5E6.toInt(),
                onDiscountContainer = 0xFF065037.toInt(),
                premiumAccent = 0xFFC85D16.toInt(),
                premiumGradientEnd = 0xFFF59E0B.toInt(),
                premiumContainer = 0xFFFEEDD8.toInt(),
                onPremiumContainer = 0xFF7C3208.toInt(),
                tradeAccent = 0xFF10B981.toInt(),
                tradeContainer = 0xFFD7F5E6.toInt(),
                onTradeContainer = 0xFF0B5C3B.toInt(),
                error = 0xFFBA1A1A.toInt(),
                errorGradientEnd = 0xFFF43F5E.toInt(),
                errorContainer = 0xFFFFDAD6.toInt(),
                onErrorContainer = 0xFF690005.toInt(),
                surfaceLow = 0xFFF3F6FA.toInt(),
                surfaceHigh = 0xFFE7ECF2.toInt(),
                surfaceHighest = 0xFFD8E0E8.toInt(),
                onSurface = 0xFF151B1F.toInt(),
                onSurfaceVariant = 0xFF424E57.toInt(),
                onSurfaceMuted = 0xFF6E7A84.toInt(),
                outlineSubtle = 0x99C2CBD3.toInt(),
            )

            val Dark = CardPalette(
                cardSurface = 0xFF161B20.toInt(),
                cardBorder = 0xCC3A454F.toInt(),
                heroSurfaceStart = 0xFF1C2630.toInt(),
                heroSurfaceEnd = 0xFF1A2128.toInt(),
                heroBorderAlpha = 0.34f,
                topWashAlpha = 0.14f,
                iconTileFillAlpha = 0.18f,
                iconTileBorderAlpha = 0.34f,
                highlightTileAlpha = 0.13f,
                gaugeTrack = 0xFF28323B.toInt(),
                primary = 0xFF8CC8F0.toInt(),
                primaryGradientEnd = 0xFF38BDF8.toInt(),
                primaryContainer = 0xFF133A50.toInt(),
                onPrimaryContainer = 0xFFCDE9FC.toInt(),
                discountAccent = 0xFF34D399.toInt(),
                discountGradientEnd = 0xFF2DD4BF.toInt(),
                discountContainer = 0xFF103528.toInt(),
                onDiscountContainer = 0xFF8CF2CA.toInt(),
                premiumAccent = 0xFFFBBF24.toInt(),
                premiumGradientEnd = 0xFFFB923C.toInt(),
                premiumContainer = 0xFF36240D.toInt(),
                onPremiumContainer = 0xFFFDE08D.toInt(),
                tradeAccent = 0xFF34D399.toInt(),
                tradeContainer = 0xFF103526.toInt(),
                onTradeContainer = 0xFF6EE7B7.toInt(),
                error = 0xFFFCA5A5.toInt(),
                errorGradientEnd = 0xFFFB7185.toInt(),
                errorContainer = 0xFF4A181C.toInt(),
                onErrorContainer = 0xFFFFD8D6.toInt(),
                surfaceLow = 0xFF1E242B.toInt(),
                surfaceHigh = 0xFF272F37.toInt(),
                surfaceHighest = 0xFF343E48.toInt(),
                onSurface = 0xFFE7EDF2.toInt(),
                onSurfaceVariant = 0xFFB3BFC9.toInt(),
                onSurfaceMuted = 0xFF7D8B96.toInt(),
                outlineSubtle = 0x8C3D4953.toInt(),
            )
        }
    }
}
