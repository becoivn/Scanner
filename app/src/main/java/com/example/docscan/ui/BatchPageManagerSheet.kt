package com.example.docscan.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.LastPage
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FirstPage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.docscan.engine.BatchSessionRepository
import com.example.docscan.model.BatchPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class BatchManagerMode { DELETE_SELECT, REORDER }

/**
 * Full-screen 3-column organizer for a scan batch:
 * - Multi-select any duplicate, blurry, or misfired pages and delete them in one tap
 * - Tap any photo in Move mode and tap its target slot (or use First/Prev/Next/Last)
 *   to place it at the exact right position even across 15-50+ pages.
 */
@Composable
fun BatchPageManagerOverlay(
    pages: List<BatchPage>,
    initialMode: BatchManagerMode = BatchManagerMode.DELETE_SELECT,
    onMovePage: (from: Int, to: Int) -> Unit,
    onDeletePages: (pageIds: Set<String>) -> Unit,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)

    val haptic = LocalHapticFeedback.current
    var mode by remember { mutableStateOf(initialMode) }
    val selectedIds = remember { mutableStateListOf<String>() }
    var holdingPageId by remember { mutableStateOf<String?>(null) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    // Prune stale IDs if the batch changed
    val validIds = remember(pages) { pages.map { it.id }.toSet() }
    selectedIds.removeAll { it !in validIds }
    if (holdingPageId != null && holdingPageId !in validIds) {
        holdingPageId = null
    }

    val holdingIndex = holdingPageId?.let { id -> pages.indexOfFirst { it.id == id } } ?: -1

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("batch_manager_overlay"),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier.testTag("batch_manager_close_btn")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.batch_manage_done)
                            )
                        }
                        Text(
                            text = if (mode == BatchManagerMode.DELETE_SELECT && selectedIds.isNotEmpty()) {
                                stringResource(R.string.batch_manage_selected_title, selectedIds.size)
                            } else {
                                stringResource(R.string.batch_manage_title, pages.size)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    TextButton(
                        onClick = onClose,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("batch_manager_done_btn")
                    ) {
                        Text(
                            text = stringResource(R.string.batch_manage_done),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Mode switcher (Chọn xóa | Di chuyển)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ManagerModeTab(
                        icon = Icons.Outlined.CheckBox,
                        label = stringResource(R.string.batch_manage_mode_delete),
                        selected = mode == BatchManagerMode.DELETE_SELECT,
                        activeColor = Color(0xFFB3261E),
                        tag = "batch_mode_delete_tab",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            mode = BatchManagerMode.DELETE_SELECT
                            holdingPageId = null
                        }
                    )
                    ManagerModeTab(
                        icon = Icons.Outlined.SwapVert,
                        label = stringResource(R.string.batch_manage_mode_move),
                        selected = mode == BatchManagerMode.REORDER,
                        activeColor = StudioPalette.Cobalt,
                        tag = "batch_mode_move_tab",
                        modifier = Modifier.weight(1f),
                        onClick = {
                            mode = BatchManagerMode.REORDER
                            selectedIds.clear()
                        }
                    )
                }

                // Contextual guidance banner for Reorder mode
                if (mode == BatchManagerMode.REORDER) {
                    Surface(
                        color = if (holdingIndex >= 0) Color(0xFF1A3A9C) else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (holdingIndex >= 0) {
                                    stringResource(R.string.batch_manage_move_holding, holdingIndex + 1)
                                } else {
                                    stringResource(R.string.batch_manage_move_hint)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (holdingIndex >= 0) {
                                TextButton(
                                    onClick = { holdingPageId = null },
                                    modifier = Modifier.height(48.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.batch_manage_cancel),
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }
                }

                // 3-column page grid
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(pages, key = { _, p -> p.id }) { idx, page ->
                        val isSelected = page.id in selectedIds
                        val isHolding = page.id == holdingPageId
                        ManagerPageCard(
                            page = page,
                            index = idx,
                            mode = mode,
                            isSelected = isSelected,
                            isHolding = isHolding,
                            onClick = {
                                if (mode == BatchManagerMode.DELETE_SELECT) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (isSelected) selectedIds.remove(page.id) else selectedIds.add(page.id)
                                } else {
                                    if (holdingPageId == null) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        holdingPageId = page.id
                                    } else if (holdingPageId == page.id) {
                                        holdingPageId = null
                                    } else {
                                        val fromIdx = pages.indexOfFirst { it.id == holdingPageId }
                                        if (fromIdx >= 0 && fromIdx != idx) {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onMovePage(fromIdx, idx)
                                        }
                                        holdingPageId = null
                                    }
                                }
                            }
                        )
                    }
                }

                // Bottom action bar
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    if (mode == BatchManagerMode.DELETE_SELECT) {
                        val allSelected = pages.isNotEmpty() && selectedIds.size == pages.size
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (allSelected) {
                                        selectedIds.clear()
                                    } else {
                                        selectedIds.clear()
                                        selectedIds.addAll(pages.map { it.id })
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("batch_manager_select_all_btn")
                            ) {
                                Text(
                                    text = stringResource(
                                        if (allSelected) R.string.batch_manage_clear_selection
                                        else R.string.batch_manage_select_all
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Button(
                                onClick = {
                                    if (selectedIds.size >= pages.size) {
                                        confirmDeleteAll = true
                                    } else {
                                        val toRemove = selectedIds.toSet()
                                        selectedIds.clear()
                                        onDeletePages(toRemove)
                                    }
                                },
                                enabled = selectedIds.isNotEmpty(),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = StudioPalette.Danger,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("batch_manager_delete_selected_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.batch_manage_delete_selected, selectedIds.size),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    } else {
                        // Quick position buttons for the currently held page
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            QuickMoveBtn(
                                icon = Icons.Rounded.FirstPage,
                                label = stringResource(R.string.batch_manage_move_first),
                                enabled = holdingIndex > 0,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onMovePage(holdingIndex, 0)
                                }
                            )
                            QuickMoveBtn(
                                icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                                label = stringResource(R.string.batch_move_left),
                                enabled = holdingIndex > 0,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onMovePage(holdingIndex, holdingIndex - 1)
                                }
                            )
                            QuickMoveBtn(
                                icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                label = stringResource(R.string.batch_move_right),
                                enabled = holdingIndex in 0 until pages.lastIndex,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onMovePage(holdingIndex, holdingIndex + 1)
                                }
                            )
                            QuickMoveBtn(
                                icon = Icons.AutoMirrored.Rounded.LastPage,
                                label = stringResource(R.string.batch_manage_move_last),
                                enabled = holdingIndex in 0 until pages.lastIndex,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onMovePage(holdingIndex, pages.lastIndex)
                                }
                            )
                        }
                    }
                }
            }

            if (confirmDeleteAll) {
                AlertDialog(
                    onDismissRequest = { confirmDeleteAll = false },
                    title = { Text(stringResource(R.string.batch_manage_delete_all_title)) },
                    text = { Text(stringResource(R.string.batch_manage_delete_all_body, pages.size)) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmDeleteAll = false
                            val allIds = pages.map { it.id }.toSet()
                            selectedIds.clear()
                            onDeletePages(allIds)
                            onClose()
                        }) {
                            Text(
                                text = stringResource(R.string.batch_manage_delete_confirm),
                                color = Color(0xFFFF7A7A)
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDeleteAll = false }) {
                            Text(stringResource(R.string.batch_manage_cancel))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun ManagerModeTab(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    activeColor: Color,
    tag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val bg by animateColorAsState(
        targetValue = if (selected) activeColor else MaterialTheme.colorScheme.surfaceVariant,
        label = "modeTabBg"
    )
    Surface(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag(tag),
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) activeColor else MaterialTheme.colorScheme.outline
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ManagerPageCard(
    page: BatchPage,
    index: Int,
    mode: BatchManagerMode,
    isSelected: Boolean,
    isHolding: Boolean,
    onClick: () -> Unit
) {
    val thumb by produceState<Bitmap?>(initialValue = null, page.processedImagePath, page.revision) {
        value = withContext(Dispatchers.IO) {
            BatchSessionRepository.loadDisplayBitmap(page.processedImagePath, maxDim = 320)
        }
    }

    val borderColor = when {
        isHolding -> StudioPalette.Cobalt
        isSelected -> StudioPalette.Danger
        else -> MaterialTheme.colorScheme.outline
    }
    val borderWidth = if (isHolding || isSelected) 3.dp else 1.dp

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.72f)
            .clip(RoundedCornerShape(12.dp))
            .border(borderWidth, borderColor, RoundedCornerShape(12.dp))
            .background(Color(0xFF0A0D14))
            .clickable(onClick = onClick)
            .testTag("batch_manager_card_$index")
    ) {
        val b = thumb
        if (b != null && !b.isRecycled) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = stringResource(R.string.batch_page_num, index + 1, 1),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Subtle dark scrim when selected for deletion or held for moving
        if (isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x55D63838))
            )
        } else if (isHolding) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x442553E8))
            )
        }

        // Page index badge (bottom-left)
        Surface(
            color = when {
                isHolding -> StudioPalette.Cobalt
                isSelected -> StudioPalette.Danger
                else -> Color(0xCC0A0D14)
            },
            shape = RoundedCornerShape(topEnd = 10.dp),
            modifier = Modifier.align(Alignment.BottomStart)
        ) {
            Text(
                text = "${index + 1}",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }

        // Selection checkmark / hold badge (top-right)
        if (mode == BatchManagerMode.DELETE_SELECT) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) StudioPalette.Danger else Color(0xAA0A0D14))
                    .border(1.5.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        } else if (isHolding) {
            Surface(
                color = StudioPalette.Cobalt,
                shape = RoundedCornerShape(bottomStart = 8.dp),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Text(
                    text = stringResource(R.string.batch_manage_holding_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun QuickMoveBtn(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 2.dp)
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
