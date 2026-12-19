package com.example.docscan.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.R
import com.example.docscan.engine.BatchSessionRepository
import com.example.docscan.engine.ScanFilterMode
import com.example.docscan.model.BatchPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun BatchStudioScreen(
    pages: List<BatchPage>,
    selectedIndex: Int,
    importProgress: Pair<Int, Int>?,
    isBusy: Boolean,
    undoDeleteCount: Int,
    onSelectPage: (Int) -> Unit,
    onBack: () -> Unit,
    onDiscardAndExit: () -> Unit,
    onAddPhotos: () -> Unit,
    onAddCameraScan: () -> Unit,
    onEditCorners: (Int) -> Unit,
    onRotatePage: (Int) -> Unit,
    onToggleAutoFlatten: (Int) -> Unit,
    onToggleForceA4: (Int) -> Unit,
    onSelectFilter: (Int, ScanFilterMode) -> Unit,
    onApplyFilterToAll: (ScanFilterMode) -> Unit,
    onMovePage: (Int, Int) -> Unit,
    onDeletePage: (Int) -> Unit,
    onDeletePages: (Set<String>) -> Unit,
    onUndoDelete: () -> Unit,
    onSaveSingleImage: (Int) -> Unit,
    defaultPdfNameProvider: () -> String,
    onExportPdf: (finalFileName: String) -> Unit
) {
    val safeIdx = selectedIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    val activePage = pages.getOrNull(safeIdx)
    var confirmExit by remember { mutableStateOf(false) }
    var showNameDialog by remember { mutableStateOf(false) }
    var activeDefaultName by remember { mutableStateOf("") }
    var showManager by remember { mutableStateOf(false) }
    var managerInitialMode by remember { mutableStateOf(BatchManagerMode.DELETE_SELECT) }

    // Inline drag-to-reorder state for the bottom thumbnail dock
    var draggingPageId by remember { mutableStateOf<String?>(null) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val slotStepPx = remember(density) { with(density) { 70.dp.toPx() } } // 62.dp tile + 8.dp gap
    val haptic = LocalHapticFeedback.current
    val latestPages by rememberUpdatedState(pages)
    val latestOnMovePage by rememberUpdatedState(onMovePage)

    if (pages.size <= 1 && showManager) {
        showManager = false
    }

    DocScanTheme(darkTheme = true) {
        Surface(
            modifier = Modifier.fillMaxSize(),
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
                    // Top bar with always-visible Delete button + Batch Manager + Export PDF
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                if (pages.isNotEmpty()) confirmExit = true else onBack()
                            },
                            modifier = Modifier.testTag("batch_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.home_back_home)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.batch_title, pages.size),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (pages.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.batch_page_num, safeIdx + 1, pages.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }

                        if (pages.size > 1) {
                            IconButton(
                                onClick = {
                                    managerInitialMode = BatchManagerMode.DELETE_SELECT
                                    showManager = true
                                },
                                modifier = Modifier.testTag("batch_manage_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.GridView,
                                    contentDescription = stringResource(R.string.batch_manage_pages),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        if (activePage != null) {
                            IconButton(
                                onClick = { onDeletePage(safeIdx) },
                                enabled = !isBusy,
                                modifier = Modifier.testTag("batch_delete_current_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.DeleteOutline,
                                    contentDescription = stringResource(R.string.batch_delete_current),
                                    tint = Color(0xFFFF7A7A)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.width(2.dp))

                        Button(
                            onClick = {
                                activeDefaultName = defaultPdfNameProvider()
                                showNameDialog = true
                            },
                            enabled = pages.isNotEmpty() && !isBusy && importProgress == null,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = StudioPalette.Cobalt),
                            modifier = Modifier
                                .height(48.dp)
                                .padding(end = 4.dp)
                                .testTag("batch_create_pdf_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PictureAsPdf,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.batch_create_pdf),
                                maxLines = 1
                            )
                        }
                    }

                    if (importProgress != null) {
                        val (done, total) = importProgress
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.batch_processing, done, total),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { (done.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }
                    } else if (isBusy) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                        )
                    }

                    // Page preview canvas
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (activePage != null) {
                            val bmp by produceState<Bitmap?>(
                                initialValue = null,
                                activePage.processedImagePath,
                                activePage.revision
                            ) {
                                value = withContext(Dispatchers.IO) {
                                    BatchSessionRepository.loadDisplayBitmap(
                                        activePage.processedImagePath,
                                        maxDim = 1400
                                    )
                                }
                            }
                            if (bmp != null && bmp?.isRecycled == false) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xFF0A0D14),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Image(
                                        bitmap = bmp!!.asImageBitmap(),
                                        contentDescription = stringResource(R.string.desc_result_preview),
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(6.dp)
                                    )
                                }
                            }
                        }

                        // Compact floating Undo toast right above bottom controls after deleting photo(s)
                        androidx.compose.animation.AnimatedVisibility(
                            visible = undoDeleteCount > 0,
                            enter = fadeIn() + slideInVertically { it / 2 },
                            exit = fadeOut() + slideOutVertically { it / 2 },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color(0xEE1F2636),
                                border = BorderStroke(1.dp, Color(0xFF3E4A66)),
                                shadowElevation = 6.dp
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (undoDeleteCount == 1) {
                                            stringResource(R.string.batch_deleted_one)
                                        } else {
                                            stringResource(R.string.batch_deleted_many, undoDeleteCount)
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color.White
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    TextButton(
                                        onClick = onUndoDelete,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("batch_undo_delete_btn")
                                    ) {
                                        Text(
                                            text = stringResource(R.string.pdf_undo),
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF8FB0FF)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Filter Selector + "Apply to All"
                    if (activePage != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FilterChipPill(
                                    label = stringResource(R.string.filter_original),
                                    selected = activePage.filterMode == ScanFilterMode.ORIGINAL,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.ORIGINAL) }
                                )
                                FilterChipPill(
                                    label = stringResource(R.string.filter_auto_clean),
                                    selected = activePage.filterMode == ScanFilterMode.AUTO_CLEAN,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.AUTO_CLEAN) }
                                )
                                FilterChipPill(
                                    label = stringResource(R.string.filter_enhanced),
                                    selected = activePage.filterMode == ScanFilterMode.ENHANCED,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.ENHANCED) }
                                )
                                FilterChipPill(
                                    label = stringResource(R.string.filter_sharp_doc),
                                    selected = activePage.filterMode == ScanFilterMode.SHARP_DOC,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.SHARP_DOC) }
                                )
                                FilterChipPill(
                                    label = stringResource(R.string.filter_grayscale),
                                    selected = activePage.filterMode == ScanFilterMode.GRAYSCALE,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.GRAYSCALE) }
                                )
                                FilterChipPill(
                                    label = stringResource(R.string.filter_bw),
                                    selected = activePage.filterMode == ScanFilterMode.BLACK_WHITE,
                                    onClick = { onSelectFilter(safeIdx, ScanFilterMode.BLACK_WHITE) }
                                )
                            }
                            if (pages.size > 1) {
                                Spacer(modifier = Modifier.width(8.dp))
                                TextButton(
                                    onClick = { onApplyFilterToAll(activePage.filterMode) },
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("batch_apply_all_filters")
                                ) {
                                    Text(
                                        text = stringResource(R.string.filter_apply_all),
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }

                        // Per-page editing & quick reorder controls
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ToolActionChip(
                                icon = Icons.Outlined.Crop,
                                label = stringResource(R.string.action_adjust_corners),
                                active = false,
                                onClick = { onEditCorners(safeIdx) }
                            )
                            if (pages.size > 1) {
                                ToolActionChip(
                                    icon = Icons.Outlined.SwapVert,
                                    label = stringResource(R.string.batch_manage_mode_move),
                                    active = false,
                                    tag = "batch_reorder_chip",
                                    onClick = {
                                        managerInitialMode = BatchManagerMode.REORDER
                                        showManager = true
                                    }
                                )
                            }
                            ToolActionChip(
                                icon = Icons.Rounded.AutoFixHigh,
                                label = stringResource(
                                    if (activePage.autoFlatten) R.string.batch_auto_flatten_on else R.string.batch_auto_flatten_off
                                ),
                                active = activePage.autoFlatten,
                                onClick = { onToggleAutoFlatten(safeIdx) }
                            )
                            ToolActionChip(
                                icon = Icons.Rounded.Check,
                                label = stringResource(
                                    if (activePage.forceA4) R.string.action_a4_on else R.string.action_a4_off
                                ),
                                active = activePage.forceA4,
                                onClick = { onToggleForceA4(safeIdx) }
                            )
                            ToolActionChip(
                                icon = Icons.AutoMirrored.Outlined.RotateRight,
                                label = stringResource(R.string.pdf_rotate),
                                active = false,
                                onClick = { onRotatePage(safeIdx) }
                            )
                            ToolActionChip(
                                icon = Icons.Outlined.FileDownload,
                                label = stringResource(R.string.batch_save_image),
                                active = false,
                                onClick = { onSaveSingleImage(safeIdx) }
                            )
                            if (pages.size > 1) {
                                IconButton(
                                    onClick = { onMovePage(safeIdx, safeIdx - 1) },
                                    enabled = safeIdx > 0
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                                        contentDescription = stringResource(R.string.batch_move_left)
                                    )
                                }
                                IconButton(
                                    onClick = { onMovePage(safeIdx, safeIdx + 1) },
                                    enabled = safeIdx < pages.lastIndex
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                        contentDescription = stringResource(R.string.batch_move_right)
                                    )
                                }
                            }
                        }
                    }

                    // Bottom thumbnail strip (supports long-press drag-to-reorder!) + fixed right-pinned add buttons
                    val thumbListState = rememberLazyListState()
                    LaunchedEffect(pages.size, safeIdx, draggingPageId) {
                        if (draggingPageId == null && pages.isNotEmpty() && safeIdx in pages.indices) {
                            thumbListState.animateScrollToItem(safeIdx)
                        }
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (pages.size > 1) {
                                Text(
                                    text = stringResource(R.string.batch_drag_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 14.dp, top = 5.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                LazyRow(
                                    state = thumbListState,
                                    userScrollEnabled = draggingPageId == null,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(end = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    itemsIndexed(pages, key = { _, p -> p.id }) { idx, page ->
                                        val isDragging = draggingPageId == page.id
                                        BatchThumbTile(
                                            page = page,
                                            index = idx,
                                            selected = idx == safeIdx,
                                            isDragging = isDragging,
                                            dragOffsetX = if (isDragging) dragOffsetX else 0f,
                                            onClick = { onSelectPage(idx) },
                                            modifier = Modifier.pointerInput(page.id, slotStepPx) {
                                                detectDragGesturesAfterLongPress(
                                                    onDragStart = {
                                                        if (latestPages.size > 1) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                            draggingPageId = page.id
                                                            dragOffsetX = 0f
                                                        }
                                                    },
                                                    onDragEnd = {
                                                        draggingPageId = null
                                                        dragOffsetX = 0f
                                                    },
                                                    onDragCancel = {
                                                        draggingPageId = null
                                                        dragOffsetX = 0f
                                                    },
                                                    onDrag = { change, dragAmount ->
                                                        if (draggingPageId != page.id) return@detectDragGesturesAfterLongPress
                                                        change.consume()
                                                        dragOffsetX += dragAmount.x
                                                        val currentIdx = latestPages.indexOfFirst { it.id == page.id }
                                                        if (currentIdx >= 0) {
                                                            if (dragOffsetX >= slotStepPx && currentIdx < latestPages.lastIndex) {
                                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                latestOnMovePage(currentIdx, currentIdx + 1)
                                                                dragOffsetX -= slotStepPx
                                                            } else if (dragOffsetX <= -slotStepPx && currentIdx > 0) {
                                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                latestOnMovePage(currentIdx, currentIdx - 1)
                                                                dragOffsetX += slotStepPx
                                                            }
                                                        }
                                                    }
                                                )
                                            }
                                        )
                                    }
                                }
                                VerticalDivider(
                                    modifier = Modifier
                                        .height(64.dp)
                                        .padding(horizontal = 4.dp),
                                    thickness = 1.dp,
                                    color = MaterialTheme.colorScheme.outline
                                )
                                Row(
                                    modifier = Modifier.padding(start = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    AddMoreTile(
                                        icon = Icons.Outlined.AddPhotoAlternate,
                                        label = stringResource(R.string.batch_add_photos),
                                        tag = "batch_add_photos_btn",
                                        onClick = onAddPhotos
                                    )
                                    AddMoreTile(
                                        icon = Icons.Outlined.PhotoCamera,
                                        label = stringResource(R.string.batch_add_camera),
                                        tag = "batch_add_camera_btn",
                                        onClick = onAddCameraScan
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showManager && pages.isNotEmpty()) {
                BatchPageManagerOverlay(
                    pages = pages,
                    initialMode = managerInitialMode,
                    onMovePage = onMovePage,
                    onDeletePages = onDeletePages,
                    onClose = { showManager = false }
                )
            }

            if (showNameDialog) {
                ExportPdfNameDialog(
                    defaultFileName = activeDefaultName,
                    onDismiss = { showNameDialog = false },
                    onConfirm = { chosenName ->
                        showNameDialog = false
                        onExportPdf(chosenName)
                    }
                )
            }

            if (confirmExit) {
                AlertDialog(
                    onDismissRequest = { confirmExit = false },
                    title = { Text(stringResource(R.string.batch_discard_confirm_title)) },
                    text = { Text(stringResource(R.string.batch_discard_confirm_body, pages.size)) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmExit = false
                            onDiscardAndExit()
                        }) {
                            Text(stringResource(R.string.batch_discard_exit), color = Color(0xFFFF7A7A))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmExit = false }) {
                            Text(stringResource(R.string.batch_discard_stay))
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) StudioPalette.Cobalt else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) StudioPalette.Cobalt else MaterialTheme.colorScheme.outline
        )
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun ToolActionChip(
    icon: ImageVector,
    label: String,
    active: Boolean,
    tag: String? = null,
    onClick: () -> Unit
) {
    val base = Modifier
        .height(48.dp)
        .clip(RoundedCornerShape(14.dp))
        .clickable(onClick = onClick)
    Surface(
        modifier = if (tag != null) base.testTag(tag) else base,
        shape = RoundedCornerShape(14.dp),
        color = if (active) Color(0xFF1A3A9C) else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, if (active) StudioPalette.Cobalt else MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = if (active) Color.White else MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (active) Color.White else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun BatchThumbTile(
    page: BatchPage,
    index: Int,
    selected: Boolean,
    isDragging: Boolean,
    dragOffsetX: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val thumb by produceState<Bitmap?>(initialValue = null, page.processedImagePath, page.revision) {
        value = withContext(Dispatchers.IO) {
            BatchSessionRepository.loadDisplayBitmap(page.processedImagePath, maxDim = 220)
        }
    }
    val scale by animateFloatAsState(
        targetValue = if (isDragging) 1.09f else 1f,
        label = "thumbDragScale"
    )
    Box(
        modifier = modifier
            .zIndex(if (isDragging) 10f else 0f)
            .graphicsLayer {
                translationX = dragOffsetX
                scaleX = scale
                scaleY = scale
                shadowElevation = if (isDragging) 14f else 0f
            }
            .size(width = 62.dp, height = 82.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(
                width = if (isDragging || selected) 2.5.dp else 1.dp,
                color = when {
                    isDragging -> Color(0xFF8FB0FF)
                    selected -> StudioPalette.Cobalt
                    else -> MaterialTheme.colorScheme.outline
                },
                shape = RoundedCornerShape(10.dp)
            )
            .background(Color(0xFF0A0D14))
            .clickable(onClick = onClick)
            .testTag("batch_thumb_$index")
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
        Surface(
            color = if (isDragging || selected) StudioPalette.Cobalt else Color(0xCC0A0D14),
            shape = RoundedCornerShape(topEnd = 8.dp),
            modifier = Modifier.align(Alignment.BottomStart)
        ) {
            Text(
                text = "${index + 1}",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun AddMoreTile(
    icon: ImageVector,
    label: String,
    tag: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .size(width = 66.dp, height = 82.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag(tag),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(21.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
