package com.tgvault.app.feature.transfers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tgvault.app.R
import com.tgvault.app.core.designsystem.Spacing
import com.tgvault.app.core.designsystem.components.EmptyState
import com.tgvault.app.core.util.FileUtils
import com.tgvault.app.domain.model.TransferDirection
import com.tgvault.app.domain.model.TransferState

/**
 * Màn Truyền tải (SPEC §15.3 màn 4): hàng đợi với pause/resume/cancel/retry (FR-TR-2).
 * Redesign: LargeTopAppBar thu gọn khi cuộn; danh sách nhóm Đang chạy / Hoàn tất;
 * mỗi mục là card có icon hướng trong vòng tròn tonal + % tiến độ.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersScreen(viewModel: TransfersViewModel = hiltViewModel()) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.tab_transfers)) },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        if (items.isEmpty()) {
            Box(Modifier.padding(padding)) {
                EmptyState(
                    icon = Icons.Rounded.SwapVert,
                    title = stringResource(R.string.transfers_empty_title),
                    message = stringResource(R.string.transfers_empty_message),
                )
            }
        } else {
            val active = items.filter { it.transfer.state in ACTIVE_STATES }
            val done = items.filterNot { it.transfer.state in ACTIVE_STATES }
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                verticalArrangement = Arrangement.spacedBy(Spacing.x2),
            ) {
                if (active.isNotEmpty()) {
                    item { GroupHeader(stringResource(R.string.transfers_group_active)) }
                    items(active, key = { it.transfer.id }) { TransferRow(it, viewModel) }
                }
                if (done.isNotEmpty()) {
                    item { GroupHeader(stringResource(R.string.transfers_group_done)) }
                    items(done, key = { it.transfer.id }) { TransferRow(it, viewModel) }
                }
                item { Spacer(Modifier.height(Spacing.x2)) }
            }
        }
    }
}

private val ACTIVE_STATES =
    setOf(TransferState.QUEUED, TransferState.RUNNING, TransferState.PAUSED)

@Composable
private fun GroupHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = Spacing.x4, top = Spacing.x3, bottom = Spacing.x1),
    )
}

@Composable
private fun TransferRow(
    item: TransferUiItem,
    viewModel: TransfersViewModel,
) {
    val t = item.transfer
    val progress =
        if (t.bytesTotal > 0) {
            (t.bytesDone.toFloat() / t.bytesTotal).coerceIn(0f, 1f)
        } else {
            0f
        }
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.x4),
        shape = RoundedCornerShape(CARD_CORNER_DP.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(Spacing.x3),
        ) {
            DirectionBadge(t.direction)
            Spacer(Modifier.width(Spacing.x3))
            Column(Modifier.weight(1f)) {
                Text(
                    item.nodeName,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (t.state in ACTIVE_STATES) {
                    Spacer(Modifier.height(Spacing.x2))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(Spacing.x2))
                        Text(
                            stringResource(R.string.tr_percent, (progress * 100).toInt()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(Spacing.x1))
                Row {
                    Text(
                        "${FileUtils.formatBytes(t.bytesDone)} / ${FileUtils.formatBytes(t.bytesTotal)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(Spacing.x2))
                    Text(
                        stateLabel(t.state),
                        style = MaterialTheme.typography.labelSmall,
                        color = stateColor(t.state),
                    )
                }
            }
            TransferActions(t.state, t.id, viewModel)
        }
    }
}

/** Icon hướng truyền trong vòng tròn tonal: upload = primary, download = tertiary. */
@Composable
private fun DirectionBadge(direction: TransferDirection) {
    val isUpload = direction == TransferDirection.UPLOAD
    Box(
        modifier =
            Modifier
                .size(BADGE_SIZE_DP.dp)
                .background(
                    if (isUpload) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer
                    },
                    CircleShape,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (isUpload) Icons.Rounded.CloudUpload else Icons.Rounded.CloudDownload,
            contentDescription = null,
            tint =
                if (isUpload) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onTertiaryContainer
                },
        )
    }
}

@Composable
private fun TransferActions(
    state: TransferState,
    id: String,
    viewModel: TransfersViewModel,
) {
    when (state) {
        TransferState.RUNNING ->
            IconButton(onClick = { viewModel.pause(id) }) {
                Icon(Icons.Rounded.Pause, contentDescription = stringResource(R.string.tr_pause))
            }
        TransferState.QUEUED ->
            IconButton(onClick = { viewModel.cancel(id) }) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.tr_cancel))
            }
        TransferState.PAUSED ->
            Row {
                IconButton(onClick = { viewModel.resume(id) }) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = stringResource(R.string.tr_resume))
                }
                IconButton(onClick = { viewModel.cancel(id) }) {
                    Icon(Icons.Rounded.Cancel, contentDescription = stringResource(R.string.tr_cancel))
                }
            }
        TransferState.FAILED, TransferState.CANCELLED ->
            IconButton(onClick = { viewModel.retry(id) }) {
                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.tr_retry))
            }
        TransferState.DONE -> Unit
    }
}

@Composable
private fun stateLabel(state: TransferState): String =
    when (state) {
        TransferState.QUEUED -> stringResource(R.string.tr_state_queued)
        TransferState.RUNNING -> stringResource(R.string.tr_state_running)
        TransferState.PAUSED -> stringResource(R.string.tr_state_paused)
        TransferState.FAILED -> stringResource(R.string.tr_state_failed)
        TransferState.DONE -> stringResource(R.string.tr_state_done)
        TransferState.CANCELLED -> stringResource(R.string.tr_state_cancelled)
    }

@Composable
private fun stateColor(state: TransferState) =
    when (state) {
        TransferState.FAILED -> MaterialTheme.colorScheme.error
        TransferState.DONE -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

private const val BADGE_SIZE_DP = 44
private const val CARD_CORNER_DP = 16
