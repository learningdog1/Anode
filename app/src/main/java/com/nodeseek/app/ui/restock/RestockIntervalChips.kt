@file:OptIn(ExperimentalLayoutApi::class)

package com.nodeseek.app.ui.restock

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nodeseek.app.ui.theme.withTabularNumbers

/**
 * Polling interval options (in seconds) available when VPS cloud-hosted monitoring is active.
 * Unlocks 30-second high-frequency monitoring (`30s..60m`).
 */
val CLOUD_POLL_INTERVAL_SECONDS_OPTIONS: List<Int> = listOf(
    30,
    60,
    120,
    300,
    600,
    900,
    1800,
    3600,
)

/**
 * Polling interval options (in seconds) available in local-only phone polling mode (`1m..60m`).
 */
val LOCAL_POLL_INTERVAL_SECONDS_OPTIONS: List<Int> = listOf(
    60,
    120,
    300,
    600,
    900,
    1800,
    3600,
)

/**
 * Formats a restock polling interval in seconds into a compact badge string.
 *
 * Examples:
 * - `30` -> `"30s"`
 * - `60` -> `"1m"`
 * - `90` -> `"1m30s"`
 * - `120` -> `"2m"`
 * - `3600` -> `"60m"`
 *
 * Non-positive values are coerced to `1` second.
 */
fun formatRestockIntervalCompact(seconds: Int): String {
    val safeSeconds = seconds.coerceAtLeast(1)
    if (safeSeconds < 60) {
        return "${safeSeconds}s"
    }
    val minutes = safeSeconds / 60
    val remainderSeconds = safeSeconds % 60
    return if (remainderSeconds == 0) {
        "${minutes}m"
    } else {
        "${minutes}m${remainderSeconds}s"
    }
}

/**
 * Formats a restock polling interval in seconds into a readable Chinese cadence phrase.
 *
 * Examples:
 * - `30` -> `"每 30 秒"`
 * - `60` -> `"每 1 分钟"`
 * - `90` -> `"每 1 分 30 秒"`
 * - `120` -> `"每 2 分钟"`
 * - `3600` -> `"每 60 分钟"`
 *
 * Non-positive values are coerced to `1` second.
 */
fun formatRestockIntervalChinese(seconds: Int): String {
    val safeSeconds = seconds.coerceAtLeast(1)
    if (safeSeconds < 60) {
        return "每 $safeSeconds 秒"
    }
    val minutes = safeSeconds / 60
    val remainderSeconds = safeSeconds % 60
    return if (remainderSeconds == 0) {
        "每 $minutes 分钟"
    } else {
        "每 $minutes 分 $remainderSeconds 秒"
    }
}

/**
 * Returns the selectable polling interval options (in seconds) for the active execution mode.
 */
fun availableIntervalOptionsSeconds(isCloudHosted: Boolean): List<Int> =
    if (isCloudHosted) {
        CLOUD_POLL_INTERVAL_SECONDS_OPTIONS
    } else {
        LOCAL_POLL_INTERVAL_SECONDS_OPTIONS
    }

/**
 * Expressive Material 3 chip grid for choosing a restock polling interval in seconds.
 *
 * Unlocks the `30s` high-frequency chip when [isCloudHosted] is `true`; otherwise displays
 * `1m..60m` alongside a subtle hint explaining how VPS cloud hosting unlocks 30-second polling.
 */
@Composable
fun RestockIntervalSecondsSelector(
    selectedSeconds: Int,
    isCloudHosted: Boolean,
    onSelectSeconds: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = remember(isCloudHosted) {
        availableIntervalOptionsSeconds(isCloudHosted)
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { seconds ->
                val isSelected = selectedSeconds == seconds
                val isSubMinute = seconds < 60
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelectSeconds(seconds) },
                    leadingIcon = if (isSubMinute) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    } else {
                        null
                    },
                    label = {
                        Text(
                            text = formatRestockIntervalCompact(seconds),
                            style = MaterialTheme.typography.labelLarge.withTabularNumbers(),
                            maxLines = 1,
                            softWrap = false,
                        )
                    },
                )
            }
        }

        if (selectedSeconds !in options) {
            Text(
                text = "当前间隔：${formatRestockIntervalChinese(selectedSeconds)}（点选上方预设可快速切换）",
                style = MaterialTheme.typography.bodySmall.withTabularNumbers(),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (!isCloudHosted) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CloudQueue,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "开启 VPS 云端托管可解锁 30s 秒级高频蹲守",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
