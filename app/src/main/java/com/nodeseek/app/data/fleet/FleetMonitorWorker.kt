package com.nodeseek.app.data.fleet

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nodeseek.app.data.radar.AppContainerHost
import com.nodeseek.app.data.valuation.ExchangeRateRepository
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.alerts.NoOpAlertForwarder
import com.nodeseek.app.domain.fleet.FleetMonitorCheckReport
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.fleet.TlsCertificateInspector
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import com.nodeseek.app.domain.valuation.VALUATION_ZONE_ID
import com.nodeseek.app.domain.valuation.ValuationCurrency
import com.nodeseek.app.domain.valuation.VpsValuationEngine
import com.nodeseek.app.widget.GlanceWidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate

/**
 * Reusable background check runner executing one serialized pass of:
 * 1. Refreshing enabled probe panels (recording rolling 30-day CPU utilization samples)
 * 2. Evaluating `ONLINE -> OFFLINE` transitions, upcoming VPS renewals, and >=80% cycle traffic alerts
 * 3. Dispatching notifications through [FleetAlertSink]
 */
class FleetMonitorRunner(
    private val fleetRepository: FleetRepository,
    private val alertSink: FleetAlertSink,
    private val fxRatesProvider: suspend () -> com.nodeseek.app.data.valuation.FxRatesState? = { null },
    private val todayProvider: () -> LocalDate = { VpsValuationEngine.todayInShanghai(Clock.system(VALUATION_ZONE_ID)) },
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val alertForwarder: AlertForwarder = NoOpAlertForwarder,
    private val tlsCertificateInspector: TlsCertificateInspector? = null,
    private val tlsRefreshMinIntervalMillis: Long = DEFAULT_TLS_REFRESH_INTERVAL_MS,
) {
    suspend fun runOnce(): FleetMonitorCheckReport {
        fleetRepository.loadPersistedState()
        val refreshSummary = fleetRepository.refreshAllPanels()
        val fxRates = try {
            fxRatesProvider()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
        val nowMillis = nowMillisProvider()
        refreshDueTlsCertificates(nowMillis)
        val report = fleetRepository.evaluateAlerts(
            today = todayProvider(),
            nowEpochMillis = nowMillis,
            fxRatesState = fxRates,
            checkedPanels = refreshSummary.refreshedPanelCount,
            failedPanels = refreshSummary.failedPanelErrors.size,
        )
        alertSink.dispatchReport(report)
        forwardReportAlerts(report, nowMillis)
        return report
    }

    private suspend fun refreshDueTlsCertificates(nowMillis: Long) {
        val inspector = tlsCertificateInspector ?: return
        val dueAssets = fleetRepository.assetsFlow.value.filter { asset ->
            val host = asset.effectiveTlsHost ?: return@filter false
            val target = VpsAssetRecord.parseHostAndPort(host, fallbackPort = asset.tlsPort) ?: return@filter false
            if (target.first.isBlank()) return@filter false
            val lastChecked = asset.tlsCheckedAtEpochMillis
            lastChecked == null || (nowMillis - lastChecked) >= tlsRefreshMinIntervalMillis
        }
        if (dueAssets.isEmpty()) return

        val semaphore = Semaphore(TLS_REFRESH_CONCURRENCY)
        val results = coroutineScope {
            dueAssets.map { asset ->
                async {
                    semaphore.withPermit {
                        val target = asset.effectiveTlsHost?.let {
                            VpsAssetRecord.parseHostAndPort(it, fallbackPort = asset.tlsPort)
                        } ?: return@withPermit null
                        val outcome = try {
                            inspector.inspect(target.first, target.second)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Result.failure(t)
                        }
                        asset.id to outcome
                    }
                }
            }.awaitAll()
        }

        for (pair in results) {
            val (assetId, outcome) = pair ?: continue
            val latest = fleetRepository.assetsFlow.value.firstOrNull { it.id == assetId } ?: continue
            val updated = outcome.fold(
                onSuccess = { tls ->
                    latest.copy(
                        tlsHost = tls.host,
                        tlsPort = tls.port,
                        tlsExpiresAtEpochMillis = tls.notAfterEpochMillis,
                        tlsIssuer = tls.issuer,
                        tlsSubject = tls.subject,
                        tlsCheckedAtEpochMillis = tls.checkedAtEpochMillis,
                        tlsCheckError = when {
                            tls.isExpired -> tls.formatExpiredNotice()
                            !tls.isTrusted -> tls.warningMessage ?: "证书未受系统信任"
                            else -> null
                        },
                    )
                },
                onFailure = { err ->
                    latest.copy(
                        tlsCheckedAtEpochMillis = nowMillis,
                        tlsCheckError = err.message ?: "HTTPS 证书检测失败",
                    )
                },
            )
            runCatching { fleetRepository.upsertAsset(updated) }
        }
    }

    private suspend fun forwardReportAlerts(
        report: FleetMonitorCheckReport,
        occurredAtMillis: Long,
    ) {
        for (offline in report.offlineAlerts) {
            safeForward(
                ForwardableAlertEvent.ProbeOffline(
                    panelName = offline.panelName,
                    serverName = offline.server.name,
                    probeKey = offline.server.probeKey,
                    flagEmoji = offline.server.resolvedFlagEmoji,
                    occurredAtEpochMillis = occurredAtMillis,
                ),
            )
        }
        for (recovered in report.recoveryAlerts) {
            safeForward(
                ForwardableAlertEvent.ProbeRecovered(
                    panelName = recovered.panelName,
                    serverName = recovered.server.name,
                    probeKey = recovered.server.probeKey,
                    flagEmoji = recovered.server.resolvedFlagEmoji,
                    occurredAtEpochMillis = occurredAtMillis,
                ),
            )
        }
        for (traffic in report.trafficAlerts) {
            safeForward(
                ForwardableAlertEvent.TrafficThreshold(
                    panelName = traffic.panelName,
                    serverName = traffic.server.name,
                    probeKey = traffic.server.probeKey,
                    flagEmoji = traffic.server.resolvedFlagEmoji,
                    usedBytes = traffic.usedBytes,
                    limitBytes = traffic.limitBytes,
                    usageRatio = traffic.usageRatio,
                    nextResetDateIso = traffic.nextResetDateIso,
                    exhaustionForecastText = traffic.exhaustionForecastText,
                    occurredAtEpochMillis = occurredAtMillis,
                ),
            )
        }
        for (reminder in report.renewalReminders) {
            val asset = reminder.asset
            val assetName = asset.nickname.trim()
                .ifBlank { asset.domainName?.trim().orEmpty() }
                .ifBlank { asset.id }
            val assetKindLabel = if (asset.isDomainAsset) "域名/证书" else "VPS"
            val providerName = if (asset.isDomainAsset) {
                asset.registrarName.trim().ifBlank { asset.providerName.trim() }
            } else {
                asset.providerName.trim()
            }
            val rawRenewalAmount = asset.renewalAmount.trim()
            val renewalAmountText = if (rawRenewalAmount.isNotEmpty()) {
                "${asset.currency.symbol}$rawRenewalAmount"
            } else {
                ""
            }
            val renewalCnyText = when {
                reminder.renewalCny <= BigDecimal.ZERO -> ""
                asset.currency == ValuationCurrency.CNY && renewalAmountText.isNotEmpty() -> ""
                renewalAmountText.isNotEmpty() -> "≈ ¥${reminder.renewalCny.toPlainString()}"
                else -> "¥${reminder.renewalCny.toPlainString()}"
            }
            safeForward(
                ForwardableAlertEvent.AssetRenewalReminder(
                    assetId = asset.id,
                    assetName = assetName,
                    assetKindLabel = assetKindLabel,
                    providerName = providerName,
                    expiryDateIso = asset.expiryDateIso,
                    daysRemaining = reminder.daysRemaining,
                    renewalAmountText = renewalAmountText,
                    renewalCnyText = renewalCnyText,
                    occurredAtEpochMillis = occurredAtMillis,
                ),
            )
        }
        for (tlsAlert in report.tlsExpiryAlerts) {
            val asset = tlsAlert.asset
            val hostLabel = if (tlsAlert.port != VpsAssetRecord.DEFAULT_TLS_PORT) {
                "${tlsAlert.host}:${tlsAlert.port}"
            } else {
                tlsAlert.host
            }
            val alias = asset.nickname.trim()
            val displayName = if (alias.isNotEmpty() && !alias.equals(tlsAlert.host, ignoreCase = true)) {
                "$alias ($hostLabel)"
            } else {
                hostLabel
            }
            safeForward(
                ForwardableAlertEvent.AssetRenewalReminder(
                    assetId = asset.id,
                    assetName = displayName,
                    assetKindLabel = "HTTPS 证书",
                    providerName = tlsAlert.issuer,
                    expiryDateIso = tlsAlert.expiresDateIso,
                    daysRemaining = tlsAlert.daysRemaining,
                    occurredAtEpochMillis = occurredAtMillis,
                ),
            )
        }
    }

    companion object {
        const val DEFAULT_TLS_REFRESH_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
        private const val TLS_REFRESH_CONCURRENCY: Int = 4
    }

    private suspend fun safeForward(event: ForwardableAlertEvent) {
        try {
            alertForwarder.forward(event)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // External forwarding failures must never abort background monitoring.
        }
    }
}

/**
 * WorkManager periodic [CoroutineWorker] monitoring My Servers probe availability and VPS expiry reminders.
 */
class FleetMonitorWorker internal constructor(
    appContext: Context,
    workerParams: WorkerParameters,
    private val customRunner: (suspend () -> FleetMonitorCheckReport)?,
) : CoroutineWorker(appContext, workerParams) {

    constructor(
        appContext: Context,
        workerParams: WorkerParameters,
    ) : this(
        appContext = appContext,
        workerParams = workerParams,
        customRunner = null,
    )

    override suspend fun doWork(): Result {
        return try {
            val report = if (customRunner != null) {
                customRunner.invoke()
            } else {
                val repo = externalRepositoryFactory?.invoke(applicationContext)
                    ?: FleetRepositoryImpl.forContext(applicationContext)
                val forwarder = externalAlertForwarderFactory?.invoke(applicationContext)
                    ?: (applicationContext as? AppContainerHost)?.container?.alertForwarder
                    ?: NoOpAlertForwarder
                val fxRepo = ExchangeRateRepository.forContext(applicationContext)
                val notifier = FleetAlertNotifier(applicationContext)
                val tlsInspector = (applicationContext as? AppContainerHost)?.container?.tlsCertificateInspector
                    ?: JvmTlsCertificateInspector()
                FleetMonitorRunner(
                    fleetRepository = repo,
                    alertSink = notifier,
                    fxRatesProvider = { fxRepo.loadPersistedState() },
                    alertForwarder = forwarder,
                    tlsCertificateInspector = tlsInspector,
                ).runOnce()
            }

            GlanceWidgetUpdater.updateAll(applicationContext)

            if (report.checkedPanels > 0 &&
                report.failedPanels == report.checkedPanels &&
                runAttemptCount < MAX_TRANSIENT_RETRIES
            ) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: IOException) {
            if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.failure()
        } catch (_: Throwable) {
            Result.failure()
        }
    }

    companion object {
        private const val MAX_TRANSIENT_RETRIES = 3

        /**
         * Optional DI hook allowing [com.nodeseek.app.NodePulseApp] to override the repository
         * resolved by [FleetMonitorWorker]. Defaults to [FleetRepositoryImpl.forContext].
         */
        @Volatile
        var externalRepositoryFactory: ((Context) -> FleetRepository)? = null

        /**
         * Optional DI hook allowing [com.nodeseek.app.NodePulseApp] to provide the singleton
         * [AlertForwarder] to [FleetMonitorWorker]. Defaults to [NoOpAlertForwarder] unless hosted.
         */
        @Volatile
        var externalAlertForwarderFactory: ((Context) -> AlertForwarder)? = null
    }
}
