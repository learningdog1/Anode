package com.nodeseek.app.data.restock

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.nodeseek.app.domain.restock.RestockBackgroundPollOutcome
import com.nodeseek.app.domain.restock.RestockMonitorController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.IOException

/**
 * Optional host interface implemented by [android.app.Application] (or test Contexts)
 * so [RestockCheckWorker] can delegate directly to the app's singleton [RestockMonitorController].
 */
interface RestockMonitorHost {
    val restockMonitorController: RestockMonitorController
}

/**
 * WorkManager periodic worker executing a single serialized VPS restock check pass
 * and dispatching high-priority heads-up notifications on `OUT_OF_STOCK -> IN_STOCK` waves.
 */
class RestockCheckWorker internal constructor(
    appContext: Context,
    workerParams: WorkerParameters,
    private val backgroundPollRunner: (suspend () -> RestockBackgroundPollOutcome)?,
) : CoroutineWorker(appContext, workerParams) {

    constructor(
        appContext: Context,
        workerParams: WorkerParameters,
    ) : this(
        appContext = appContext,
        workerParams = workerParams,
        backgroundPollRunner = null,
    )

    override suspend fun doWork(): Result {
        val outcome = try {
            executeBackgroundPollPass()
        } catch (c: CancellationException) {
            throw c
        } catch (_: UninitializedPropertyAccessException) {
            // SystemJobService / WorkManager can invoke doWork() during ContentProvider startup
            // before Application.onCreate() finishes initializing AppContainer; retry cleanly later.
            return boundedRetryResult()
        } catch (_: IOException) {
            return boundedRetryResult()
        } catch (_: Throwable) {
            return Result.failure()
        }

        return when (outcome) {
            is RestockBackgroundPollOutcome.Retry -> boundedRetryResult()
            is RestockBackgroundPollOutcome.Completed,
            is RestockBackgroundPollOutcome.Skipped,
            -> Result.success()
        }
    }

    private fun boundedRetryResult(): Result =
        if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.success()

    private suspend fun executeBackgroundPollPass(): RestockBackgroundPollOutcome {
        backgroundPollRunner?.let { return it() }
        val app = applicationContext
        if (app is RestockMonitorHost) {
            return app.restockMonitorController.runBackgroundPollPass()
        }
        registeredControllerProvider?.invoke()?.let { registered ->
            return registered.runBackgroundPollPass()
        }

        // Cold-start resilient standalone fallback using the same JSON store file.
        // Clean up temporary scope, repository preload job, and OkHttp pools before returning.
        val standaloneRepository = RestockRepositoryImpl(app)
        val standaloneScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val analyzerClient = StockPageAnalyzer.createDefaultHttpClient()
        val flareHttpClient = FlareSolverrClient.createDefaultHttpClient()
        val standaloneController = RestockMonitorControllerImpl(
            appContext = app,
            repository = standaloneRepository,
            analyzer = StockPageAnalyzer(
                httpClient = analyzerClient,
                flareSolverrClient = FlareSolverrClient(httpClient = flareHttpClient),
                settingsProvider = { standaloneRepository.getSettingsSnapshot() },
            ),
            notificationHelper = RestockNotificationHelper(app),
            scope = standaloneScope,
        )
        return try {
            standaloneController.runBackgroundPollPass()
        } finally {
            standaloneScope.cancel()
            standaloneRepository.close()
            runCatching { analyzerClient.dispatcher.executorService.shutdown() }
            runCatching { analyzerClient.connectionPool.evictAll() }
            runCatching { flareHttpClient.dispatcher.executorService.shutdown() }
            runCatching { flareHttpClient.connectionPool.evictAll() }
        }
    }

    companion object {
        internal const val MAX_RETRY_ATTEMPTS = 2

        @Volatile
        private var registeredControllerProvider: (() -> RestockMonitorController)? = null

        /**
         * Registers the app-wide [RestockMonitorController] provider so WorkManager background
         * passes share the same in-process mutex and live [StateFlow] without requiring
         * [android.app.Application] to implement [RestockMonitorHost].
         */
        fun registerControllerProvider(provider: (() -> RestockMonitorController)?) {
            registeredControllerProvider = provider
        }
    }
}
