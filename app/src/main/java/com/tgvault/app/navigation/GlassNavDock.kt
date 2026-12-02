package com.tgvault.app.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tgvault.app.core.designsystem.Spacing

/**
 * Bottom dock "liquid glass" (TeleVault redesign): viên thuốc nổi bo tròn full,
 * nền surfaceContainer trong suốt ~85% + viền sáng mảnh (xấp xỉ backdrop-blur của bản web).
 * Tab đang chọn: pill primary mờ quanh icon + nhãn.
 */
@Composable
fun GlassNavDock(
    currentRoute: String?,
    onSelect: (TopLevelDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = Spacing.x4, vertical = Spacing.x2),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = GLASS_ALPHA),
            border =
                BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = GLASS_BORDER_ALPHA),
                ),
            shadowElevation = 12.dp,
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = Spacing.x2, vertical = Spacing.x1),
            ) {
                TopLevelDestination.entries.forEach { dest ->
                    DockItem(
                        destination = dest,
                        selected = currentRoute == dest.route,
                        onClick = { onSelect(dest) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DockItem(
    destination: TopLevelDestination,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            modifier
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .then(
                    if (selected) {
                        Modifier.background(
                            MaterialTheme.colorScheme.primary.copy(alpha = ACTIVE_PILL_ALPHA),
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Spacing.x2, vertical = Spacing.x2),
    ) {
        Icon(
            imageVector = destination.icon,
            contentDescription = stringResource(destination.labelRes),
            tint =
                if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
        Text(
            stringResource(destination.labelRes),
            style = MaterialTheme.typography.labelSmall,
            color =
                if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            maxLines = 1,
        )
    }
}

private const val GLASS_ALPHA = 0.85f
private const val GLASS_BORDER_ALPHA = 0.35f
private const val ACTIVE_PILL_ALPHA = 0.20f
