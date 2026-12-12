package com.nodeseek.app.di

import android.content.Context
import android.os.Build
import com.nodeseek.app.BuildConfig
import com.nodeseek.app.data.activity.ActivityMonitorControllerImpl
import com.nodeseek.app.data.activity.ActivityMonitorWorker
import com.nodeseek.app.data.activity.ActivityPreferencesStore
import com.nodeseek.app.data.activity.ActivityWorkScheduler
import com.nodeseek.app.data.activity.DrandApiClient
import com.nodeseek.app.data.activity.ForumWatchActivityRepositoryImpl
import com.nodeseek.app.data.activity.LuckyDrawRepositoryImpl
import com.nodeseek.app.data.alerts.AlertForwarderImpl
import com.nodeseek.app.data.alerts.AlertForwardingStore
import com.nodeseek.app.data.backup.BackupManagerImpl
import com.nodeseek.app.data.backup.ContentFilterRepositoryBackupBridge
import com.nodeseek.app.data.backup.FullBackupV2Stores
import com.nodeseek.app.data.baseline.BenchmarkBaselineStore
import com.nodeseek.app.data.fleet.DomainRdapClient
import com.nodeseek.app.data.fleet.FleetAlertNotifier
import com.nodeseek.app.data.fleet.FleetMonitorWorker
import com.nodeseek.app.data.fleet.FleetRepositoryImpl
import com.nodeseek.app.data.fleet.FleetWorkScheduler
import com.nodeseek.app.data.fleet.JvmTlsCertificateInspector
import com.nodeseek.app.data.fleet.ProbePanelTerminalTransport
import com.nodeseek.app.data.local.BlockedUsersCache
import com.nodeseek.app.data.local.ContentFilterRepositoryImpl
import com.nodeseek.app.data.local.DataStoreBlockedUsersCache
import com.nodeseek.app.data.local.DraftRepositoryImpl
import com.nodeseek.app.data.local.FeedDiskCache
import com.nodeseek.app.data.local.NodePulseDatabase
import com.nodeseek.app.data.local.RadarPreferencesStore
import com.nodeseek.app.data.local.SettingsRepositoryImpl
import com.nodeseek.app.data.local.SettingsSecretCipherFactory
import com.nodeseek.app.data.local.SharedPreferencesAwayDigestStore
import com.nodeseek.app.data.local.SharedPreferencesCheckInStatusStore
import com.nodeseek.app.data.mail.SeekMailApiClient
import com.nodeseek.app.data.mail.SeekMailDiskCache
import com.nodeseek.app.data.mail.SeekMailRepositoryImpl
import com.nodeseek.app.data.mail.VpsMailAutoIngestServiceImpl
import java.io.File
import com.nodeseek.app.data.netbench.NetBenchHistoryStore
import com.nodeseek.app.data.network.AvatarCacheCoordinator
import com.nodeseek.app.data.network.CoilHttpClientFactory
import com.nodeseek.app.data.network.CsrfTokenStore
import com.nodeseek.app.data.network.NodeSeekApiClient
import com.nodeseek.app.data.network.UserAgentProvider
import com.nodeseek.app.data.network.WebViewCookieBridge
import com.nodeseek.app.data.network.WebViewSameOriginActionRunner
import com.nodeseek.app.data.overseas.OverseasIntelRepositoryImpl
import com.nodeseek.app.data.overseas.OverseasPromoMonitorControllerImpl
import com.nodeseek.app.data.overseas.OverseasPromoPreferencesStore
import com.nodeseek.app.data.overseas.OverseasPromoWorkScheduler
import com.nodeseek.app.data.overseas.OverseasPromoWorker
import com.nodeseek.app.data.radar.PulseRadarMonitor
import com.nodeseek.app.data.radar.RadarWorkScheduler
import com.nodeseek.app.data.remote.CloudHostHealthScheduler
import com.nodeseek.app.data.remote.CloudHostHealthWorker
import com.nodeseek.app.data.repository.BookmarkAndHistoryRepositoryImpl
import com.nodeseek.app.data.repository.CheckInRepositoryImpl
import com.nodeseek.app.data.repository.CommunityToolsRepositoryImpl
import com.nodeseek.app.data.repository.FileAccountCookieVault
import com.nodeseek.app.data.repository.ForumRepositoryImpl
import com.nodeseek.app.data.repository.InboxRepositoryImpl
import com.nodeseek.app.data.repository.MultiAccountManagerImpl
import com.nodeseek.app.data.repository.NodeImageHostRepositoryImpl
import com.nodeseek.app.data.repository.PollAndStardustRepositoryImpl
import com.nodeseek.app.data.repository.RadarRepositoryImpl
import com.nodeseek.app.data.repository.SessionRepositoryImpl
import com.nodeseek.app.data.repository.SharedPreferencesSessionSnapshotStore
import com.nodeseek.app.data.repository.UserRepositoryImpl
import com.nodeseek.app.data.restock.FlareSolverrClient
import com.nodeseek.app.data.restock.RemotePushOverrideStore
import com.nodeseek.app.data.restock.RemoteRestockCoordinator
import com.nodeseek.app.data.restock.RestockCheckWorker
import com.nodeseek.app.data.restock.RestockMonitorControllerImpl
import com.nodeseek.app.data.restock.RestockNotificationHelper
import com.nodeseek.app.data.restock.RestockRepositoryImpl
import com.nodeseek.app.data.restock.RestockWorkScheduler
import com.nodeseek.app.data.restock.StockPageAnalyzer
import com.nodeseek.app.data.restock.remote.RemoteRestockGatewayExecutionAdapter
import com.nodeseek.app.data.restock.remote.RemoteRestockSshManager
import com.nodeseek.app.data.ssh.JSchSshTransport
import com.nodeseek.app.data.ssh.SshServerVault
import com.nodeseek.app.data.tgcloud.TgCloudCoordinator
import com.nodeseek.app.data.tgcloud.TgCloudSettingsStore
import com.nodeseek.app.data.tgcloud.remote.TgCloudDaemonScriptBuilder
import com.nodeseek.app.data.tgcloud.remote.TgCloudGateway
import com.nodeseek.app.data.tgcloud.remote.TgCloudGatewayExecutionAdapter
import com.nodeseek.app.data.tgcloud.remote.TgCloudSshManager
import com.nodeseek.app.data.trust.OfficialTradeRepositoryImpl
import com.nodeseek.app.data.trust.SellerTrustRepositoryImpl
import com.nodeseek.app.data.update.AndroidApkUpdateInstaller
import com.nodeseek.app.data.update.AppUpdateManagerImpl
import com.nodeseek.app.data.update.GitHubReleaseClient
import com.nodeseek.app.data.valuation.ExchangeRateRepository
import com.nodeseek.app.data.valuation.TradeMarketReferenceRepositoryImpl
import com.nodeseek.app.data.widget.WidgetSnapshotRepositoryImpl
import com.nodeseek.app.domain.activity.ActivityMonitorController
import com.nodeseek.app.domain.activity.ActivityRepository
import com.nodeseek.app.domain.activity.LuckyDrawRepository
import com.nodeseek.app.domain.alerts.AlertForwarder
import com.nodeseek.app.domain.alerts.ForwardableAlertEvent
import com.nodeseek.app.domain.backup.BackupManager
import com.nodeseek.app.domain.filter.ContentFilterRepository
import com.nodeseek.app.domain.fleet.FleetRepository
import com.nodeseek.app.domain.mail.DefaultSeekMailOtpWatcher
import com.nodeseek.app.domain.mail.SeekMailOtpWatcher
import com.nodeseek.app.domain.mail.SeekMailRepository
import com.nodeseek.app.domain.mail.VpsMailAutoIngestService
import com.nodeseek.app.domain.overseas.OverseasIntelRepository
import com.nodeseek.app.domain.overseas.OverseasPromoMonitorController
import com.nodeseek.app.domain.radar.RadarMonitorController
import com.nodeseek.app.domain.radar.RadarPollingSettings
import com.nodeseek.app.domain.radar.RadarRepository
import com.nodeseek.app.domain.digest.AwayDigestRepository
import com.nodeseek.app.domain.digest.AwayDigestRepositoryImpl
import com.nodeseek.app.domain.repository.BookmarkAndHistoryRepository
import com.nodeseek.app.domain.repository.CheckInRepository
import com.nodeseek.app.domain.repository.CommunityToolsRepository
import com.nodeseek.app.domain.repository.DraftRepository
import com.nodeseek.app.domain.repository.ForumRepository
import com.nodeseek.app.domain.repository.ImageHostRepository
import com.nodeseek.app.domain.repository.InboxRepository
import com.nodeseek.app.domain.repository.MultiAccountManager
import com.nodeseek.app.domain.repository.PollAndStardustRepository
import com.nodeseek.app.domain.repository.AccountCookieVault
import com.nodeseek.app.domain.repository.SessionRepository
import com.nodeseek.app.domain.repository.SettingsRepository
import com.nodeseek.app.domain.repository.UserRepository
import com.nodeseek.app.domain.restock.RemoteRestockExecutionPort
import com.nodeseek.app.domain.restock.RestockMonitorController
import com.nodeseek.app.domain.restock.RestockRepository
import com.nodeseek.app.domain.restock.remote.RemoteRestockGateway
import com.nodeseek.app.domain.ssh.SshExecutionRecord
import com.nodeseek.app.domain.ssh.SshRunStatus
import com.nodeseek.app.domain.ssh.SshVaultRepository
import com.nodeseek.app.domain.tgcloud.TgCloudCoordinatorContract
import com.nodeseek.app.domain.tgcloud.TgCloudExecutionPort
import com.nodeseek.app.domain.trust.OfficialTradeRepository
import com.nodeseek.app.domain.trust.SellerTrustRepository
import com.nodeseek.app.domain.update.AppUpdateManager
import com.nodeseek.app.domain.valuation.TradeMarketReferenceRepository
import com.nodeseek.app.domain.widget.WidgetSnapshotRepository
import com.nodeseek.app.notifications.OtpWatchNotificationHelper
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import com.nodeseek.app.widget.GlanceWidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * Production [AppContainer] wiring Room, DataStore, WebView cookie & User-Agent bridging,
 * [NodeSeekApiClient], Coil image [OkHttpClient], and all concrete domain repositories.
 */
class DefaultAppContainer(
    context: Context,
) : AppContainer {

    private val appContext: Context = context.applicationContext ?: context
    override val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startupRecoveryDone = CompletableDeferred<Unit>()
    private val foregroundTransitionChannel = Channel<Boolean>(capacity = Channel.UNLIMITED)

    val database: NodePulseDatabase by lazy {
        NodePulseDatabase.getInstance(appContext)
    }

    val userAgentProvider: UserAgentProvider = UserAgentProvider()

    val cookieBridge: WebViewCookieBridge = WebViewCookieBridge()

    val csrfTokenStore: CsrfTokenStore by lazy {
        CsrfTokenStore()
    }

    val apiHttpClient: OkHttpClient by lazy {
        NodeSeekApiClient.createDefaultHttpClient(
            cookieBridge = cookieBridge,
            userAgentProvider = userAgentProvider,
            csrfTokenStore = csrfTokenStore,
        )
    }

    override val coilOkHttpClient: OkHttpClient by lazy {
        CoilHttpClientFactory.create(
            cookieBridge = cookieBridge,
            userAgentProvider = userAgentProvider,
        )
    }

    override val avatarCacheCoordinator: AvatarCacheCoordinator by lazy {
        AvatarCacheCoordinator()
    }

    val sameOriginActionRunner: WebViewSameOriginActionRunner by lazy {
        WebViewSameOriginActionRunner(
            context = appContext,
            cookieBridge = cookieBridge,
            userAgentProvider = userAgentProvider,
            csrfTokenStore = csrfTokenStore,
        )
    }

    val apiClient: NodeSeekApiClient by lazy {
        NodeSeekApiClient(
            httpClient = apiHttpClient,
            sameOriginTransport = sameOriginActionRunner,
            onConfigObserved = { config ->
                sessionRepositoryImpl.onConfigPayloadObserved(config)
            },
            sessionGenerationProvider = { sessionRepositoryImpl.currentSessionGeneration() },
            onConfigObservedWithGeneration = { config, expectedGeneration ->
                sessionRepositoryImpl.onConfigPayloadObserved(
                    config = config,
                    expectedGeneration = expectedGeneration,
                )
            },
        )
    }

    override val settingsRepository: SettingsRepository by lazy {
        SettingsRepositoryImpl(
            context = appContext,
            externalScope = applicationScope,
        )
    }

    override val contentFilterRepository: ContentFilterRepository by lazy {
        ContentFilterRepositoryImpl(
            context = appContext,
            externalScope = applicationScope,
        )
    }

    override val draftRepository: DraftRepository by lazy {
        DraftRepositoryImpl(draftDao = database.draftDao())
    }

    private val sessionRepositoryImpl: SessionRepositoryImpl by lazy {
        SessionRepositoryImpl(
            apiClientProvider = { apiClient },
            cookieBridge = cookieBridge,
            sessionSnapshotStore = SharedPreferencesSessionSnapshotStore(appContext),
        ).also { sessionRepo ->
            sessionRepo.unreadCountListener = { unreadCount ->
                inboxRepositoryImpl.onPiggybackedUnreadCount(unreadCount)
            }
            sessionRepo.embeddedCategoriesListener = { categories, uid ->
                forumRepositoryImpl.onEmbeddedCategoriesObserved(categories, uid)
            }
            sessionRepo.activeUidChangedListener = { uid ->
                settingsRepository.onActiveAccountChanged(uid)
                if (uid > 0L) {
                    avatarCacheCoordinator.invalidateAvatarForUid(uid)
                }
            }
            val initialUid = sessionRepo.sessionState.value?.uid ?: 0L
            settingsRepository.onActiveAccountChanged(initialUid)
            if (initialUid > 0L) {
                avatarCacheCoordinator.invalidateAvatarForUid(initialUid)
            }
            sessionRepo.onVerifiedCallback = {
                sameOriginActionRunner.markVerifiedByUser()
                forumRepositoryImpl.clearRssFallbackCache()
            }
            sessionRepo.onAuthVerifiedListener = { uid ->
                if (uid > 0L) {
                    avatarCacheCoordinator.invalidateAvatarForUid(uid)
                }
            }
            sessionRepo.onChallengeClearedOrAuthenticated = {
                forumRepositoryImpl.clearRssFallbackCache()
            }
            sessionRepo.onSignedOutWithUidCallback = { uid ->
                applicationScope.launch {
                    runCatching { blockedUsersCache.clearForUid(uid) }
                    runCatching { awayDigestStore.clearForAccount(uid) }
                    runCatching { checkInRepository.clearPersistedStatusForUid(uid) }
                }
            }
            sessionRepo.onSignedOutCallback = {
                checkInRepository.clearCachedStatus()
                bookmarkAndHistoryRepository.clearMemoryCache()
                forumRepositoryImpl.clearRssFallbackCache()
            }
        }
    }

    private val inboxRepositoryImpl: InboxRepositoryImpl by lazy {
        InboxRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
            watermarkStore = radarPreferencesStore,
        )
    }

    private val bookmarkAndHistoryRepositoryImpl: BookmarkAndHistoryRepositoryImpl by lazy {
        BookmarkAndHistoryRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
            bookmarkDao = database.bookmarkDao(),
            readHistoryDao = database.readHistoryDao(),
        )
    }

    val feedDiskCache: FeedDiskCache by lazy {
        FeedDiskCache(
            cacheDir = File(appContext.filesDir, "feed_cache_v1"),
            ioScope = applicationScope,
        )
    }

    private val forumRepositoryImpl: ForumRepositoryImpl by lazy {
        ForumRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
            settingsRepository = settingsRepository,
            categoryDao = database.categoryDao(),
            readHistoryDao = database.readHistoryDao(),
            bookmarkDao = database.bookmarkDao(),
            bookmarkAndHistoryRepository = bookmarkAndHistoryRepositoryImpl,
            backgroundScope = applicationScope,
            feedDiskCache = feedDiskCache,
            blockedUsersCache = blockedUsersCache,
        )
    }

    override val sessionRepository: SessionRepository
        get() = sessionRepositoryImpl

    val accountCookieVault: AccountCookieVault by lazy {
        FileAccountCookieVault.forContext(appContext)
    }

    override val multiAccountManager: MultiAccountManager by lazy {
        MultiAccountManagerImpl(
            vault = accountCookieVault,
            cookieStore = cookieBridge,
            sessionRepository = sessionRepositoryImpl,
            apiClientProvider = { apiClient },
            checkInRepository = checkInRepository,
            bookmarkAndHistoryRepository = bookmarkAndHistoryRepository,
            forumRepository = forumRepository,
            externalScope = applicationScope,
            settingsRepository = settingsRepository,
            onAccountRemoved = { removedUid ->
                runCatching { blockedUsersCache.clearForUid(removedUid) }
                runCatching { awayDigestStore.clearForAccount(removedUid) }
                runCatching { checkInRepository.clearPersistedStatusForUid(removedUid) }
            },
        )
    }

    override val inboxRepository: InboxRepository
        get() = inboxRepositoryImpl

    override val bookmarkAndHistoryRepository: BookmarkAndHistoryRepository
        get() = bookmarkAndHistoryRepositoryImpl

    override val forumRepository: ForumRepository
        get() = forumRepositoryImpl

    private val awayDigestStore: SharedPreferencesAwayDigestStore by lazy {
        SharedPreferencesAwayDigestStore(
            context = appContext,
            accountUidProvider = { sessionRepositoryImpl.sessionState.value?.uid ?: 0L },
            blockedUsersCache = blockedUsersCache,
        )
    }

    override val awayDigestRepository: AwayDigestRepository by lazy {
        AwayDigestRepositoryImpl(
            store = awayDigestStore,
            forumRepository = forumRepositoryImpl,
            bookmarkAndHistoryRepository = bookmarkAndHistoryRepositoryImpl,
            sessionRepository = sessionRepositoryImpl,
            settingsRepository = settingsRepository,
            contentFilterRepository = contentFilterRepository,
            scope = applicationScope,
            blockedUsersCache = blockedUsersCache,
        )
    }

    override val checkInRepository: CheckInRepository by lazy {
        CheckInRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
            statusStore = SharedPreferencesCheckInStatusStore(appContext),
            backgroundScope = applicationScope,
        )
    }

    override val blockedUsersCache: BlockedUsersCache by lazy {
        DataStoreBlockedUsersCache(
            context = appContext,
            accountUidProvider = { sessionRepositoryImpl.sessionState.value?.uid ?: 0L },
        )
    }

    override val userRepository: UserRepository by lazy {
        UserRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
            blockedUsersCache = blockedUsersCache,
            knownTopicsResolver = { topicIds -> forumRepositoryImpl.resolveKnownTopics(topicIds) },
        )
    }

    override val imageHostRepository: ImageHostRepository by lazy {
        NodeImageHostRepositoryImpl(
            apiClientProvider = { apiClient },
            settingsRepository = settingsRepository,
            sessionRepository = sessionRepositoryImpl,
        )
    }

    val seekMailDiskCache: SeekMailDiskCache by lazy {
        SeekMailDiskCache(
            cacheDir = File(appContext.filesDir, "seek_mail_cache_v1"),
            ioScope = applicationScope,
        )
    }

    val seekMailApiClient: SeekMailApiClient by lazy {
        SeekMailApiClient(
            baseHttpClient = apiHttpClient,
        )
    }

    override val vpsMailAutoIngestService: VpsMailAutoIngestService by lazy {
        VpsMailAutoIngestServiceImpl(
            fleetRepository = fleetRepository,
            sshVaultRepository = sshVaultRepository,
            stateFile = File(appContext.filesDir, VpsMailAutoIngestServiceImpl.STATE_FILE_NAME),
            mailDetailPeeker = { mailId ->
                val apiKey = settingsRepository.settings.value.seekMailApiKey.trim()
                if (apiKey.isEmpty() || mailId <= 0L) {
                    null
                } else {
                    seekMailDiskCache.getMailDetail(apiKey, mailId)?.detail
                        ?: runCatching {
                            seekMailApiClient.getMailDetail(apiKey = apiKey, mailId = mailId)
                                .also { fresh -> seekMailDiskCache.saveMailDetail(apiKey, mailId, fresh) }
                        }.getOrNull()
                }
            },
        )
    }

    override val seekMailRepository: SeekMailRepository by lazy {
        SeekMailRepositoryImpl(
            apiClient = seekMailApiClient,
            settingsRepository = settingsRepository,
            diskCache = seekMailDiskCache,
            externalScope = applicationScope,
            vpsMailAutoIngestService = vpsMailAutoIngestService,
        )
    }

    val otpWatchNotificationHelper: OtpWatchNotificationHelper by lazy {
        OtpWatchNotificationHelper(appContext)
    }

    override val seekMailOtpWatcher: SeekMailOtpWatcher by lazy {
        DefaultSeekMailOtpWatcher(
            seekMailRepository = seekMailRepository,
            settingsRepository = settingsRepository,
            notificationSink = otpWatchNotificationHelper,
            scope = applicationScope,
            alertForwarder = alertForwarder,
        )
    }

    val alertForwardingStore: AlertForwardingStore by lazy {
        AlertForwardingStore.forContext(appContext)
    }

    val tgCloudSettingsStore: TgCloudSettingsStore by lazy {
        TgCloudSettingsStore.forContext(appContext)
    }

    val tgCloudGateway: TgCloudGateway by lazy {
        val sshTransport = JSchSshTransport(vaultRepository = sshVaultRepository)
        TgCloudSshManager(
            vaultRepository = sshVaultRepository,
            sshTransport = sshTransport,
            sftpTransport = sshTransport,
            panelTerminalTransport = ProbePanelTerminalTransport(
                fleetRepository = fleetRepository,
                httpClient = apiHttpClient,
            ),
        )
    }

    val tgCloudExecutionPort: TgCloudExecutionPort by lazy {
        TgCloudGatewayExecutionAdapter(gateway = tgCloudGateway)
    }

    val tgCloudCoordinatorImpl: TgCloudCoordinator by lazy {
        TgCloudCoordinator(
            settingsStore = tgCloudSettingsStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVaultRepository,
            sessionRepository = sessionRepository,
            sessionCookieStore = cookieBridge,
            accountCookieVault = accountCookieVault,
            userAgentProvider = userAgentProvider,
            radarRepository = radarRepository,
            radarWatermarkStore = radarPreferencesStore,
            fleetRepository = fleetRepository,
            overseasIntelRepository = overseasIntelRepository,
            overseasPromoMonitorController = overseasPromoMonitorController,
            overseasPromoPreferencesStore = overseasPromoPreferencesStore,
            activityMonitorController = activityMonitorController,
            activityPreferencesStore = activityPreferencesStore,
            settingsRepository = settingsRepository,
            executionPort = tgCloudExecutionPort,
            scope = applicationScope,
            expectedScriptVersion = TgCloudDaemonScriptBuilder.CURRENT_SCRIPT_VERSION,
        )
    }

    override val tgCloudCoordinator: TgCloudCoordinatorContract
        get() = tgCloudCoordinatorImpl

    override val alertForwarder: AlertForwarder by lazy {
        AlertForwarderImpl(
            store = alertForwardingStore,
            baseHttpClient = apiHttpClient,
            allowLoopbackTargets = false,
            shouldSuppressCloudHostedEvent = { event ->
                tgCloudCoordinatorImpl.isTypeActivelyCloudHosted(event.telegramType)
            },
        )
    }

    override val widgetSnapshotRepository: WidgetSnapshotRepository by lazy {
        WidgetSnapshotRepositoryImpl(
            fleetRepository = fleetRepository,
            sessionRepository = sessionRepository,
            checkInRepository = checkInRepository,
            settingsRepository = settingsRepository,
            radarRepository = radarRepository,
            seekMailRepository = seekMailRepository,
        )
    }

    private val radarPreferencesStore: RadarPreferencesStore by lazy {
        RadarPreferencesStore(appContext)
    }

    override val notificationDispatcher: PulseNotificationDispatcher by lazy {
        PulseNotificationDispatcher(appContext)
    }

    private val radarRepositoryImpl: RadarRepositoryImpl by lazy {
        RadarRepositoryImpl(
            radarDao = database.radarDao(),
            preferencesStore = radarPreferencesStore,
        )
    }

    override val radarRepository: RadarRepository
        get() = radarRepositoryImpl

    override val radarMonitorController: RadarMonitorController by lazy {
        PulseRadarMonitor(
            appContext = appContext,
            scope = applicationScope,
            apiClient = apiClient,
            inboxRepository = inboxRepositoryImpl,
            sessionRepository = sessionRepositoryImpl,
            settingsRepository = settingsRepository,
            radarRepository = radarRepositoryImpl,
            notificationDispatcher = notificationDispatcher,
            watermarkStore = radarPreferencesStore,
            alertForwarder = alertForwarder,
            isTypeActivelyCloudHosted = { type ->
                tgCloudCoordinatorImpl.isTypeActivelyCloudHosted(type)
            },
        )
    }

    val radarWorkScheduler: RadarWorkScheduler by lazy {
        RadarWorkScheduler(appContext)
    }

    fun startBackgroundRadarScheduling() {
        val cloudAwareRadarSettingsFlow = flow {
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            emitAll(
                combine(
                    radarRepository.pollingSettingsFlow,
                    tgCloudCoordinatorImpl.stateFlow,
                    alertForwarder.configFlow,
                ) { pollingSettings, _, _ ->
                    tgCloudCoordinatorImpl.effectiveRadarPollingSettingsForWorkManager(pollingSettings)
                },
            )
        }
        radarWorkScheduler.observePollingSettings(
            scope = applicationScope,
            pollingSettingsFlow = cloudAwareRadarSettingsFlow,
        )
    }

    fun onAppEnteredForeground() {
        radarWorkScheduler.onAppEnteredForeground()
        awayDigestRepository.onAppForegrounded()
        tgCloudCoordinatorImpl.onAppForegrounded()
        avatarCacheCoordinator.onAppEnteredForeground(
            activeUid = sessionRepository.sessionState.value?.uid,
        )
    }

    fun onAppEnteredBackground() {
        appUpdateManager.onAppBackgrounded()
        awayDigestRepository.onAppBackgrounded()
        avatarCacheCoordinator.onAppEnteredBackground()
        radarWorkScheduler.onAppEnteredBackgroundAsync(applicationScope) {
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            val raw = runCatching { radarRepository.getPollingSettings() }
                .getOrDefault(RadarPollingSettings())
            tgCloudCoordinatorImpl.effectiveRadarPollingSettingsForWorkManager(raw)
        }
    }

    fun onAppClosed() {
        awayDigestRepository.onAppClosed()
    }

    val gitHubReleaseClient: GitHubReleaseClient by lazy {
        GitHubReleaseClient(
            baseHttpClient = apiHttpClient,
            owner = BuildConfig.GITHUB_OWNER,
            repo = BuildConfig.GITHUB_REPO,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
        )
    }

    override val appUpdateManager: AppUpdateManager by lazy {
        AppUpdateManagerImpl(
            releaseClient = gitHubReleaseClient,
            settingsRepository = settingsRepository,
            installer = AndroidApkUpdateInstaller(appContext),
            cacheFile = File(appContext.filesDir, AppUpdateManagerImpl.CACHE_FILE_NAME),
            apkDirectory = File(appContext.cacheDir, AppUpdateManagerImpl.APK_CACHE_DIR_NAME),
            externalScope = applicationScope,
            mainDispatcher = Dispatchers.Main.immediate,
        )
    }

    private val backupRestoreJournalFile: File by lazy {
        File(
            appContext.filesDir,
            com.nodeseek.app.data.backup.FileBackupRestoreJournalStore.DEFAULT_JOURNAL_FILE_NAME,
        )
    }

    override val backupManager: BackupManager by lazy {
        BackupManagerImpl(
            settingsRepository = settingsRepository,
            radarRepository = radarRepository,
            bookmarkAndHistoryRepository = bookmarkAndHistoryRepository,
            draftRepository = draftRepository,
            userRepository = userRepository,
            sessionRepository = sessionRepository,
            blockedUsersCache = blockedUsersCache,
            contentFilterBackupBridge = ContentFilterRepositoryBackupBridge(contentFilterRepository),
            onRadarSettingsRestored = { restored ->
                radarWorkScheduler.sync(
                    tgCloudCoordinatorImpl.effectiveRadarPollingSettingsForWorkManager(restored),
                )
            },
            transactionRunner = com.nodeseek.app.data.backup.RoomLocalRestoreTransactionRunner(database),
            restoreJournalStore = com.nodeseek.app.data.backup.FileBackupRestoreJournalStore(
                journalFile = backupRestoreJournalFile,
                journalCipher = SettingsSecretCipherFactory.createDefault(appContext),
            ),
            fullBackupStores = FullBackupV2Stores(
                fleetRepository = fleetRepository,
                restockRepository = restockRepository,
                sshVaultRepository = sshVaultRepository,
                seekMailRepository = seekMailRepository,
                overseasIntelRepository = overseasIntelRepository,
                overseasPromoPreferencesStore = overseasPromoPreferencesStore,
                activityPreferencesStore = activityPreferencesStore,
                sellerTrustRepository = sellerTrustRepository,
                officialTradeRepository = officialTradeRepository,
                netBenchHistoryStore = netBenchHistoryStore,
                exchangeRateRepository = exchangeRateRepository,
                benchmarkBaselineRepository = benchmarkBaselineRepository,
                alertForwardingStore = alertForwardingStore,
                tgCloudSettingsStore = tgCloudSettingsStore,
            ),
            remotePushOverrideStore = remotePushOverrideStore,
        )
    }

    init {
        applicationScope.launch {
            try {
                if (backupRestoreJournalFile.isFile) {
                    runCatching { backupManager.recoverPendingRestoreIfNeeded() }
                }
            } finally {
                startupRecoveryDone.complete(Unit)
            }
            runCatching { multiAccountManager.initializeAndSyncActiveAccount() }
        }
        applicationScope.launch {
            startupRecoveryDone.await()
            for (inForeground in foregroundTransitionChannel) {
                runCatching { handleForegroundTransitionLocked(inForeground) }
            }
        }
    }

    override val exchangeRateRepository: ExchangeRateRepository by lazy {
        ExchangeRateRepository.forContext(appContext)
    }

    override val tradeMarketReferenceRepository: TradeMarketReferenceRepository by lazy {
        TradeMarketReferenceRepositoryImpl(
            forumRepository = forumRepository,
            bookmarkAndHistoryRepository = bookmarkAndHistoryRepository,
            exchangeRateRepository = exchangeRateRepository,
        )
    }

    override val restockNotificationHelper: RestockNotificationHelper by lazy {
        RestockNotificationHelper(appContext)
    }

    val remotePushOverrideStore: RemotePushOverrideStore by lazy {
        RemotePushOverrideStore.forContext(appContext)
    }

    override val restockRepository: RestockRepository by lazy {
        RestockRepositoryImpl(
            context = appContext,
            remotePushOverrideStore = remotePushOverrideStore,
        )
    }

    override val flareSolverrClient: FlareSolverrClient by lazy {
        FlareSolverrClient()
    }

    val remoteRestockGateway: RemoteRestockGateway by lazy {
        val sshTransport = JSchSshTransport(vaultRepository = sshVaultRepository)
        RemoteRestockSshManager(
            vaultRepository = sshVaultRepository,
            sshTransport = sshTransport,
            sftpTransport = sshTransport,
            panelTerminalTransport = ProbePanelTerminalTransport(
                fleetRepository = fleetRepository,
                httpClient = apiHttpClient,
            ),
        )
    }

    override val remoteRestockExecutionPort: RemoteRestockExecutionPort by lazy {
        RemoteRestockGatewayExecutionAdapter(gateway = remoteRestockGateway)
    }

    val remoteRestockCoordinator: RemoteRestockCoordinator by lazy {
        RemoteRestockCoordinator(
            restockRepository = restockRepository,
            remotePushOverrideStore = remotePushOverrideStore,
            alertForwarder = alertForwarder,
            sshVaultRepository = sshVaultRepository,
            fleetRepository = fleetRepository,
            executionPort = remoteRestockExecutionPort,
            notificationHelper = restockNotificationHelper,
            scope = applicationScope,
        )
    }

    override val remoteRestockHosting: RemoteRestockHostingDependencies by lazy {
        object : RemoteRestockHostingDependencies {
            override val coordinator: RemoteRestockCoordinator
                get() = remoteRestockCoordinator
            override val pushOverrideStore: RemotePushOverrideStore
                get() = remotePushOverrideStore
        }
    }

    val stockPageAnalyzer: StockPageAnalyzer by lazy {
        StockPageAnalyzer(
            flareSolverrClient = flareSolverrClient,
            settingsProvider = { restockRepository.getSettingsSnapshot() },
        )
    }

    override val restockMonitorController: RestockMonitorController by lazy {
        RestockMonitorControllerImpl(
            appContext = appContext,
            repository = restockRepository,
            analyzer = stockPageAnalyzer,
            notificationHelper = restockNotificationHelper,
            scope = applicationScope,
            alertForwarder = alertForwarder,
            remoteExecutionPort = remoteRestockExecutionPort,
            onCloudManualRefresh = remoteRestockCoordinator::refreshFromCloudForManualCheck,
        )
    }

    val restockWorkScheduler: RestockWorkScheduler by lazy {
        RestockWorkScheduler(appContext)
    }

    val cloudHostHealthScheduler: CloudHostHealthScheduler by lazy {
        CloudHostHealthScheduler(appContext)
    }

    override val overseasIntelRepository: OverseasIntelRepository by lazy {
        OverseasIntelRepositoryImpl(
            context = appContext,
        )
    }

    val overseasPromoPreferencesStore: OverseasPromoPreferencesStore by lazy {
        OverseasPromoPreferencesStore(context = appContext)
    }

    override val overseasPromoMonitorController: OverseasPromoMonitorController by lazy {
        OverseasPromoMonitorControllerImpl(
            appContext = appContext,
            repository = overseasIntelRepository,
            preferencesStore = overseasPromoPreferencesStore,
            notificationDispatcher = notificationDispatcher,
            scope = applicationScope,
            alertForwarder = alertForwarder,
            isTypeActivelyCloudHosted = { type ->
                tgCloudCoordinatorImpl.isTypeActivelyCloudHosted(type)
            },
        )
    }

    val overseasPromoWorkScheduler: OverseasPromoWorkScheduler by lazy {
        OverseasPromoWorkScheduler(appContext)
    }

    override val activityRepository: ActivityRepository by lazy {
        ForumWatchActivityRepositoryImpl(
            context = appContext,
            externalScope = applicationScope,
        )
    }

    val activityPreferencesStore: ActivityPreferencesStore by lazy {
        ActivityPreferencesStore(context = appContext)
    }

    override val activityMonitorController: ActivityMonitorController by lazy {
        ActivityMonitorControllerImpl(
            appContext = appContext,
            repository = activityRepository,
            preferencesStore = activityPreferencesStore,
            notificationDispatcher = notificationDispatcher,
            scope = applicationScope,
            alertForwarder = alertForwarder,
        )
    }

    val activityWorkScheduler: ActivityWorkScheduler by lazy {
        ActivityWorkScheduler(appContext)
    }

    val drandApiClient: DrandApiClient by lazy {
        DrandApiClient(baseHttpClient = apiHttpClient)
    }

    override val luckyDrawRepository: LuckyDrawRepository by lazy {
        LuckyDrawRepositoryImpl(
            apiClientProvider = { apiClient },
            drandApiClient = drandApiClient,
            sessionRepository = sessionRepositoryImpl,
        )
    }

    override val pollAndStardustRepository: PollAndStardustRepository by lazy {
        PollAndStardustRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
        )
    }

    override val communityToolsRepository: CommunityToolsRepository by lazy {
        CommunityToolsRepositoryImpl(
            apiClientProvider = { apiClient },
            sessionRepository = sessionRepositoryImpl,
        )
    }

    override val sellerTrustRepository: SellerTrustRepository by lazy {
        SellerTrustRepositoryImpl.forContext(
            context = appContext,
            userRepository = userRepository,
            forumRepository = forumRepository,
            baseHttpClient = apiHttpClient,
            userAgentProvider = userAgentProvider,
            sameOriginTransport = sameOriginActionRunner,
            onConfigObserved = { config ->
                sessionRepositoryImpl.onConfigPayloadObserved(config)
            },
            sessionGenerationProvider = { sessionRepositoryImpl.currentSessionGeneration() },
            onConfigObservedWithGeneration = { config, expectedGeneration ->
                sessionRepositoryImpl.onConfigPayloadObserved(
                    config = config,
                    expectedGeneration = expectedGeneration,
                )
            },
        )
    }

    override val officialTradeRepository: OfficialTradeRepository by lazy {
        OfficialTradeRepositoryImpl.forContext(
            context = appContext,
            baseHttpClient = apiHttpClient,
        )
    }

    override val fleetRepository: FleetRepository by lazy {
        FleetRepositoryImpl.forContext(appContext)
    }

    val fleetAlertNotifier: FleetAlertNotifier by lazy {
        FleetAlertNotifier(appContext)
    }

    override val fleetWorkScheduler: FleetWorkScheduler by lazy {
        FleetWorkScheduler(appContext)
    }

    override val netBenchHistoryStore: NetBenchHistoryStore by lazy {
        NetBenchHistoryStore.forContext(appContext)
    }

    override val benchmarkBaselineRepository: com.nodeseek.app.domain.baseline.BenchmarkBaselineRepository by lazy {
        BenchmarkBaselineStore.forContext(appContext)
    }

    override val domainRdapClient: DomainRdapClient by lazy {
        DomainRdapClient()
    }

    override val tlsCertificateInspector: com.nodeseek.app.domain.fleet.TlsCertificateInspector by lazy {
        JvmTlsCertificateInspector()
    }

    override val sshVaultRepository: SshVaultRepository by lazy {
        SshServerVault.getDefault(appContext)
    }

    override val sshSessionManager: com.nodeseek.app.ui.ssh.LiteSshSessionManager by lazy {
        com.nodeseek.app.ui.ssh.LiteSshSessionManager(
            vaultRepository = sshVaultRepository,
            executor = com.nodeseek.app.domain.ssh.LiteSshExecutor(
                transport = com.nodeseek.app.data.ssh.JSchSshTransport(
                    vaultRepository = sshVaultRepository,
                ),
                processingDispatcher = Dispatchers.Default,
            ),
            externalScope = applicationScope,
            foregroundServiceController = com.nodeseek.app.ui.ssh.AndroidSshForegroundServiceController(
                context = appContext,
                notificationDispatcher = notificationDispatcher,
            ),
            onBenchmarkCompleted = { record, errorDetail ->
                notificationDispatcher.postSshBenchmarkCompletedNotification(
                    record = record,
                    errorDetail = errorDetail,
                )
                applicationScope.launch {
                    forwardSshBenchmarkCompletedSafely(
                        alertForwarder = alertForwarder,
                        record = record,
                        errorDetail = errorDetail,
                    )
                }
            },
            baseHttpClient = apiHttpClient,
            benchmarkBaselineRepository = benchmarkBaselineRepository,
        )
    }

    fun registerBackgroundWorkerProviders() {
        RestockCheckWorker.registerControllerProvider { restockMonitorController }
        OverseasPromoWorker.registerControllerProvider { overseasPromoMonitorController }
        ActivityMonitorWorker.registerControllerProvider { activityMonitorController }
        FleetMonitorWorker.externalRepositoryFactory = { fleetRepository }
        FleetMonitorWorker.externalAlertForwarderFactory = { alertForwarder }
        CloudHostHealthWorker.registerDependenciesProvider {
            CloudHostHealthWorker.dependenciesFromContainer(
                appContext = appContext,
                container = this,
                ensureExtraHydrated = {
                    runCatching { overseasPromoPreferencesStore.ensureLoaded() }
                    runCatching { activityPreferencesStore.ensureLoaded() }
                    runCatching { remotePushOverrideStore.ensureLoaded() }
                },
                radarWorkScheduler = radarWorkScheduler,
                restockWorkScheduler = restockWorkScheduler,
                overseasPromoWorkScheduler = overseasPromoWorkScheduler,
                activityWorkScheduler = activityWorkScheduler,
                cloudHostHealthScheduler = cloudHostHealthScheduler,
            )
        }
    }

    fun startBackgroundServicesAsync(
        isForegroundProvider: () -> Boolean,
    ) {
        applicationScope.launch {
            startupRecoveryDone.await()
            runCatching { notificationDispatcher.ensureChannels() }
            runCatching { otpWatchNotificationHelper.ensureChannel() }
            runCatching { alertForwardingStore.ensureLoaded() }
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { remotePushOverrideStore.ensureLoaded() }
            runCatching { userAgentProvider.initFromContext(appContext) }
            runCatching { tgCloudCoordinatorImpl.start() }
            runCatching { startBackgroundRadarScheduling() }
            runCatching { startBackgroundFeatureSchedulers() }
            runCatching { startWidgetSnapshotObserver() }
            val inForeground = isForegroundProvider()
            runCatching {
                if (inForeground) {
                    tgCloudCoordinatorImpl.onAppForegrounded()
                }
            }
            runCatching {
                radarMonitorController.onForegroundChanged(inForeground)
                radarMonitorController.start()
            }
            runCatching {
                remoteRestockCoordinator.start()
                if (inForeground) {
                    applicationScope.launch {
                        runCatching { remoteRestockCoordinator.onAppLaunchOrForegroundCheck(force = false) }
                    }
                }
            }
            runCatching {
                restockMonitorController.onForegroundChanged(inForeground)
                restockMonitorController.start()
            }
            runCatching {
                overseasPromoMonitorController.onForegroundChanged(inForeground)
                overseasPromoMonitorController.start()
            }
            runCatching {
                activityMonitorController.onForegroundChanged(inForeground)
                activityMonitorController.start()
            }
        }
    }

    fun dispatchForegroundTransitionAsync(inForeground: Boolean) {
        foregroundTransitionChannel.trySend(inForeground)
    }

    private suspend fun handleForegroundTransitionLocked(inForeground: Boolean) {
        if (inForeground) {
            onAppEnteredForeground()
            radarMonitorController.onForegroundChanged(true)
            restockMonitorController.onForegroundChanged(true)
            applicationScope.launch {
                runCatching { remoteRestockCoordinator.onAppLaunchOrForegroundCheck(force = false) }
            }
            overseasPromoMonitorController.onForegroundChanged(true)
            activityMonitorController.onForegroundChanged(true)
        } else {
            radarMonitorController.onForegroundChanged(false)
            onAppEnteredBackground()
            restockMonitorController.onForegroundChanged(false)
            overseasPromoMonitorController.onForegroundChanged(false)
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            runCatching { overseasPromoPreferencesStore.ensureLoaded() }
            overseasPromoWorkScheduler.onAppEnteredBackground(
                tgCloudCoordinatorImpl.effectiveOverseasPromoSettingsForWorkManager(
                    overseasPromoMonitorController.settingsFlow.value,
                ),
            )
            activityMonitorController.onForegroundChanged(false)
            runCatching { activityPreferencesStore.ensureLoaded() }
            activityWorkScheduler.onAppEnteredBackground(
                tgCloudCoordinatorImpl.effectiveActivitySettingsForWorkManager(
                    activityMonitorController.settingsFlow.value,
                ),
            )
        }
    }

    fun startBackgroundFeatureSchedulers() {
        restockNotificationHelper.ensureChannel()
        fleetAlertNotifier.ensureChannels()
        registerBackgroundWorkerProviders()
        applicationScope.launch {
            runCatching { activityRepository.loadCachedActivities() }
        }
        restockWorkScheduler.observe(
            scope = applicationScope,
            settingsFlow = restockRepository.settingsFlow,
            watchItemsFlow = restockRepository.watchItemsFlow,
        )
        val cloudAwareOverseasSettingsFlow = flow {
            runCatching { overseasPromoPreferencesStore.ensureLoaded() }
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            emitAll(
                combine(
                    overseasPromoMonitorController.settingsFlow,
                    tgCloudCoordinatorImpl.stateFlow,
                    alertForwarder.configFlow,
                ) { settings, _, _ ->
                    tgCloudCoordinatorImpl.effectiveOverseasPromoSettingsForWorkManager(settings)
                },
            )
        }
        overseasPromoWorkScheduler.observe(
            scope = applicationScope,
            settingsFlow = cloudAwareOverseasSettingsFlow,
        )
        val cloudAwareActivitySettingsFlow = flow {
            runCatching { activityPreferencesStore.ensureLoaded() }
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            emitAll(
                combine(
                    activityMonitorController.settingsFlow,
                    tgCloudCoordinatorImpl.stateFlow,
                    alertForwarder.configFlow,
                ) { settings, _, _ ->
                    tgCloudCoordinatorImpl.effectiveActivitySettingsForWorkManager(settings)
                },
            )
        }
        activityWorkScheduler.observe(
            scope = applicationScope,
            settingsFlow = cloudAwareActivitySettingsFlow,
        )
        applicationScope.launch {
            runCatching { fleetRepository.loadPersistedState() }
        }
        val cloudAwareFleetSettingsFlow = flow {
            runCatching { tgCloudSettingsStore.ensureLoaded() }
            runCatching { alertForwardingStore.ensureLoaded() }
            emitAll(
                combine(
                    fleetRepository.monitorSettingsFlow,
                    fleetRepository.panelsFlow,
                    fleetRepository.assetsFlow,
                    tgCloudCoordinatorImpl.stateFlow,
                    alertForwarder.configFlow,
                ) { settings, panels, assets, _, _ ->
                    tgCloudCoordinatorImpl.effectiveFleetMonitorSettingsForWorkManager(
                        settings = settings,
                        panels = panels,
                        assets = assets,
                    )
                },
            )
        }
        val fleetHasActiveTargetsFlow = combine(
            fleetRepository.panelsFlow,
            fleetRepository.assetsFlow,
        ) { panels, assets ->
            FleetWorkScheduler.hasActiveTargets(panels, assets)
        }
        fleetWorkScheduler.observeMonitorSettings(
            scope = applicationScope,
            settingsFlow = cloudAwareFleetSettingsFlow,
            hasActiveTargetsFlow = fleetHasActiveTargetsFlow,
            isPersistedStateLoadedFlow = fleetRepository.isPersistedStateLoadedFlow,
        )
        cloudHostHealthScheduler.observeHydrated(
            scope = applicationScope,
            hydrate = {
                runCatching { tgCloudCoordinatorImpl.ensureLoadedSettings() }
                runCatching { restockRepository.getSettingsSnapshot() }
            },
            tgCloudStateFlow = tgCloudCoordinatorImpl.stateFlow,
            restockSettingsFlow = restockRepository.settingsFlow,
        )
    }

    @OptIn(FlowPreview::class)
    private fun startWidgetSnapshotObserver() {
        applicationScope.launch {
            val loadedSettings = runCatching {
                settingsRepository.awaitLoadedSettings()
            }.getOrNull()
            if (loadedSettings != null &&
                (loadedSettings.seekMailApiKey.isNotBlank() ||
                    loadedSettings.preferRandomCheckIn ||
                    sessionRepository.sessionState.value != null)
            ) {
                GlanceWidgetUpdater.updateAll(appContext)
            }
            merge(
                fleetRepository.snapshotsFlow.drop(1).map { },
                fleetRepository.assetsFlow.drop(1).map { },
                checkInRepository.checkInStatus.drop(1).map { },
                radarRepository.unreadAlertCountFlow.drop(1).map { },
                radarRepository.pollingSettingsFlow.drop(1).map { },
                sessionRepository.sessionState.drop(1).map { },
                settingsRepository.settings
                    .map { it.preferRandomCheckIn to it.seekMailApiKey }
                    .distinctUntilChanged()
                    .drop(1)
                    .map { },
            )
                .debounce(750L)
                .collect {
                    GlanceWidgetUpdater.updateAll(appContext)
                }
        }
    }
}

internal fun buildSshBenchmarkCompletedEvent(
    record: SshExecutionRecord,
    errorDetail: String? = null,
    occurredAtEpochMillis: Long = System.currentTimeMillis(),
): ForwardableAlertEvent.SshBenchmarkCompleted {
    val hostLabel = record.serverAlias.trim()
        .ifBlank { record.serverHost.trim() }
        .ifBlank { "VPS" }
    val presetTitle = record.presetName.trim()
        .ifBlank { record.tabTitle.trim() }
        .ifBlank { "SSH 测机" }
    val succeeded = record.status == SshRunStatus.SUCCEEDED
    val durationSeconds = (record.durationMillis / 1000L).coerceAtLeast(0L)
    val summaryText = when (record.status) {
        SshRunStatus.SUCCEEDED -> {
            val exitPart = record.exitCode?.let { "退出码 $it" } ?: "执行成功"
            "$exitPart · 测机报告已就绪"
        }
        SshRunStatus.FAILED -> {
            errorDetail?.trim()?.takeIf { it.isNotEmpty() }
                ?: record.errorMessage?.trim()?.takeIf { it.isNotEmpty() }
                ?: record.exitCode?.let { "异常退出（退出码 $it）" }
                ?: "执行失败"
        }
        SshRunStatus.CANCELLED -> "已手动停止"
        SshRunStatus.RUNNING -> "正在运行"
    }
    return ForwardableAlertEvent.SshBenchmarkCompleted(
        hostLabel = hostLabel,
        presetTitle = presetTitle,
        succeeded = succeeded,
        durationSeconds = durationSeconds,
        summaryText = summaryText,
        occurredAtEpochMillis = occurredAtEpochMillis,
    )
}

internal suspend fun forwardSshBenchmarkCompletedSafely(
    alertForwarder: AlertForwarder,
    record: SshExecutionRecord,
    errorDetail: String? = null,
    occurredAtEpochMillis: Long = System.currentTimeMillis(),
) {
    try {
        alertForwarder.forward(
            buildSshBenchmarkCompletedEvent(
                record = record,
                errorDetail = errorDetail,
                occurredAtEpochMillis = occurredAtEpochMillis,
            ),
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        // External forwarding failures must never disrupt SSH benchmark completion flow.
    }
}
