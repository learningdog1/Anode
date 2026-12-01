package com.nodeseek.app.ui.valuation

import com.nodeseek.app.domain.repository.ImageHostRepository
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
import com.nodeseek.app.domain.valuation.TransferPricingBasis
import com.nodeseek.app.domain.valuation.ValuationCurrency
import com.nodeseek.app.domain.valuation.ValuationMode
import com.nodeseek.app.domain.valuation.VpsValuationEngine
import com.nodeseek.app.domain.valuation.VpsValuationInput
import com.nodeseek.app.domain.valuation.VpsValuationOutcome
import com.nodeseek.app.domain.valuation.VpsValuationResult
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDateTime

class ValuationReferenceCardImageRendererTest {

    private fun buildTransferResult(
        askingPriceCny: String = "175.00",
        pushFee: String = "10.00",
        middlemanEnabled: Boolean = true,
        pricingBasis: TransferPricingBasis = TransferPricingBasis.BY_TOTAL_PRICE,
        targetSpread: String = "0",
    ): VpsValuationResult {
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
                askingPriceCny = BigDecimal(askingPriceCny),
                pushFeeAmount = BigDecimal(pushFee),
                pushFeeCurrency = ValuationCurrency.CNY,
                pushFeePayer = FeePayer.BUYER,
                middlemanEnabled = middlemanEnabled,
                middlemanFeeMode = MiddlemanFeeMode.PERCENT,
                middlemanFeeValue = BigDecimal("2"),
                middlemanFeePayer = FeePayer.SPLIT,
                pricingBasis = pricingBasis,
                targetSpreadCny = BigDecimal(targetSpread),
            ),
        )
        return (outcome as VpsValuationOutcome.Success).result
    }

    private fun buildNetValueResult(
        expired: Boolean = false,
        currency: ValuationCurrency = ValuationCurrency.CNY,
    ): VpsValuationResult {
        val outcome = VpsValuationEngine.calculate(
            VpsValuationInput(
                machineLabel = "Claw Cloud HK 4刀",
                mode = ValuationMode.NET_VALUE_ONLY,
                renewalAmount = BigDecimal("120.00"),
                currency = currency,
                fxRateToCny = if (currency == ValuationCurrency.CNY) BigDecimal.ONE else BigDecimal("7.2500"),
                cyclePreset = BillingCyclePreset.ANNUAL,
                valuationDateTime = LocalDateTime.of(2026, 12, 1, 0, 0),
                expiryDateTime = if (expired) {
                    LocalDateTime.of(2026, 11, 1, 0, 0)
                } else {
                    LocalDateTime.of(2027, 6, 1, 0, 0)
                },
            ),
        )
        return (outcome as VpsValuationOutcome.Success).result
    }

    private fun buildMarketState(): TradeMarketReferenceState {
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
                title = "[出] 东京 DMIT TYO Pro Tiny 折价 15 急出",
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
                topicId = 1004L,
                title = "[出] DMIT TYO.Pro.Tiny 明盘 198",
                askPriceCny = BigDecimal("198.00"),
                intent = TradeListingIntent.SELL,
                isClosedSold = false,
                source = MarketDataSource.REMOTE_SEARCH,
                matchedExpression = "明盘 198",
            ),
        )
        val dist = TradePremiumDistribution(
            query = "DMIT TYO.Pro.Tiny",
            normalizedTokens = listOf("dmit", "tyo", "pro", "tiny"),
            sampleCount = 3,
            matchedTopicCount = 5,
            premiumCount = 2,
            parCount = 0,
            discountCount = 1,
            minCny = BigDecimal("-15.00"),
            p25Cny = BigDecimal("35.00"),
            medianCny = BigDecimal("60.00"),
            p75Cny = BigDecimal("85.00"),
            maxCny = BigDecimal("120.00"),
            observations = obs,
            localSampleCount = 1,
            remoteSampleCount = 2,
            derivedSampleCount = 1,
            askSampleCount = 4,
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

    @Test
    fun `combined transfer valuation and market reference card draws all key metrics and whisker positioning in Light and Dark`() {
        val result = buildTransferResult()
        val market = buildMarketState()

        for (theme in ValuationCardTheme.entries) {
            val req = ValuationReferenceCardRequest(
                valuationResult = result,
                fxSourceNote = "Frankfurter 在线 (2026-11-30)",
                marketReference = market,
                includeMarketReference = true,
                includeMarketSamples = true,
                maxMarketSamples = 4,
                theme = theme,
            )
            val model = AndroidValuationCardImageGenerator.buildPresentation(req)
            assertNotNull("Expected non-null model for $theme", model)
            model!!
            assertFalse(model.isMarketOnly)
            assertEquals(ValuationCardTone.PREMIUM, model.headerTone)
            assertNotNull(model.hero)
            assertNotNull(model.transfer)
            assertNotNull(model.market)
            assertNotNull(model.market?.whisker)
            assertTrue("Expected positioning inside P25~P75", model.market!!.whisker!!.positioningText.contains("主流区间"))
            assertEquals(4, model.market.samples.size)

            val drawn = AndroidValuationCardImageGenerator.extractRenderedCardTexts(req)
            val joined = drawn.joinToString("\n")
            assertTrue(joined.contains("DMIT TYO.Pro.Tiny 东京精品网"))
            assertTrue(joined.contains("¥142.66"))
            assertTrue(joined.contains("49.3%"))
            assertTrue(joined.contains("39.90 USD"))
            assertTrue(joined.contains("Frankfurter 在线 (2026-11-30)"))
            assertTrue(joined.contains("交易溢价核算"))
            assertTrue(joined.contains("¥186.75"))
            assertTrue(joined.contains("Push ¥10.00"))
            assertTrue(joined.contains("同款市场溢价参考"))
            assertTrue(joined.contains("+¥60.00"))
            assertTrue(joined.contains("¥208"))
            assertTrue(joined.contains("近期同款参考样本"))
            assertTrue(joined.contains("Anode · VPS 估值参考卡"))
        }
    }

    @Test
    fun `market-only card avoids redundant section header and renders current topic estimate plus samples`() {
        val market = buildMarketState()
        val req = ValuationReferenceCardRequest(
            valuationResult = null,
            marketReference = market,
            includeMarketReference = true,
            includeMarketSamples = true,
            theme = ValuationCardTheme.LIGHT,
            generatedDateLabel = "2026-12-01",
        )
        val model = AndroidValuationCardImageGenerator.buildPresentation(req)!!
        assertTrue(model.isMarketOnly)
        assertNull(model.hero)
        assertNull(model.transfer)
        assertNotNull(model.market)
        assertNotNull(model.market?.currentTopicHeadline)

        val drawn = AndroidValuationCardImageGenerator.extractRenderedCardTexts(req)
        assertEquals(
            "Market-only card must not draw a duplicate '同款市场溢价参考' section bar under masthead",
            0,
            drawn.count { it == "同款市场溢价参考" },
        )
        val joined = drawn.joinToString("\n")
        assertTrue(joined.contains("本帖估算"))
        assertTrue(joined.contains("本帖按溢价出"))
        assertTrue(joined.contains("+¥60.00"))
        assertTrue(joined.contains("¥208"))
        assertTrue(joined.contains("近期同款参考样本"))
        assertTrue(joined.contains("明盘 198") || joined.contains("¥198"))
    }

    @Test
    fun `net-value-only, expired, and BY_SPREAD cards compute accurate tones and headings`() {
        val expiredRes = buildNetValueResult(expired = true, currency = ValuationCurrency.CNY)
        val expiredReq = ValuationReferenceCardRequest(valuationResult = expiredRes, includeMarketReference = false)
        val expiredModel = AndroidValuationCardImageGenerator.buildPresentation(expiredReq)!!
        assertEquals(ValuationCardTone.EXPIRED, expiredModel.headerTone)
        assertEquals("服务已到期", expiredModel.headerPillText)
        assertEquals("CNY 本币", expiredModel.hero!!.parameterTiles[1].value)

        val bySpreadRes = buildTransferResult(
            pricingBasis = TransferPricingBasis.BY_SPREAD,
            targetSpread = "-25",
            pushFee = "0",
            middlemanEnabled = false,
        )
        val bySpreadReq = ValuationReferenceCardRequest(
            valuationResult = bySpreadRes,
            marketReference = buildMarketState(),
            includeMarketReference = true,
        )
        val bySpreadModel = AndroidValuationCardImageGenerator.buildPresentation(bySpreadReq)!!
        assertEquals(ValuationCardTone.DISCOUNT, bySpreadModel.headerTone)
        assertEquals("推算挂牌总价 (CNY)", bySpreadModel.hero!!.primaryLabel)
        assertTrue(bySpreadModel.market!!.whisker!!.positioningText.contains("低于 P25"))

        // Empty request yields null
        assertNull(AndroidValuationCardImageGenerator.buildPresentation(ValuationReferenceCardRequest()))
        assertTrue(AndroidValuationCardImageGenerator.extractRenderedCardTexts(ValuationReferenceCardRequest()).isEmpty())
    }

    @Test
    fun `cacheKey is deterministic and changes with theme or market options, and markdown alt text is sanitized`() {
        val result = buildTransferResult()
        val market = buildMarketState()
        val lightReq = ValuationReferenceCardRequest(
            valuationResult = result,
            marketReference = market,
            includeMarketReference = true,
            theme = ValuationCardTheme.LIGHT,
        )
        val darkReq = lightReq.copy(theme = ValuationCardTheme.DARK)
        val noMarketReq = lightReq.copy(includeMarketReference = false)

        val lightKey1 = AndroidValuationCardImageGenerator.computeCacheKey(lightReq)
        val lightKey2 = AndroidValuationCardImageGenerator.computeCacheKey(lightReq)
        val darkKey = AndroidValuationCardImageGenerator.computeCacheKey(darkReq)
        val noMarketKey = AndroidValuationCardImageGenerator.computeCacheKey(noMarketReq)

        assertNotNull(lightKey1)
        assertEquals(lightKey1, lightKey2)
        assertNotEquals(lightKey1, darkKey)
        assertNotEquals(lightKey1, noMarketKey)

        assertEquals(
            "![DMIT Pro 估值参考卡](https://cdn.nodeimage.com/abc.png)",
            formatValuationCardMarkdownImage(
                imageUrl = " https://cdn.nodeimage.com/abc.png\n",
                altText = "[DMIT]\n(Pro)  估值参考卡",
            ),
        )
        assertEquals("VPS 估值参考卡", sanitizeValuationCardAltText("  []()\n  "))
    }

    @Test
    fun `ValuationCardUploadCoordinator uploads PNG bytes, caches by fingerprint, and propagates errors`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var uploadCount = 0
        var lastMimeType: String? = null
        var lastFileName: String? = null
        var shouldFail = false

        val fakeImageHost = object : ImageHostRepository {
            override suspend fun uploadImage(
                bytes: ByteArray,
                mimeType: String,
                deleteAfterDays: Int?,
                fileName: String?,
            ): Result<String> {
                uploadCount++
                lastMimeType = mimeType
                lastFileName = fileName
                return if (shouldFail) {
                    Result.failure(RuntimeException("NodeImage 503"))
                } else {
                    Result.success("https://cdn.nodeimage.com/val_$uploadCount.png")
                }
            }
        }

        val fakeGenerator = object : ValuationCardImageGenerator {
            override fun buildPresentation(request: ValuationReferenceCardRequest): ValuationCardPresentationModel? =
                AndroidValuationCardImageGenerator.buildPresentation(request)

            override fun computeCacheKey(request: ValuationReferenceCardRequest): String? =
                AndroidValuationCardImageGenerator.computeCacheKey(request)

            override fun renderCard(request: ValuationReferenceCardRequest): RenderedValuationCardImage? {
                val model = buildPresentation(request) ?: return null
                val key = computeCacheKey(request) ?: return null
                return RenderedValuationCardImage(
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3),
                    fileName = "anode_vps_valuation_${key.take(8)}.png",
                    widthPx = 1000,
                    heightPx = 800,
                    cacheKey = key,
                    altText = model.altText,
                )
            }
        }

        val coordinator = ValuationCardUploadCoordinator(
            imageHostRepository = fakeImageHost,
            cardGenerator = fakeGenerator,
            renderDispatcher = testDispatcher,
        )

        val lightReq = ValuationReferenceCardRequest(
            valuationResult = buildTransferResult(),
            marketReference = buildMarketState(),
            theme = ValuationCardTheme.LIGHT,
        )

        // 1. First upload invokes ImageHostRepository
        val first = coordinator.renderAndUpload(lightReq).getOrThrow()
        assertFalse(first.fromCache)
        assertEquals(1, uploadCount)
        assertEquals("image/png", lastMimeType)
        assertTrue(lastFileName!!.endsWith(".png"))
        assertTrue(first.markdownEmbed.startsWith("!["))
        assertTrue(first.markdownEmbed.endsWith("](https://cdn.nodeimage.com/val_1.png)"))

        // 2. Identical request hits fingerprint cache without re-uploading
        val second = coordinator.renderAndUpload(lightReq).getOrThrow()
        assertTrue(second.fromCache)
        assertEquals(1, uploadCount)
        assertEquals(first.imageUrl, second.imageUrl)

        // 3. Theme switch produces new fingerprint and uploads new card
        val darkReq = lightReq.copy(theme = ValuationCardTheme.DARK)
        val third = coordinator.renderAndUpload(darkReq).getOrThrow()
        assertFalse(third.fromCache)
        assertEquals(2, uploadCount)
        assertNotEquals(first.cacheKey, third.cacheKey)

        // 4. Failure propagates cleanly
        shouldFail = true
        val failed = coordinator.renderAndUpload(darkReq.copy(includeMarketReference = false))
        assertTrue(failed.isFailure)
        assertEquals("NodeImage 503", failed.exceptionOrNull()?.message)
    }
}
