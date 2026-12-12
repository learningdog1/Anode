package com.nodeseek.app.ui.topic

import com.nodeseek.app.domain.model.FloorComment
import com.nodeseek.app.domain.model.TopicDetailPage

/**
 * Pure helpers that decide which floor the reader is "currently reading" in the topic detail
 * LazyColumn, and how many floors the topic has in total. Kept free of Compose types so the
 * logic can be unit tested.
 */

/** Minimal projection of a `LazyListItemInfo` (key, main-axis offset, main-axis size). */
internal data class ReadingListItem(
    val key: Any?,
    val offset: Int,
    val size: Int,
)

/**
 * Fraction of the viewport (from its top edge) used as the "reading line". The floor whose
 * content crosses this line (or is the first one entirely below it) is the one being read.
 */
internal const val READING_LINE_FRACTION = 0.25f

/**
 * Maps a topic-detail LazyColumn item key to the real floor number it renders, or `null` for
 * non-floor chrome (banners, section bars, load-more bars, footer).
 *
 * Keys: `article_header` / `floor_0` → 0 (楼主), replies → `floor_<floorNumber>_<commentId>`.
 */
internal fun floorNumberForListKey(key: Any?): Int? {
    val k = key as? String ?: return null
    return when {
        k == "article_header" || k == "floor_0" -> 0
        k.startsWith("floor_") -> k.removePrefix("floor_").substringBefore('_').toIntOrNull()
        else -> null
    }
}

/**
 * Picks the floor the user is reading from the visible items of the list.
 *
 * Rules:
 * - Only items that map to a real floor (see [floorNumberForListKey]) are considered; the
 *   reply's own floor number from the data is used, never the list index.
 * - The floor being read is the topmost floor item whose top edge is on screen, or that still
 *   covers the reading line (top + [READING_LINE_FRACTION] of the viewport). So a reply that has
 *   scrolled almost completely off the top no longer counts, a short reply that a jump placed at
 *   the very top does count, and a reply that only peeks in at the bottom of the screen does not
 *   (the old behaviour used the bottom-most visible item).
 * - When the list cannot scroll further down, the last fully visible floor wins, so reaching the
 *   end of the thread shows the last floor instead of getting stuck a few floors short.
 * - Works the same in reverse order because it is purely positional.
 *
 * @return the floor number, or `null` when no floor item is visible.
 */
internal fun computeReadingFloor(
    visibleItems: List<ReadingListItem>,
    viewportStart: Int,
    viewportEnd: Int,
    canScrollForward: Boolean,
): Int? {
    val floorItems = visibleItems
        .mapNotNull { item -> floorNumberForListKey(item.key)?.let { floor -> item to floor } }
        .filter { (item, _) -> item.offset + item.size > viewportStart && item.offset < viewportEnd }
        .sortedBy { (item, _) -> item.offset }
    if (floorItems.isEmpty()) return null

    if (!canScrollForward) {
        val lastFullyVisible = floorItems.lastOrNull { (item, _) ->
            item.offset >= viewportStart && item.offset + item.size <= viewportEnd
        }
        if (lastFullyVisible != null) return lastFullyVisible.second
    }

    val viewportSize = (viewportEnd - viewportStart).coerceAtLeast(0)
    val readingLine = viewportStart + (viewportSize * READING_LINE_FRACTION).toInt()
    val reading = floorItems.firstOrNull { (item, _) ->
        // Its beginning is on screen (e.g. right after a jump scrolled it to the top), or it
        // still covers the reading line.
        item.offset >= viewportStart || item.offset + item.size > readingLine
    } ?: floorItems.last()
    return reading.second
}

/**
 * Total floor count shown next to the current floor (e.g. `37/52`).
 *
 * When the real last page is loaded, its highest reply floor is exact and wins. Otherwise
 * falls back to the per-page estimate ([TopicDetailPage.estimatedTotalFloors]) but never below
 * the highest floor actually seen. Previously the maximum over all cached page estimates was
 * used, so a stale `totalPages * 10` guess from page 1 could override the exact last-page value.
 */
internal fun resolveTotalFloors(pages: Collection<TopicDetailPage>, totalPages: Int): Int {
    if (pages.isEmpty()) return 0
    val maxSeenFloor = pages.maxOf { page -> page.replies.maxOfOrNull { it.floorNumber } ?: 0 }
    val lastPageFloor = pages
        .filter { it.currentPage >= totalPages && it.replies.isNotEmpty() }
        .maxOfOrNull { page -> page.replies.maxOf { it.floorNumber } }
    if (lastPageFloor != null) return maxOf(lastPageFloor, maxSeenFloor)
    val estimate = pages.maxOf { it.estimatedTotalFloors }
    return maxOf(estimate, maxSeenFloor)
}

/**
 * Resolves the nearest existing reply floor when [targetFloor] is absent from [replies]
 * (for example, a deleted floor or an overestimated "jump to last floor" on a partial tail page).
 *
 * - Exact match wins.
 * - Otherwise picks the smallest existing reply floor greater than [targetFloor].
 * - If [targetFloor] exceeds all replies in [replies], snaps to the highest reply floor.
 * - Returns `null` when [replies] is empty or [targetFloor] <= 0.
 */
internal fun resolveNearestReplyFloor(
    replies: List<FloorComment>,
    targetFloor: Int,
): Int? {
    if (replies.isEmpty() || targetFloor <= 0) return null
    var minAbove: Int? = null
    var maxFloor = Int.MIN_VALUE
    for (reply in replies) {
        val f = reply.floorNumber
        if (f == targetFloor) return f
        if (f > targetFloor && (minAbove == null || f < minAbove)) {
            minAbove = f
        }
        if (f > maxFloor) {
            maxFloor = f
        }
    }
    return minAbove ?: maxFloor.takeIf { it != Int.MIN_VALUE }
}

/**
 * Resolves the index inside [displayedReplies] (ascending or reverse-ordered) to scroll to
 * when jumping to [targetFloor], falling back to the nearest surviving floor instead of the top
 * of the topic when the exact floor was deleted or overestimated.
 */
internal fun resolveReplyScrollIndex(
    displayedReplies: List<FloorComment>,
    targetFloor: Int,
): Int {
    if (displayedReplies.isEmpty() || targetFloor <= 0) return -1
    val exactIndex = displayedReplies.indexOfFirst { it.floorNumber == targetFloor }
    if (exactIndex >= 0) return exactIndex
    val nearestFloor = resolveNearestReplyFloor(displayedReplies, targetFloor) ?: return -1
    return displayedReplies.indexOfFirst { it.floorNumber == nearestFloor }
}

/**
 * Formats the floating return-to-origin capsule label shown after an in-thread reference jump.
 */
internal fun formatJumpReturnFloorLabel(originFloor: Int): String =
    if (originFloor <= 0) "返回主楼" else "返回 #$originFloor 楼"

/**
 * Decides whether the opening post (`floor_0`) should render expanded or stay collapsed as a
 * compact bar.
 *
 * In normal ascending order, page 1 expands the OP as usual. In multi-page reverse order,
 * keeping the OP collapsed until explicitly expanded prevents a sudden layout shift above the
 * viewport when scrolling down continuously loads page 1 (`loadedStartPage` reaches 1).
 */
internal fun shouldExpandOpeningFloor(
    loadedStartPage: Int,
    totalPages: Int,
    reverseOrder: Boolean,
    isOpExpandedOnSubPage: Boolean,
): Boolean {
    if (isOpExpandedOnSubPage) return true
    if (loadedStartPage > 1) return false
    return !(reverseOrder && totalPages > 1)
}
