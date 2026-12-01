package com.nodeseek.app.ui.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nodeseek.app.domain.valuation.BillingCyclePreset
import com.nodeseek.app.domain.valuation.DealSpreadStatus
import com.nodeseek.app.domain.valuation.FeePayer
import com.nodeseek.app.domain.valuation.InferredListingPricing
import com.nodeseek.app.domain.valuation.MarketDataSource
import com.nodeseek.app.domain.valuation.MarketSearchStatus
import com.nodeseek.app.domain.valuation.MiddlemanFeeMode
import com.nodeseek.app.domain.valuation.ParsedListingDetails
import com.nodeseek.app.domain.valuation.PricingConfidence
import com.nodeseek.app.domain.valuation.TradeAskPriceObservation
import com.nodeseek.app.domain.valuation.TradeListingIntent
import com.nodeseek.app.domain.valuation.TradeMarketReferenceState
import com.nodeseek.app.domain.valuation.TradePremiumDistribution
import com.nodeseek.app.domain.valuation.TradePremiumObservation
import com.nodeseek.app.domain.valuation.ValuationCurrency
import com.nodeseek.app.domain.valuation.ValuationMode
import com.nodeseek.app.domain.valuation.VpsValuationEngine
import com.nodeseek.app.domain.valuation.VpsValuationInput
import com.nodeseek.app.domain.valuation.VpsValuationOutcome
import com.nodeseek.app.domain.valuation.VpsValuationResult
import com.nodeseek.app.ui.theme.NodePulseTheme
import com.nodeseek.app.ui.theme.PulseThemeMode
import com.nodeseek.app.ui.valuation.ValuationCardBitmapPreviewBox
import com.nodeseek.app.ui.valuation.ValuationCardPreviewSheet
import com.nodeseek.app.ui.valuation.ValuationCardTheme
import com.nodeseek.app.ui.valuation.ValuationReferenceCardRequest
import java.math.BigDecimal
import java.time.LocalDateTime

private fun previewTransferResult(): VpsValuationResult {
    val outcome = VpsValuationEngine.calculate(
        VpsValuationInput(
            machineLabel = "DMIT TYO.Pro.Tiny 东京精品网",
            mode = ValuationMode.TRANSFER_DEAL,
            renewalAmount = BigDecimal("39.90"),
            currency = ValuationCurrency.USD,
            fxRateToCny = BigDecimal("7.2500"),
            cyclePreset = BillingCyclePreset.ANNUAL,
            valuationDateTime = LocalDateTime.of(2026, 12, 1, 0, 0),
            expiryDateTime = LocalDateTime.of(2027, 5, 30, 0, 0),
            askingPriceCny = BigDecimal("175.00"),
            pushFeeAmount = BigDecimal("10.00"),
            pushFeeCurrency = ValuationCurrency.CNY,
            pushFeePayer = FeePayer.BUYER,
            middlemanEnabled = true,
            middlemanFeeMode = MiddlemanFeeMode.PERCENT,
            middlemanFeeValue = BigDecimal("2"),
            middlemanFeePayer = FeePayer.SPLIT,
        ),
    )
    return (outcome as VpsValuationOutcome.Success).result
}

private fun previewDiscountResult(): VpsValuationResult {
    val outcome = VpsValuationEngine.calculate(
        VpsValuationInput(
            machineLabel = "RackNerd 2C2G DC02 黑五款",
            mode = ValuationMode.TRANSFER_DEAL,
            renewalAmount = BigDecimal("17.88"),
            currency = ValuationCurrency.USD,
            fxRateToCny = BigDecimal("7.2500"),
            cyclePreset = BillingCyclePreset.ANNUAL,
            valuationDateTime = LocalDateTime.of(2026, 12, 1, 0, 0),
            expiryDateTime = LocalDateTime.of(2027, 9, 15, 0, 0),
            askingPriceCny = BigDecimal("82.00"),
        ),
    )
    return (outcome as VpsValuationOutcome.Success).result
}

private fun previewMarketRefState(): TradeMarketReferenceState {
    val obs = listOf(
        TradePremiumObservation(
            topicId = 1001L,
            title = "[出] DMIT TYO.Pro.Tiny 39.9刀 溢价 65 包Push",
            premiumDeltaCny = BigDecimal("65.00"),
            spreadStatus = DealSpreadStatus.PREMIUM,
            intent = TradeListingIntent.SELL,
            isClosedSold = true,
            source = MarketDataSource.REMOTE_SEARCH,
            matchedExpression = "溢价 65",
            askPriceCny = BigDecimal("215.00"),
            residualCny = BigDecimal("150.00"),
            isAskDerived = true,
        ),
        TradePremiumObservation(
            topicId = 1002L,
            title = "[出] DMIT TYO.Pro.Tiny 年付39.9 205明盘带原油",
            premiumDeltaCny = BigDecimal("42.00"),
            spreadStatus = DealSpreadStatus.PREMIUM,
            intent = TradeListingIntent.SELL,
            isClosedSold = false,
            source = MarketDataSource.FEED_CACHE,
            matchedExpression = "总价205",
            askPriceCny = BigDecimal("205.00"),
            residualCny = BigDecimal("163.00"),
            isDerived = true,
        ),
        TradePremiumObservation(
            topicId = 1003L,
            title = "[出] 东京 DMIT TYO Pro Tiny 剩余价值平出",
            premiumDeltaCny = BigDecimal("0.00"),
            spreadStatus = DealSpreadStatus.PAR,
            intent = TradeListingIntent.SELL,
            isClosedSold = true,
            source = MarketDataSource.REMOTE_SEARCH,
            matchedExpression = "平出",
            askPriceCny = BigDecimal("142.00"),
            residualCny = BigDecimal("142.00"),
        ),
        TradePremiumObservation(
            topicId = 1004L,
            title = "[出] DMIT TYO.Pro.Tiny 折价 15 急出",
            premiumDeltaCny = BigDecimal("-15.00"),
            spreadStatus = DealSpreadStatus.DISCOUNT,
            intent = TradeListingIntent.SELL,
            isClosedSold = true,
            source = MarketDataSource.REMOTE_SEARCH,
            matchedExpression = "折价 15",
            askPriceCny = BigDecimal("130.00"),
            residualCny = BigDecimal("145.00"),
        ),
    )
    val askObs = listOf(
        TradeAskPriceObservation(
            topicId = 1001L,
            title = obs[0].title,
            askPriceCny = BigDecimal("215.00"),
            intent = TradeListingIntent.SELL,
            isClosedSold = true,
            source = MarketDataSource.REMOTE_SEARCH,
            matchedExpression = "推算总价 215",
            isAskDerived = true,
        ),
        TradeAskPriceObservation(
            topicId = 1002L,
            title = obs[1].title,
            askPriceCny = BigDecimal("205.00"),
            intent = TradeListingIntent.SELL,
            isClosedSold = false,
            source = MarketDataSource.FEED_CACHE,
            matchedExpression = "明盘 205",
        ),
        TradeAskPriceObservation(
            topicId = 1003L,
            title = obs[2].title,
            askPriceCny = BigDecimal("142.00"),
            intent = TradeListingIntent.SELL,
            isClosedSold = true,
            source = MarketDataSource.REMOTE_SEARCH,
            matchedExpression = "总价 142",
        ),
    )
    val dist = TradePremiumDistribution(
        query = "DMIT TYO.Pro.Tiny",
        normalizedTokens = listOf("dmit", "tyo", "pro", "tiny"),
        sampleCount = 10,
        matchedTopicCount = 12,
        premiumCount = 7,
        parCount = 2,
        discountCount = 1,
        minCny = BigDecimal("-15.00"),
        p25Cny = BigDecimal("35.00"),
        medianCny = BigDecimal("60.00"),
        p75Cny = BigDecimal("85.00"),
        maxCny = BigDecimal("120.00"),
        observations = obs,
        localSampleCount = 3,
        remoteSampleCount = 7,
        derivedSampleCount = 2,
        askSampleCount = 8,
        askMinCny = BigDecimal("130.00"),
        askP25Cny = BigDecimal("178.00"),
        askMedianCny = BigDecimal("208.00"),
        askP75Cny = BigDecimal("235.00"),
        askMaxCny = BigDecimal("280.00"),
        askObservations = askObs,
    )
    val currentPricing = InferredListingPricing(
        intent = TradeListingIntent.SELL,
        isClosedSold = false,
        spreadDeltaCny = BigDecimal("50.00"),
        spreadStatus = DealSpreadStatus.PREMIUM,
        askPriceCny = BigDecimal("192.66"),
        residualCny = BigDecimal("142.66"),
        isDerived = false,
        confidence = PricingConfidence.HIGH,
        matchedExpression = "溢价 50",
        parsedDetails = ParsedListingDetails(
            intent = TradeListingIntent.SELL,
            isClosedSold = false,
            explicitSpread = null,
            askPrice = null,
            renewal = null,
            expiry = null,
        ),
        isAskDerived = true,
    )
    return TradeMarketReferenceState(
        query = "DMIT TYO.Pro.Tiny",
        distribution = dist,
        searchStatus = MarketSearchStatus.SUCCESS,
        hasRemoteResults = true,
        currentTopicPricing = currentPricing,
    )
}

@Preview(name = "ValuationCard_Full_Light", widthDp = 420, heightDp = 640, showBackground = true)
@Composable
fun ValuationCardTransferWithMarketLightPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.PAPER_LIGHT) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFFE7EEF6))
                .padding(8.dp),
        ) {
            ValuationCardBitmapPreviewBox(
                request = ValuationReferenceCardRequest(
                    valuationResult = previewTransferResult(),
                    fxSourceNote = "Frankfurter 在线 (2026-11-30)",
                    marketReference = previewMarketRefState(),
                    includeMarketReference = true,
                    includeMarketSamples = false,
                    theme = ValuationCardTheme.LIGHT,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "ValuationCard_Full_Dark", widthDp = 420, heightDp = 640, showBackground = true)
@Composable
fun ValuationCardTransferWithMarketDarkPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.OBSIDIAN_DARK) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B0F13))
                .padding(8.dp),
        ) {
            ValuationCardBitmapPreviewBox(
                request = ValuationReferenceCardRequest(
                    valuationResult = previewTransferResult(),
                    fxSourceNote = "Frankfurter 在线 (2026-11-30)",
                    marketReference = previewMarketRefState(),
                    includeMarketReference = true,
                    includeMarketSamples = false,
                    theme = ValuationCardTheme.DARK,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "ValuationCard_MarketOnly_Light", widthDp = 420, heightDp = 500, showBackground = true)
@Composable
fun ValuationCardMarketOnlyLightPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.PAPER_LIGHT) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFFE7EEF6))
                .padding(8.dp),
        ) {
            ValuationCardBitmapPreviewBox(
                request = ValuationReferenceCardRequest(
                    valuationResult = null,
                    marketReference = previewMarketRefState(),
                    includeMarketReference = true,
                    includeMarketSamples = true,
                    maxMarketSamples = 4,
                    theme = ValuationCardTheme.LIGHT,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "ValuationCard_Discount_Dark", widthDp = 420, heightDp = 400, showBackground = true)
@Composable
fun ValuationCardDiscountDarkPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.OBSIDIAN_DARK) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B0F13))
                .padding(8.dp),
        ) {
            ValuationCardBitmapPreviewBox(
                request = ValuationReferenceCardRequest(
                    valuationResult = previewDiscountResult(),
                    fxSourceNote = "内置参考",
                    marketReference = null,
                    includeMarketReference = false,
                    theme = ValuationCardTheme.DARK,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Preview(name = "ValuationCardPreviewSheet_Light", widthDp = 412, heightDp = 860, showBackground = true)
@Composable
fun ValuationCardPreviewSheetLightPreview() {
    NodePulseTheme(themeMode = PulseThemeMode.PAPER_LIGHT) {
        ValuationCardPreviewSheet(
            valuationResult = previewTransferResult(),
            fxSourceNote = "Frankfurter 在线 (2026-11-30)",
            marketReference = previewMarketRefState(),
            primaryActionLabel = "上传图片并回帖",
            onCardUploaded = { _, _ -> },
            onDismiss = {},
        )
    }
}
