package com.nodeseek.app.ui.components

import com.nodeseek.app.domain.model.NotificationKind
import com.nodeseek.app.domain.radar.InAppMessageKind
import com.nodeseek.app.domain.radar.InAppMessagePopup
import com.nodeseek.app.domain.radar.InboxTargetResolver
import com.nodeseek.app.domain.radar.NotificationTapTarget
import com.nodeseek.app.notifications.PulseNotificationDispatcher
import com.nodeseek.app.ui.adaptive.DualPaneDestinationKind
import com.nodeseek.app.ui.adaptive.isDualPaneListHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InAppMessagePopupOverlayPolicyTest {

    private fun samplePopup(
        key: String,
        kind: InAppMessageKind = InAppMessageKind.REPLY,
        peerUid: Long = 0L,
        topicId: Long = 100L,
        floor: Int = 5,
    ): InAppMessagePopup = InAppMessagePopup(
        dedupKey = key,
        kind = kind,
        itemId = key.hashCode().toLong().and(0x7FFF_FFFFL).coerceAtLeast(1L),
        senderUid = peerUid.takeIf { it > 0L } ?: 201L,
        senderName = "Sender-$key",
        title = "Title-$key",
        previewText = "Preview-$key",
        topicId = topicId,
        targetFloor = floor,
        targetPage = 1,
        peerUid = peerUid,
        peerName = if (peerUid > 0L) "Peer-$peerUid" else "",
    )

    @Test
    fun `resolveInAppPopupOverlayPaused defers on modal window focus loss while staying test-safe before initial focus`() {
        // Before host window has ever received focus (e.g. headless Compose test / Preview), do not lock paused
        assertFalse(
            resolveInAppPopupOverlayPaused(
                explicitPaused = false,
                hasObservedHostWindowFocus = false,
                isHostWindowFocused = false,
            ),
        )

        // Explicit modal overlays (WebViewSessionSheet / LuckyDrawSheet / AppUpdateDialog) always pause immediately
        assertTrue(
            resolveInAppPopupOverlayPaused(
                explicitPaused = true,
                hasObservedHostWindowFocus = false,
                isHostWindowFocused = false,
            ),
        )
        assertTrue(
            resolveInAppPopupOverlayPaused(
                explicitPaused = true,
                hasObservedHostWindowFocus = true,
                isHostWindowFocused = true,
            ),
        )

        // Normal foreground screen with focused Activity window -> visible and active
        assertFalse(
            resolveInAppPopupOverlayPaused(
                explicitPaused = false,
                hasObservedHostWindowFocus = true,
                isHostWindowFocused = true,
            ),
        )

        // Any ModalBottomSheet / AlertDialog / Dialog / DropdownMenu opens -> host window loses focus -> paused!
        assertTrue(
            resolveInAppPopupOverlayPaused(
                explicitPaused = false,
                hasObservedHostWindowFocus = true,
                isHostWindowFocused = false,
            ),
        )
    }

    @Test
    fun `InAppMessagePopupState deduplicates, caps queue while preserving head, and scopes account clearing`() {
        val state = InAppMessagePopupState()

        val reply = samplePopup("reply:1", InAppMessageKind.REPLY)
        val mention = samplePopup("mention:2", InAppMessageKind.MENTION)
        val dmPeer8 = samplePopup("dm:8:1", InAppMessageKind.DIRECT_MESSAGE, peerUid = 8L, topicId = 0L, floor = 0)
        val ssh = samplePopup("ssh:1", InAppMessageKind.SSH_BENCHMARK_COMPLETED, topicId = 0L, floor = 0)
        val kw = samplePopup("kw:500", InAppMessageKind.RADAR_KEYWORD_HIT, topicId = 500L, floor = 0)
        val otp = samplePopup("otp:77", InAppMessageKind.SEEK_MAIL_OTP, topicId = 0L, floor = 0)
        val restock = samplePopup("restock:ev1", InAppMessageKind.RESTOCK_AVAILABLE, topicId = 0L, floor = 0)

        state.enqueue(reply)
        state.enqueue(reply) // duplicate ignored
        state.enqueue(mention)
        state.enqueue(dmPeer8)
        state.enqueue(ssh)
        state.enqueue(kw)
        state.enqueue(otp)
        state.enqueue(restock)

        assertEquals(reply, state.currentPopup)
        assertEquals(6, state.queuedCount)

        // Account switch removes ONLY account-scoped inbox popups, preserving local feature alerts
        state.removeWhere(::isAccountScopedInAppPopup)
        assertEquals(ssh, state.currentPopup)
        assertEquals(3, state.queuedCount)

        state.dismissCurrent()
        assertEquals(kw, state.currentPopup)
        state.dismissCurrent()
        assertEquals(otp, state.currentPopup)
        state.dismissCurrent()
        assertEquals(restock, state.currentPopup)
        state.dismissCurrent()
        assertNull(state.currentPopup)
    }

    @Test
    fun `InAppMessagePopupState preserves head when queue exceeds capacity`() {
        val state = InAppMessagePopupState()
        val first = samplePopup("p:0")
        state.enqueue(first)
        for (i in 1..15) {
            state.enqueue(samplePopup("p:$i"))
        }
        assertEquals(first, state.currentPopup)
        assertEquals(9, state.queuedCount)
    }

    @Test
    fun `new foreground feature popup kinds map to exact NotificationTapTarget and survive encode-decode roundtrip`() {
        val keywordPopup = InAppMessagePopup(
            dedupKey = "kw:9001",
            kind = InAppMessageKind.RADAR_KEYWORD_HIT,
            itemId = 9001L,
            senderUid = 0L,
            senderName = "SellerA",
            title = "[出] DMIT LAX",
            previewText = "命中「DMIT」",
            topicId = 9001L,
            targetFloor = 0,
            alertDedupKey = "kw:9001",
        )
        val kwTarget = InboxTargetResolver.toTapTarget(keywordPopup)
        assertEquals(
            NotificationTapTarget.OpenTopic(
                topicId = 9001L,
                initialFloor = 0,
                titleHint = "[出] DMIT LAX",
                alertDedupKey = "kw:9001",
                notificationKind = null,
                notificationId = 0L,
            ),
            kwTarget,
        )
        assertEquals(
            kwTarget,
            PulseNotificationDispatcher.decodeTapTarget(PulseNotificationDispatcher.encodeTapTarget(kwTarget!!)),
        )

        val trackedPopup = InAppMessagePopup(
            dedupKey = "reply:8001:14",
            kind = InAppMessageKind.RADAR_TRACKED_REPLY,
            itemId = 8001L,
            senderUid = 0L,
            senderName = "OPUser",
            title = "追更帖子标题",
            previewText = "新增 2 条回复",
            topicId = 8001L,
            targetFloor = 14,
            targetPage = 2,
            alertDedupKey = "reply:8001:14",
        )
        val trackedTarget = InboxTargetResolver.toTapTarget(trackedPopup)
        assertEquals(
            NotificationTapTarget.OpenTopic(
                topicId = 8001L,
                initialFloor = 14,
                titleHint = "追更帖子标题",
                alertDedupKey = "reply:8001:14",
                notificationKind = null,
                notificationId = 0L,
            ),
            trackedTarget,
        )

        val otpPopup = InAppMessagePopup(
            dedupKey = "otp:55:123456:1000",
            kind = InAppMessageKind.SEEK_MAIL_OTP,
            itemId = 55L,
            senderUid = 0L,
            senderName = "Cloudflare",
            title = "验证码 123456",
            previewText = "点击复制验证码 123456",
            otpCode = "123456",
            mailId = 55L,
        )
        val otpTarget = InboxTargetResolver.toTapTarget(otpPopup)
        assertEquals(
            NotificationTapTarget.OpenSeekMailOtp(mailId = 55L, otpCode = "123456"),
            otpTarget,
        )
        assertEquals(
            otpTarget,
            PulseNotificationDispatcher.decodeTapTarget(PulseNotificationDispatcher.encodeTapTarget(otpTarget!!)),
        )

        val restockPopup = InAppMessagePopup(
            dedupKey = "restock:ev-42",
            kind = InAppMessageKind.RESTOCK_AVAILABLE,
            itemId = 1000L,
            senderUid = 0L,
            senderName = "WHMCS",
            title = "BWH MegaBox Pro",
            previewText = "$49/yr · 有货",
            restockEventId = "ev-42",
        )
        val restockTarget = InboxTargetResolver.toTapTarget(restockPopup)
        assertEquals(
            NotificationTapTarget.OpenRestockMonitor(eventId = "ev-42"),
            restockTarget,
        )
        assertEquals(
            restockTarget,
            PulseNotificationDispatcher.decodeTapTarget(PulseNotificationDispatcher.encodeTapTarget(restockTarget!!)),
        )

        // Sanity check existing REPLY kind still attaches NotificationKind.REPLIES and itemId
        val replyPopup = samplePopup("interaction:50:3", InAppMessageKind.REPLY, topicId = 50L, floor = 3)
        val replyTarget = InboxTargetResolver.toTapTarget(replyPopup) as NotificationTapTarget.OpenTopic
        assertEquals(NotificationKind.REPLIES, replyTarget.notificationKind)
        assertEquals(replyPopup.itemId, replyTarget.notificationId)
        assertNull(replyTarget.alertDedupKey)
    }

    @Test
    fun `resolveVisibleActiveTopicId hides stale dual-pane topic when on feature tabs or pushed feature routes`() {
        // Explicit TopicDetailRoute always wins regardless of dual-pane state
        assertEquals(
            888L,
            resolveVisibleActiveTopicId(
                routeTopicId = 888L,
                isDualPane = true,
                isDualPaneListHostVisible = false,
                selectedPaneTopicId = 777L,
            ),
        )

        // Dual-pane list hosts (Explore feed, Inbox, Pulse Radar, Search) actually display the right detail pane
        assertEquals(
            777L,
            resolveVisibleActiveTopicId(
                routeTopicId = null,
                isDualPane = true,
                isDualPaneListHostVisible = DualPaneDestinationKind.EXPLORE_FEED.isDualPaneListHost(),
                selectedPaneTopicId = 777L,
            ),
        )
        assertEquals(
            777L,
            resolveVisibleActiveTopicId(
                routeTopicId = null,
                isDualPane = true,
                isDualPaneListHostVisible = DualPaneDestinationKind.INBOX.isDualPaneListHost(),
                selectedPaneTopicId = 777L,
            ),
        )

        // Switching to FeatureHub / PulseHub tab (EXPLORE_OTHER_TAB) or pushing MyServers/LiteSsh/SeekMail/Restock (OTHER)
        // hides the right detail pane -> must NOT suppress tracked-reply popups for stale selectedPaneTopicId!
        assertNull(
            resolveVisibleActiveTopicId(
                routeTopicId = null,
                isDualPane = true,
                isDualPaneListHostVisible = DualPaneDestinationKind.EXPLORE_OTHER_TAB.isDualPaneListHost(),
                selectedPaneTopicId = 777L,
            ),
        )
        assertNull(
            resolveVisibleActiveTopicId(
                routeTopicId = null,
                isDualPane = true,
                isDualPaneListHostVisible = DualPaneDestinationKind.OTHER.isDualPaneListHost(),
                selectedPaneTopicId = 777L,
            ),
        )

        // Compact phone layout ignores selectedPaneTopicId
        assertNull(
            resolveVisibleActiveTopicId(
                routeTopicId = null,
                isDualPane = false,
                isDualPaneListHostVisible = DualPaneDestinationKind.EXPLORE_FEED.isDualPaneListHost(),
                selectedPaneTopicId = 777L,
            ),
        )
    }
}
