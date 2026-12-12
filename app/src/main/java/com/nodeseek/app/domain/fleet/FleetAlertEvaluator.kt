package com.nodeseek.app.domain.fleet

import com.nodeseek.app.data.valuation.FxRatesState
import com.nodeseek.app.domain.valuation.VALUATION_ZONE_ID
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Pure domain evaluator for:
 * 1. Auto-rolling expired VPS assets flagged with [VpsAssetRecord.autoRenew].
 * 2. Probe node `ONLINE -> OFFLINE` transitions with per-outage deduplication & optional recovery alerts.
 * 3. VPS asset expiry renewal reminders within `remindDaysBeforeExpiry` (plus one-shot overdue
 *    reminders when still unrenewed after expiry), deduped per `(assetId, expiryDateIso)`.
 * 4. Per-cycle >=80% traffic usage warnings (with exhaustion date forecast), deduped per `(probeKey, cycleStartDate)`.
 */
object FleetAlertEvaluator {

    data class EvaluationOutput(
        val updatedTracker: FleetAlertTrackerState,
        val report: FleetMonitorCheckReport,
        val updatedAssets: List<VpsAssetRecord> = emptyList(),
    )

    const val TLS_EXPIRY_WARNING_DAYS: Long = 14L

    internal fun renewalUpcomingDedupKey(assetId: String, expiryDateIso: String): String =
        "$assetId:${expiryDateIso.trim()}"

    internal fun renewalOverdueDedupKey(assetId: String, expiryDateIso: String): String =
        "$assetId:${expiryDateIso.trim()}:overdue"

    internal fun tlsUpcomingDedupKey(assetId: String, expiresAtEpochMillis: Long): String =
        "$assetId:$expiresAtEpochMillis"

    internal fun tlsExpiredDedupKey(assetId: String, expiresAtEpochMillis: Long): String =
        "$assetId:$expiresAtEpochMillis:expired"

    fun evaluate(
        previousTracker: FleetAlertTrackerState,
        panels: List<ProbePanelConfig>,
        snapshots: List<ProbeServerSnapshot>,
        assets: List<VpsAssetRecord>,
        monitorSettings: FleetMonitorSettings,
        today: LocalDate,
        nowEpochMillis: Long,
        fxRatesState: FxRatesState? = null,
        checkedPanels: Int = panels.count { it.enabled },
        failedPanels: Int = 0,
    ): EvaluationOutput {
        val panelsById = panels.associateBy { it.id }
        val nextOnlineMap = previousTracker.lastKnownOnlineByProbeKey.toMutableMap()
        val nextOutageKeys = previousTracker.activeOutageNotifiedKeys.toMutableSet()
        val nextRenewalKeys = previousTracker.notifiedRenewalKeys.toMutableSet()
        val nextTrafficCycleKeys = previousTracker.notifiedTrafficCycleKeys.toMutableSet()
        val nextTlsExpiryKeys = previousTracker.notifiedTlsExpiryKeys.toMutableSet()

        val offlineAlerts = mutableListOf<FleetAlertTransition.OfflineDetected>()
        val recoveryAlerts = mutableListOf<FleetAlertTransition.RecoveredOnline>()
        val renewalReminders = mutableListOf<FleetAlertTransition.RenewalReminderDue>()
        val trafficAlerts = mutableListOf<FleetAlertTransition.TrafficThresholdReached>()
        val tlsExpiryAlerts = mutableListOf<FleetAlertTransition.TlsCertificateExpiring>()
        val autoRolledRenewals = mutableListOf<AssetRenewalResult>()

        // 0. Auto-roll expired assets explicitly marked autoRenew = true before evaluating reminders.
        val effectiveAssets = assets.map { asset ->
            val rolled = FleetPortfolioCalculator.autoRollIfExpired(
                asset = asset,
                today = today,
                nowEpochMillis = nowEpochMillis,
            )
            if (rolled != null) {
                autoRolledRenewals += rolled
                rolled.updatedAsset
            } else {
                asset
            }
        }

        // Prune probe tracking entries whose panels were deleted
        val validPanelIds = panelsById.keys
        nextOnlineMap.keys.removeAll { key ->
            val panelId = key.substringBefore(':', "")
            panelId.isNotEmpty() && panelId !in validPanelIds
        }
        nextOutageKeys.removeAll { key ->
            val panelId = key.substringBefore(':', "")
            panelId.isNotEmpty() && panelId !in validPanelIds
        }
        nextTrafficCycleKeys.removeAll { key ->
            val panelId = key.substringBefore(':', "")
            panelId.isNotEmpty() && panelId !in validPanelIds
        }

        val assetsByProbeKey = LinkedHashMap<String, VpsAssetRecord>()
        for (asset in effectiveAssets) {
            val key = asset.linkedProbeKey?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            assetsByProbeKey.putIfAbsent(key, asset)
        }
        val evalEpochMillis = FleetTrafficAndIdleAnalyzer.alignEpochMillisWithDate(
            today = today,
            nowEpochMillis = nowEpochMillis,
        )

        // 1. Evaluate probe ONLINE -> OFFLINE / OFFLINE -> ONLINE transitions & >=80% traffic alerts
        for (snapshot in snapshots) {
            val panel = panelsById[snapshot.panelId] ?: continue
            val probeKey = snapshot.probeKey
            val previousOnline = nextOnlineMap[probeKey]

            if (panel.enabled && panel.notifyOnOffline) {
                when {
                    previousOnline == true && !snapshot.isOnline -> {
                        if (nextOutageKeys.add(probeKey)) {
                            offlineAlerts += FleetAlertTransition.OfflineDetected(
                                panelId = panel.id,
                                panelName = panel.name.ifBlank { panel.baseUrl },
                                server = snapshot,
                            )
                        }
                    }

                    previousOnline == false && snapshot.isOnline -> {
                        val wasNotifiedOutage = nextOutageKeys.remove(probeKey)
                        val shouldNotifyRecovery = panel.notifyOnRecovery || monitorSettings.notifyOnRecovery
                        if (wasNotifiedOutage && shouldNotifyRecovery) {
                            recoveryAlerts += FleetAlertTransition.RecoveredOnline(
                                panelId = panel.id,
                                panelName = panel.name.ifBlank { panel.baseUrl },
                                server = snapshot,
                            )
                        }
                    }

                    snapshot.isOnline -> {
                        nextOutageKeys.remove(probeKey)
                    }
                }
            } else if (snapshot.isOnline) {
                nextOutageKeys.remove(probeKey)
            }

            nextOnlineMap[probeKey] = snapshot.isOnline

            if (panel.enabled) {
                val linkedAsset = assetsByProbeKey[probeKey]
                val forecast = FleetTrafficAndIdleAnalyzer.analyzeTraffic(
                    snapshot = snapshot,
                    linkedAsset = linkedAsset,
                    nowEpochMillis = evalEpochMillis,
                )
                val limitBytes = forecast.limitBytes
                val usageRatio = forecast.usageRatio
                if (limitBytes != null && usageRatio != null) {
                    val cycleKey = "$probeKey:${forecast.cycleStartDate}"
                    // Prune stale keys from earlier reset cycles for this server
                    nextTrafficCycleKeys.removeAll { key ->
                        key.substringBeforeLast(':', "") == probeKey && key != cycleKey
                    }

                    when {
                        usageRatio >= FleetTrafficAndIdleAnalyzer.TRAFFIC_ALERT_THRESHOLD_RATIO -> {
                            if (nextTrafficCycleKeys.add(cycleKey)) {
                                trafficAlerts += FleetAlertTransition.TrafficThresholdReached(
                                    panelId = panel.id,
                                    panelName = panel.name.ifBlank { panel.baseUrl },
                                    server = snapshot,
                                    linkedAsset = linkedAsset,
                                    usedBytes = forecast.usedBytes,
                                    limitBytes = limitBytes,
                                    usageRatio = usageRatio,
                                    cycleStartDateIso = forecast.cycleStartDate.toString(),
                                    nextResetDateIso = forecast.nextResetDate.toString(),
                                    predictedExhaustionDateIso = forecast.predictedExhaustionDate?.toString(),
                                    exhaustionForecastText = forecast.exhaustionForecastText,
                                )
                            }
                        }

                        usageRatio < FleetTrafficAndIdleAnalyzer.TRAFFIC_ALERT_REARM_RATIO -> {
                            // Usage dropped after reset / quota refill within the same cycle -> re-arm
                            nextTrafficCycleKeys.remove(cycleKey)
                        }
                    }
                }
            }
        }

        // 2. Evaluate upcoming and overdue renewal reminders within `remindDaysBeforeExpiry`
        val validRenewalKeys = effectiveAssets.flatMap { asset ->
            listOf(
                renewalUpcomingDedupKey(asset.id, asset.expiryDateIso),
                renewalOverdueDedupKey(asset.id, asset.expiryDateIso),
            )
        }.toSet()
        nextRenewalKeys.retainAll(validRenewalKeys)

        for (asset in effectiveAssets) {
            val remindDays = asset.remindDaysBeforeExpiry
            if (remindDays <= 0) continue
            val expiryDate = FleetPortfolioCalculator.parseExpiryDate(asset.expiryDateIso) ?: continue
            val daysRemaining = ChronoUnit.DAYS.between(today, expiryDate)
            val dedupKey = when {
                daysRemaining in 0L..remindDays.toLong() ->
                    renewalUpcomingDedupKey(asset.id, asset.expiryDateIso)
                daysRemaining < 0L ->
                    renewalOverdueDedupKey(asset.id, asset.expiryDateIso)
                else -> null
            } ?: continue

            if (nextRenewalKeys.add(dedupKey)) {
                val rate = fxRatesState?.rateFor(asset.currency) ?: asset.currency.defaultCnyRate
                val (renewalCny, _, _) = FleetPortfolioCalculator.computeAssetCnyCosts(asset, rate)
                renewalReminders += FleetAlertTransition.RenewalReminderDue(
                    asset = asset,
                    daysRemaining = daysRemaining,
                    renewalCny = renewalCny.setScale(2, RoundingMode.HALF_UP),
                )
            }
        }

        // 3. Evaluate HTTPS/TLS certificate expiration reminders within TLS_EXPIRY_WARNING_DAYS (14 days)
        val validTlsKeys = effectiveAssets.flatMap { asset ->
            val expiresAt = asset.tlsExpiresAtEpochMillis ?: return@flatMap emptyList()
            listOf(
                tlsUpcomingDedupKey(asset.id, expiresAt),
                tlsExpiredDedupKey(asset.id, expiresAt),
            )
        }.toSet()
        nextTlsExpiryKeys.retainAll(validTlsKeys)

        for (asset in effectiveAssets) {
            val expiresAt = asset.tlsExpiresAtEpochMillis ?: continue
            val host = asset.effectiveTlsHost ?: continue
            val expiryDate = Instant.ofEpochMilli(expiresAt).atZone(VALUATION_ZONE_ID).toLocalDate()
            val daysRemaining = ChronoUnit.DAYS.between(today, expiryDate)
            val dedupKey = when {
                daysRemaining in 0L..TLS_EXPIRY_WARNING_DAYS ->
                    tlsUpcomingDedupKey(asset.id, expiresAt)
                daysRemaining < 0L ->
                    tlsExpiredDedupKey(asset.id, expiresAt)
                else -> null
            } ?: continue

            if (nextTlsExpiryKeys.add(dedupKey)) {
                tlsExpiryAlerts += FleetAlertTransition.TlsCertificateExpiring(
                    asset = asset,
                    host = host,
                    port = asset.tlsPort.coerceIn(1, 65535),
                    expiresAtEpochMillis = expiresAt,
                    expiresDateIso = DateTimeFormatter.ISO_LOCAL_DATE.format(expiryDate),
                    daysRemaining = daysRemaining,
                    issuer = asset.tlsIssuer.trim(),
                )
            }
        }

        val sortedRenewalReminders = renewalReminders.sortedBy { it.daysRemaining }
        val sortedTlsExpiryAlerts = tlsExpiryAlerts.sortedBy { it.daysRemaining }

        return EvaluationOutput(
            updatedTracker = FleetAlertTrackerState(
                lastKnownOnlineByProbeKey = nextOnlineMap,
                activeOutageNotifiedKeys = nextOutageKeys,
                notifiedRenewalKeys = nextRenewalKeys,
                notifiedTrafficCycleKeys = nextTrafficCycleKeys,
                notifiedTlsExpiryKeys = nextTlsExpiryKeys,
            ),
            report = FleetMonitorCheckReport(
                checkedPanels = checkedPanels,
                failedPanels = failedPanels,
                totalNodes = snapshots.size,
                onlineNodes = snapshots.count { it.isOnline },
                offlineAlerts = offlineAlerts,
                recoveryAlerts = recoveryAlerts,
                renewalReminders = sortedRenewalReminders,
                trafficAlerts = trafficAlerts,
                checkedAtEpochMillis = nowEpochMillis,
                autoRolledRenewals = autoRolledRenewals,
                tlsExpiryAlerts = sortedTlsExpiryAlerts,
            ),
            updatedAssets = effectiveAssets,
        )
    }
}
