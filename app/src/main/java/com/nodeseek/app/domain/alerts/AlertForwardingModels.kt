package com.nodeseek.app.domain.alerts

import androidx.compose.runtime.Immutable
import com.nodeseek.app.domain.model.TopicDetailPage
import kotlinx.serialization.Serializable

@Serializable
enum class TelegramNotificationGroup(
    val displayName: String,
    val subtitle: String,
) {
    COMMUNITY("社区消息与互动", "帖子回复、@提及与站内私信"),
    RADAR("脉搏雷达与追更", "关键词/正则监控命中与关注帖新回复"),
    FLEET("主机监控与资产到期", "探针离线/恢复、流量超标、VPS 续费与域名证书"),
    DEALS_AND_TOOLS("抢购、情报与工具", "补货有货、海外促销、社区活动、邮箱验证码与测机"),
}

@Serializable
enum class TelegramNotificationType(
    val displayName: String,
    val description: String,
    val group: TelegramNotificationGroup,
    val defaultSelected: Boolean = true,
    val sensitiveHint: String? = null,
) {
    FORUM_REPLY(
        displayName = "帖子回复",
        description = "有人回复了你的主题或楼层",
        group = TelegramNotificationGroup.COMMUNITY,
    ),
    FORUM_MENTION(
        displayName = "@提及通知",
        description = "有人在帖子或回复中 @ 了你",
        group = TelegramNotificationGroup.COMMUNITY,
    ),
    DIRECT_MESSAGE(
        displayName = "社区私信",
        description = "收到新的站内私信消息",
        group = TelegramNotificationGroup.COMMUNITY,
    ),
    RADAR_KEYWORD_HIT(
        displayName = "关键词雷达命中",
        description = "新发布主题命中本地关键词或正则规则",
        group = TelegramNotificationGroup.RADAR,
    ),
    RADAR_TRACKED_REPLY(
        displayName = "关注帖新回复",
        description = "已开启追更的帖子收到新楼层回复",
        group = TelegramNotificationGroup.RADAR,
    ),
    PROBE_OFFLINE(
        displayName = "探针掉线告警",
        description = "哪吒 / Komari 节点离线时推送告警",
        group = TelegramNotificationGroup.FLEET,
    ),
    PROBE_RECOVERED(
        displayName = "探针恢复在线",
        description = "离线节点重新恢复心跳连接",
        group = TelegramNotificationGroup.FLEET,
    ),
    TRAFFIC_THRESHOLD(
        displayName = "服务器流量预警",
        description = "周期流量达到阈值与预计耗尽提醒",
        group = TelegramNotificationGroup.FLEET,
    ),
    ASSET_RENEWAL(
        displayName = "续费与证书临期",
        description = "VPS 续费账本、域名 RDAP 与 TLS 证书到期提醒",
        group = TelegramNotificationGroup.FLEET,
    ),
    RESTOCK_AVAILABLE(
        displayName = "VPS 补货有货",
        description = "补货监控商品从缺货变为有货可下单",
        group = TelegramNotificationGroup.DEALS_AND_TOOLS,
    ),
    OVERSEAS_PROMO(
        displayName = "海外情报新促销",
        description = "LowEndTalk 监测到新的海外主机促销",
        group = TelegramNotificationGroup.DEALS_AND_TOOLS,
    ),
    COMMUNITY_ACTIVITY(
        displayName = "社区新活动提醒",
        description = "发现新的社区抽奖、福利与专题活动",
        group = TelegramNotificationGroup.DEALS_AND_TOOLS,
    ),
    SEEK_MAIL_OTP(
        displayName = "Seek 邮箱验证码",
        description = "后台验证码守望捕获到新的邮件 OTP 验证码",
        group = TelegramNotificationGroup.DEALS_AND_TOOLS,
        defaultSelected = false,
        sensitiveHint = "包含登录/安全验证码，建议仅在本人私聊开启",
    ),
    SSH_BENCHMARK_COMPLETED(
        displayName = "SSH 测机完成",
        description = "后台一键测机脚本运行完成或失败通知",
        group = TelegramNotificationGroup.DEALS_AND_TOOLS,
    ),
    ;

    fun sampleEvent(nowMillis: Long = System.currentTimeMillis()): ForwardableAlertEvent = when (this) {
        FORUM_REPLY -> ForwardableAlertEvent.ForumReply(
            notificationId = 1001L,
            senderName = "NodeSeeker",
            topicId = 88888L,
            topicTitle = "Anode Telegram 通知测试主题",
            floorNumber = 12,
            excerpt = "这是一条来自 Anode 的帖子回复示例通知。",
            occurredAtEpochMillis = nowMillis,
        )

        FORUM_MENTION -> ForwardableAlertEvent.ForumMention(
            notificationId = 1002L,
            senderName = "NodeSeeker",
            topicId = 88888L,
            topicTitle = "Anode Telegram 通知测试主题",
            floorNumber = 15,
            excerpt = "@你 看看这个测试配置是否正常生效。",
            occurredAtEpochMillis = nowMillis,
        )

        DIRECT_MESSAGE -> ForwardableAlertEvent.DirectMessageReceived(
            peerUid = 10086L,
            peerName = "NodeSeeker",
            messageId = 2001L,
            previewText = "你好，这是一条来自 Anode 的私信示例通知。",
            occurredAtEpochMillis = nowMillis,
        )

        RADAR_KEYWORD_HIT -> ForwardableAlertEvent.RadarKeywordHit(
            topicId = 90001L,
            topicTitle = "[出] DMIT LAX.Pro.Tiny 演示贴",
            matchedKeyword = "DMIT",
            authorName = "DemoSeller",
            categoryName = "交易",
            summarySnippet = "关键词雷达命中示例摘要。",
            occurredAtEpochMillis = nowMillis,
        )

        RADAR_TRACKED_REPLY -> ForwardableAlertEvent.RadarTrackedReply(
            topicId = 90001L,
            topicTitle = "[出] DMIT LAX.Pro.Tiny 演示贴",
            targetFloor = 18,
            newReplyCount = 2,
            actorName = "DemoBuyer",
            categoryName = "交易",
            summarySnippet = "已私信，请查收。",
            occurredAtEpochMillis = nowMillis,
        )

        PROBE_OFFLINE -> ForwardableAlertEvent.ProbeOffline(
            panelName = "Anode 示例探针",
            serverName = "Demo-VPS",
            probeKey = "demo-panel:1",
            flagEmoji = "🇺🇸",
            occurredAtEpochMillis = nowMillis,
        )

        PROBE_RECOVERED -> ForwardableAlertEvent.ProbeRecovered(
            panelName = "Anode 示例探针",
            serverName = "Demo-VPS",
            probeKey = "demo-panel:1",
            flagEmoji = "🚀",
            occurredAtEpochMillis = nowMillis,
        )

        TRAFFIC_THRESHOLD -> ForwardableAlertEvent.TrafficThreshold(
            panelName = "Anode 示例探针",
            serverName = "Demo-VPS",
            probeKey = "demo-panel:1",
            flagEmoji = "🇯🇵",
            usedBytes = 850L * 1024L * 1024L * 1024L,
            limitBytes = 1000L * 1024L * 1024L * 1024L,
            usageRatio = 0.85,
            nextResetDateIso = "2026-12-01",
            exhaustionForecastText = "约 3 天后耗尽",
            occurredAtEpochMillis = nowMillis,
        )

        ASSET_RENEWAL -> ForwardableAlertEvent.AssetRenewalReminder(
            assetId = "demo-asset-1",
            assetName = "Demo LAX Pro",
            assetKindLabel = "VPS",
            providerName = "DMIT",
            expiryDateIso = "2026-12-31",
            daysRemaining = 7L,
            renewalAmountText = "$36.90",
            renewalCnyText = "≈ ¥268",
            occurredAtEpochMillis = nowMillis,
        )

        RESTOCK_AVAILABLE -> ForwardableAlertEvent.RestockAvailable(
            watchId = "demo-watch-1",
            watchTitle = "Demo VPS 2C2G 特惠款",
            resolvedOrderUrl = "https://www.nodeseek.com",
            priceHint = "$19.90/yr",
            panelTypeLabel = "WHMCS",
            evidenceSummary = "检测到可下单按钮",
            occurredAtEpochMillis = nowMillis,
        )

        OVERSEAS_PROMO -> ForwardableAlertEvent.OverseasPromoAvailable(
            offerId = "demo-offer-1",
            title = "Demo 2vCPU / 2GB RAM NVMe KVM - $18/year",
            providerName = "DemoHost",
            priceSummary = "$18/yr",
            specsSummary = "2C / 2G / 40G NVMe · LA",
            sourceUrl = "https://lowendtalk.com",
            occurredAtEpochMillis = nowMillis,
        )

        COMMUNITY_ACTIVITY -> ForwardableAlertEvent.CommunityActivityPublished(
            activityId = "demo-activity-1",
            title = "NodeSeek 社区示例抽奖福利活动",
            categoryLabel = "抽奖福利",
            authorName = "NodeSeek",
            statusLabel = "进行中",
            topicUrl = "https://www.nodeseek.com",
            occurredAtEpochMillis = nowMillis,
        )

        SEEK_MAIL_OTP -> ForwardableAlertEvent.SeekMailOtpFound(
            code = "482916",
            sender = "no-reply@example.com",
            recipientAlias = "demo@seek.li",
            subject = "Anode 示例验证码邮件",
            occurredAtEpochMillis = nowMillis,
        )

        SSH_BENCHMARK_COMPLETED -> ForwardableAlertEvent.SshBenchmarkCompleted(
            hostLabel = "Demo-VPS (JP)",
            presetTitle = "综合网络与磁盘测机",
            succeeded = true,
            durationSeconds = 42L,
            summaryText = "回程三网直连，4K 随机读写正常。",
            occurredAtEpochMillis = nowMillis,
        )
    }

    companion object {
        val DEFAULT_ENABLED: Set<TelegramNotificationType> =
            entries.filter { it.defaultSelected }.toSet()

        val CORE_RECOMMENDED: Set<TelegramNotificationType> = setOf(
            FORUM_REPLY,
            FORUM_MENTION,
            DIRECT_MESSAGE,
            RADAR_KEYWORD_HIT,
            PROBE_OFFLINE,
            TRAFFIC_THRESHOLD,
            ASSET_RENEWAL,
            RESTOCK_AVAILABLE,
        )
    }
}

@Serializable
enum class AlertEventCategory(val displayName: String) {
    PROBE_OFFLINE("探针掉线"),
    PROBE_RECOVERED("恢复在线"),
    TRAFFIC_THRESHOLD("流量预警"),
    RESTOCK_AVAILABLE("补货有货"),
    RADAR_HIT("脉搏雷达命中"),
    FORUM_INTERACTION("社区回复与@提及"),
    DIRECT_MESSAGE("社区私信"),
    ASSET_RENEWAL("续费与证书到期"),
    OVERSEAS_PROMO("海外情报促销"),
    COMMUNITY_ACTIVITY("社区新活动"),
    SEEK_MAIL_OTP("邮箱验证码"),
    SSH_BENCHMARK("SSH 测机完成"),
    ;

    companion object {
        val DEFAULT_ENABLED: Set<AlertEventCategory> =
            entries.filter { it != SEEK_MAIL_OTP }.toSet()
    }
}

sealed interface ForwardableAlertEvent {
    val category: AlertEventCategory
    val telegramType: TelegramNotificationType
    val occurredAtEpochMillis: Long

    data class ProbeOffline(
        val panelName: String,
        val serverName: String,
        val probeKey: String,
        val flagEmoji: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.PROBE_OFFLINE
        override val telegramType: TelegramNotificationType = TelegramNotificationType.PROBE_OFFLINE
    }

    data class ProbeRecovered(
        val panelName: String,
        val serverName: String,
        val probeKey: String,
        val flagEmoji: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.PROBE_RECOVERED
        override val telegramType: TelegramNotificationType = TelegramNotificationType.PROBE_RECOVERED
    }

    data class TrafficThreshold(
        val panelName: String,
        val serverName: String,
        val probeKey: String,
        val flagEmoji: String = "",
        val usedBytes: Long,
        val limitBytes: Long,
        val usageRatio: Double,
        val nextResetDateIso: String = "",
        val exhaustionForecastText: String? = null,
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.TRAFFIC_THRESHOLD
        override val telegramType: TelegramNotificationType = TelegramNotificationType.TRAFFIC_THRESHOLD
    }

    data class RestockAvailable(
        val watchId: String,
        val watchTitle: String,
        val resolvedOrderUrl: String,
        val priceHint: String = "",
        val panelTypeLabel: String = "",
        val evidenceSummary: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.RESTOCK_AVAILABLE
        override val telegramType: TelegramNotificationType = TelegramNotificationType.RESTOCK_AVAILABLE
    }

    data class RadarKeywordHit(
        val topicId: Long,
        val topicTitle: String,
        val matchedKeyword: String,
        val authorName: String,
        val categoryName: String = "",
        val summarySnippet: String = "",
        val topicUrl: String = "https://www.nodeseek.com/post-$topicId-1",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.RADAR_HIT
        override val telegramType: TelegramNotificationType = TelegramNotificationType.RADAR_KEYWORD_HIT
    }

    data class RadarTrackedReply(
        val topicId: Long,
        val topicTitle: String,
        val targetFloor: Int,
        val newReplyCount: Int,
        val actorName: String,
        val categoryName: String = "",
        val summarySnippet: String = "",
        val topicUrl: String = if (targetFloor > 0) {
            "https://www.nodeseek.com/post-$topicId-${TopicDetailPage.pageForFloor(targetFloor)}#$targetFloor"
        } else {
            "https://www.nodeseek.com/post-$topicId-1"
        },
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.RADAR_HIT
        override val telegramType: TelegramNotificationType = TelegramNotificationType.RADAR_TRACKED_REPLY
    }

    data class ForumReply(
        val notificationId: Long,
        val senderName: String,
        val topicId: Long,
        val topicTitle: String,
        val floorNumber: Int = 0,
        val excerpt: String = "",
        val topicUrl: String = if (floorNumber > 0) {
            "https://www.nodeseek.com/post-$topicId-${TopicDetailPage.pageForFloor(floorNumber)}#$floorNumber"
        } else {
            "https://www.nodeseek.com/post-$topicId-1"
        },
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.FORUM_INTERACTION
        override val telegramType: TelegramNotificationType = TelegramNotificationType.FORUM_REPLY
    }

    data class ForumMention(
        val notificationId: Long,
        val senderName: String,
        val topicId: Long,
        val topicTitle: String,
        val floorNumber: Int = 0,
        val excerpt: String = "",
        val topicUrl: String = if (floorNumber > 0) {
            "https://www.nodeseek.com/post-$topicId-${TopicDetailPage.pageForFloor(floorNumber)}#$floorNumber"
        } else {
            "https://www.nodeseek.com/post-$topicId-1"
        },
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.FORUM_INTERACTION
        override val telegramType: TelegramNotificationType = TelegramNotificationType.FORUM_MENTION
    }

    data class DirectMessageReceived(
        val peerUid: Long,
        val peerName: String,
        val messageId: Long = 0L,
        val previewText: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.DIRECT_MESSAGE
        override val telegramType: TelegramNotificationType = TelegramNotificationType.DIRECT_MESSAGE
    }

    data class AssetRenewalReminder(
        val assetId: String,
        val assetName: String,
        val assetKindLabel: String = "VPS",
        val providerName: String = "",
        val expiryDateIso: String,
        val daysRemaining: Long,
        val renewalAmountText: String = "",
        val renewalCnyText: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.ASSET_RENEWAL
        override val telegramType: TelegramNotificationType = TelegramNotificationType.ASSET_RENEWAL
    }

    data class OverseasPromoAvailable(
        val offerId: String,
        val title: String,
        val providerName: String = "",
        val priceSummary: String = "",
        val specsSummary: String = "",
        val sourceUrl: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.OVERSEAS_PROMO
        override val telegramType: TelegramNotificationType = TelegramNotificationType.OVERSEAS_PROMO
    }

    data class CommunityActivityPublished(
        val activityId: String,
        val title: String,
        val categoryLabel: String = "",
        val authorName: String = "",
        val statusLabel: String = "",
        val topicUrl: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.COMMUNITY_ACTIVITY
        override val telegramType: TelegramNotificationType = TelegramNotificationType.COMMUNITY_ACTIVITY
    }

    data class SeekMailOtpFound(
        val code: String,
        val sender: String = "",
        val recipientAlias: String = "",
        val subject: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.SEEK_MAIL_OTP
        override val telegramType: TelegramNotificationType = TelegramNotificationType.SEEK_MAIL_OTP
    }

    data class SshBenchmarkCompleted(
        val hostLabel: String,
        val presetTitle: String,
        val succeeded: Boolean,
        val durationSeconds: Long = 0L,
        val summaryText: String = "",
        override val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    ) : ForwardableAlertEvent {
        override val category: AlertEventCategory = AlertEventCategory.SSH_BENCHMARK
        override val telegramType: TelegramNotificationType = TelegramNotificationType.SSH_BENCHMARK_COMPLETED
    }
}

@Immutable
@Serializable
data class TelegramForwardConfig(
    val enabled: Boolean = false,
    val botToken: String = "",
    val chatId: String = "",
    val disableNotification: Boolean = false,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val messageThreadId: Long? = null,
    val botUsername: String = "",
    val chatTitle: String = "",
    val useCustomNotificationTypes: Boolean = false,
    val selectedNotificationTypes: Set<TelegramNotificationType> = TelegramNotificationType.DEFAULT_ENABLED,
) {
    fun acceptsEvent(
        event: ForwardableAlertEvent,
        globalEnabledEvents: Set<AlertEventCategory>,
    ): Boolean {
        if (!enabled) return false
        return if (useCustomNotificationTypes) {
            event.telegramType in selectedNotificationTypes
        } else {
            event.category in globalEnabledEvents
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://api.telegram.org"
    }
}

@Immutable
data class TelegramBotProfile(
    val botId: Long,
    val username: String,
    val displayName: String,
)

@Immutable
data class TelegramDetectedChat(
    val chatId: String,
    val title: String,
    val chatType: String,
    val username: String = "",
    val messageThreadId: Long? = null,
    val lastMessagePreview: String = "",
)

@Immutable
@Serializable
data class BarkForwardConfig(
    val enabled: Boolean = false,
    val serverUrl: String = DEFAULT_BARK_SERVER_URL,
    val deviceKey: String = "",
    val sound: String = "",
    val group: String = "Anode",
    val isArchive: Boolean = true,
) {
    companion object {
        const val DEFAULT_BARK_SERVER_URL = "https://api.day.app"
    }
}

@Immutable
@Serializable
data class WebhookForwardConfig(
    val enabled: Boolean = false,
    val url: String = "",
    val secretHeaderName: String = DEFAULT_SECRET_HEADER,
    val secretValue: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_SECRET_HEADER = "X-Anode-Secret"
    }
}

@Immutable
@Serializable
data class AlertForwardingConfig(
    val enabled: Boolean = false,
    val enabledEvents: Set<AlertEventCategory> = AlertEventCategory.DEFAULT_ENABLED,
    val telegram: TelegramForwardConfig = TelegramForwardConfig(),
    val bark: BarkForwardConfig = BarkForwardConfig(),
    val webhook: WebhookForwardConfig = WebhookForwardConfig(),
)

@Immutable
data class ChannelDeliveryResult(
    val channelName: String,
    val success: Boolean,
    val httpStatus: Int? = null,
    val errorMessage: String? = null,
)

@Serializable
enum class AlertForwardingChannel(val displayName: String) {
    TELEGRAM("Telegram Bot"),
    BARK("Bark"),
    WEBHOOK("Webhook"),
    ;

    companion object {
        fun fromChannelName(name: String): AlertForwardingChannel? = when (name.trim()) {
            "Telegram Bot", "Telegram", "TELEGRAM" -> TELEGRAM
            "Bark", "BARK" -> BARK
            "Webhook", "WEBHOOK" -> WEBHOOK
            else -> null
        }
    }
}

/**
 * Lightweight persisted delivery diagnostic snapshot for a single external alert channel.
 *
 * [lastErrorSummary] is strictly sanitized (zero Bot Tokens, Bark keys, or Webhook secrets)
 * and length-bounded before persistence and UI display.
 */
@Immutable
@Serializable
data class ChannelDeliveryDiagnostic(
    val lastSuccessAtEpochMillis: Long = 0L,
    val lastFailureAtEpochMillis: Long = 0L,
    val lastErrorSummary: String? = null,
    val lastEventTitleOrType: String = "",
) {
    val hasAnyRecord: Boolean
        get() = lastSuccessAtEpochMillis > 0L || lastFailureAtEpochMillis > 0L

    /**
     * `true` when the latest delivery attempt failed (`lastFailureAt > lastSuccessAt`,
     * or same-millisecond failure carrying a non-blank sanitized error summary).
     */
    val hasActiveFailure: Boolean
        get() = lastFailureAtEpochMillis > lastSuccessAtEpochMillis ||
            (
                lastFailureAtEpochMillis > 0L &&
                    lastFailureAtEpochMillis == lastSuccessAtEpochMillis &&
                    !lastErrorSummary.isNullOrBlank()
                )

    fun clearedFailure(): ChannelDeliveryDiagnostic =
        if (lastSuccessAtEpochMillis > 0L) {
            copy(
                lastFailureAtEpochMillis = 0L,
                lastErrorSummary = null,
            )
        } else {
            ChannelDeliveryDiagnostic()
        }
}

/**
 * Aggregated persisted delivery diagnostics across all external forwarding channels.
 */
@Immutable
@Serializable
data class AlertForwardingDiagnostics(
    val telegram: ChannelDeliveryDiagnostic = ChannelDeliveryDiagnostic(),
    val bark: ChannelDeliveryDiagnostic = ChannelDeliveryDiagnostic(),
    val webhook: ChannelDeliveryDiagnostic = ChannelDeliveryDiagnostic(),
) {
    fun forChannel(channel: AlertForwardingChannel): ChannelDeliveryDiagnostic = when (channel) {
        AlertForwardingChannel.TELEGRAM -> telegram
        AlertForwardingChannel.BARK -> bark
        AlertForwardingChannel.WEBHOOK -> webhook
    }

    fun withChannel(
        channel: AlertForwardingChannel,
        diagnostic: ChannelDeliveryDiagnostic,
    ): AlertForwardingDiagnostics = when (channel) {
        AlertForwardingChannel.TELEGRAM -> copy(telegram = diagnostic)
        AlertForwardingChannel.BARK -> copy(bark = diagnostic)
        AlertForwardingChannel.WEBHOOK -> copy(webhook = diagnostic)
    }

    val hasAnyRecord: Boolean
        get() = telegram.hasAnyRecord || bark.hasAnyRecord || webhook.hasAnyRecord

    val hasAnyActiveFailure: Boolean
        get() = telegram.hasActiveFailure || bark.hasActiveFailure || webhook.hasActiveFailure

    val latestSuccessAtEpochMillis: Long
        get() = maxOf(
            telegram.lastSuccessAtEpochMillis,
            bark.lastSuccessAtEpochMillis,
            webhook.lastSuccessAtEpochMillis,
        )

    val latestFailureAtEpochMillis: Long
        get() = maxOf(
            telegram.lastFailureAtEpochMillis,
            bark.lastFailureAtEpochMillis,
            webhook.lastFailureAtEpochMillis,
        )
}
