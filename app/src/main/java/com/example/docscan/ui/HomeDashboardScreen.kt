package com.example.docscan.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Badge
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.docscan.engine.RecentPdfItem
import com.example.docscan.engine.RecentPdfRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun HomeDashboardScreen(
    recentPdfs: List<RecentPdfItem>,
    onStartCameraScan: () -> Unit,
    onPickBatchPhotos: () -> Unit,
    onOpenIdCardA4: () -> Unit,
    onOpenPdfPicker: () -> Unit,
    onOpenRecentPdf: (RecentPdfItem) -> Unit,
    onShareRecentPdf: (RecentPdfItem) -> Unit,
    onDownloadRecentPdf: (RecentPdfItem) -> Unit,
    onDeleteRecentPdf: (RecentPdfItem) -> Unit
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var searchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showInfoDialog by remember { mutableStateOf(false) }

    val filteredPdfs = remember(recentPdfs, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) recentPdfs
        else recentPdfs.filter {
            it.displayName.lowercase().contains(q) || it.primaryTag.lowercase().contains(q)
        }
    }

    DocScanTheme {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            floatingActionButton = {
                ExtendedFloatingActionButton(
                    onClick = onStartCameraScan,
                    containerColor = StudioPalette.Cobalt,
                    contentColor = Color.White,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.testTag("fab_scan_document")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DocumentScanner,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_scan_fab),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            },
            bottomBar = {
                NavigationBar(
                    containerColor = StudioPalette.CardWhite,
                    tonalElevation = 0.dp,
                    windowInsets = WindowInsets.navigationBars
                ) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = {
                            Icon(
                                imageVector = if (selectedTab == 0) Icons.Rounded.Description else Icons.Outlined.Description,
                                contentDescription = stringResource(R.string.nav_documents)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_documents)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = StudioPalette.Cobalt,
                            selectedTextColor = StudioPalette.Cobalt,
                            indicatorColor = StudioPalette.CobaltSoft
                        ),
                        modifier = Modifier.testTag("nav_tab_documents")
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = {
                            Icon(
                                imageVector = if (selectedTab == 1) Icons.AutoMirrored.Rounded.MenuBook else Icons.AutoMirrored.Outlined.MenuBook,
                                contentDescription = stringResource(R.string.nav_reader)
                            )
                        },
                        label = { Text(stringResource(R.string.nav_reader)) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = StudioPalette.Cobalt,
                            selectedTextColor = StudioPalette.Cobalt,
                            indicatorColor = StudioPalette.CobaltSoft
                        ),
                        modifier = Modifier.testTag("nav_tab_reader")
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 620.dp),
                    contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 92.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item {
                        StudioTopHeader(
                            onSearchClick = {
                                searchVisible = !searchVisible
                                if (!searchVisible) searchQuery = ""
                            },
                            onInfoClick = { showInfoDialog = true }
                        )
                    }

                    item {
                        AnimatedVisibility(visible = searchVisible) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("home_search_input"),
                                placeholder = { Text(stringResource(R.string.home_search_files_hint)) },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                trailingIcon = {
                                    IconButton(onClick = {
                                        searchQuery = ""
                                        searchVisible = false
                                    }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = stringResource(R.string.pdf_close)
                                        )
                                    }
                                }
                            )
                        }
                    }

                    if (selectedTab == 0) {
                        item {
                            CobaltScanBanner(
                                onClick = onStartCameraScan,
                                modifier = Modifier.testTag("hero_camera_scan_banner")
                            )
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                StudioTileAction(
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("action_batch_photos_tile"),
                                    icon = Icons.Outlined.AddPhotoAlternate,
                                    iconBg = StudioPalette.TerracottaSoft,
                                    iconTint = StudioPalette.Terracotta,
                                    title = stringResource(R.string.studio_batch_title),
                                    subtitle = stringResource(R.string.studio_batch_subtitle),
                                    onClick = onPickBatchPhotos
                                )
                                StudioTileAction(
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("action_open_pdf_tile"),
                                    icon = Icons.Outlined.FolderOpen,
                                    iconBg = StudioPalette.TealSoft,
                                    iconTint = StudioPalette.TealAccent,
                                    title = stringResource(R.string.studio_open_pdf_title),
                                    subtitle = stringResource(R.string.studio_open_pdf_subtitle),
                                    onClick = onOpenPdfPicker
                                )
                            }
                        }

                        item {
                            IdCardA4Banner(
                                onClick = onOpenIdCardA4,
                                modifier = Modifier.testTag("action_idcard_a4_tile")
                            )
                        }
                    } else {
                        item {
                            ReaderHubBanner(
                                onPickPdf = onOpenPdfPicker,
                                modifier = Modifier.testTag("reader_pick_pdf_btn")
                            )
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.home_recent_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = StudioPalette.InkPrimary
                            )
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = StudioPalette.CardMuted
                            ) {
                                Text(
                                    text = stringResource(R.string.home_files_count, filteredPdfs.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StudioPalette.InkSecondary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    if (filteredPdfs.isEmpty()) {
                        item {
                            EmptyLibraryCard()
                        }
                    } else {
                        items(filteredPdfs, key = { it.id }) { item ->
                            RecentPdfCard(
                                item = item,
                                onOpen = { onOpenRecentPdf(item) },
                                onShare = { onShareRecentPdf(item) },
                                onDownload = { onDownloadRecentPdf(item) },
                                onDelete = { onDeleteRecentPdf(item) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showInfoDialog) {
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painter = painterResource(R.drawable.dnscanner_logo),
                        contentDescription = stringResource(R.string.home_brand_title),
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(stringResource(R.string.home_brand_title), fontWeight = FontWeight.Bold)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.home_brand_subtitle))
                    Text(
                        stringResource(R.string.home_open_source_note),
                        color = StudioPalette.Cobalt,
                        fontWeight = FontWeight.Medium
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) {
                    Text(stringResource(R.string.pdf_close))
                }
            }
        )
    }
}

@Composable
private fun StudioTopHeader(
    onSearchClick: () -> Unit,
    onInfoClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.dnscanner_logo),
                    contentDescription = stringResource(R.string.home_brand_title),
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = stringResource(R.string.home_brand_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = StudioPalette.InkPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = stringResource(R.string.home_brand_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = StudioPalette.InkSecondary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onSearchClick,
                modifier = Modifier.testTag("home_search_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = stringResource(R.string.pdf_search),
                    tint = StudioPalette.InkPrimary
                )
            }
            IconButton(
                onClick = onInfoClick,
                modifier = Modifier.testTag("home_info_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = stringResource(R.string.home_info_desc),
                    tint = StudioPalette.Cobalt
                )
            }
        }
    }
}

@Composable
private fun CobaltScanBanner(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(24.dp),
        color = Color.Transparent,
        shadowElevation = 4.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        colors = listOf(StudioPalette.Cobalt, StudioPalette.CobaltDeep)
                    )
                )
        ) {
            // Subtle decorative document corner geometry
            Canvas(
                modifier = Modifier
                    .matchParentSize()
            ) {
                val r = size.height * 0.42f
                drawCircle(
                    color = Color.White.copy(alpha = 0.08f),
                    radius = r,
                    center = Offset(size.width * 0.90f, size.height * 0.22f)
                )
                val docW = 76f
                val docH = 98f
                val dx = size.width - docW - 26f
                val dy = size.height - docH - 18f
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.14f),
                    topLeft = Offset(dx, dy),
                    size = Size(docW, docH),
                    cornerRadius = CornerRadius(14f, 14f),
                    style = Stroke(width = 3f)
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color.White.copy(alpha = 0.18f)
                ) {
                    Text(
                        text = stringResource(R.string.studio_hero_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = stringResource(R.string.studio_hero_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.studio_hero_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.86f),
                    modifier = Modifier.fillMaxWidth(0.86f)
                )
            }
        }
    }
}

@Composable
private fun StudioTileAction(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    iconBg: Color,
    iconTint: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = StudioPalette.CardWhite,
        border = BorderStroke(1.dp, StudioPalette.Hairline),
        shadowElevation = 1.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = StudioPalette.InkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = StudioPalette.InkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ReaderHubBanner(
    onPickPdf: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onPickPdf),
        shape = RoundedCornerShape(22.dp),
        color = StudioPalette.CardWhite,
        border = BorderStroke(1.dp, StudioPalette.Hairline),
        shadowElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(StudioPalette.CobaltSoft),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.FolderOpen,
                        contentDescription = null,
                        tint = StudioPalette.Cobalt,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = StudioPalette.Cobalt
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.reader_pick_device_pdf),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.reader_hub_title),
                style = MaterialTheme.typography.titleLarge,
                color = StudioPalette.InkPrimary
            )
            Text(
                text = stringResource(R.string.reader_hub_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = StudioPalette.InkSecondary
            )
        }
    }
}

@Composable
private fun EmptyLibraryCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = StudioPalette.CardWhite,
        border = BorderStroke(1.dp, StudioPalette.Hairline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 28.dp, horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(StudioPalette.CobaltSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.PictureAsPdf,
                    contentDescription = null,
                    tint = StudioPalette.Cobalt,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.home_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = StudioPalette.InkPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.home_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = StudioPalette.InkSecondary
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentPdfCard(
    item: RecentPdfItem,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val thumbnail by produceState<Bitmap?>(initialValue = null, item.filePath, item.sizeBytes) {
        value = withContext(Dispatchers.IO) {
            RecentPdfRepository.renderThumbnail(File(item.filePath), maxDim = 220)
        }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onOpen)
            .testTag("recent_pdf_card_${item.id}"),
        shape = RoundedCornerShape(20.dp),
        color = StudioPalette.CardWhite,
        border = BorderStroke(1.dp, StudioPalette.Hairline),
        shadowElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(width = 60.dp, height = 82.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(StudioPalette.PaperBg)
                    .border(1.dp, StudioPalette.Hairline, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = thumbnail
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.PictureAsPdf,
                        contentDescription = null,
                        tint = StudioPalette.Cobalt
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 14.5.sp,
                    color = StudioPalette.InkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SmallTagChip(item.primaryTag, highlighted = true)
                    if (!item.secondaryTag.isNullOrBlank()) {
                        SmallTagChip(item.secondaryTag)
                    }
                    SmallTagChip(stringResource(R.string.scans_count_badge, item.pageCount))
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "${RecentPdfRepository.formatTimestamp(item.createdAtMs)} • ${RecentPdfRepository.formatBytes(item.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = StudioPalette.InkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                IconButton(onClick = onShare) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = stringResource(R.string.action_share),
                        tint = StudioPalette.Cobalt
                    )
                }
                Row {
                    IconButton(onClick = onDownload) {
                        Icon(
                            imageVector = Icons.Outlined.FileDownload,
                            contentDescription = stringResource(R.string.pdf_save),
                            tint = StudioPalette.InkSecondary
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = stringResource(R.string.pdf_delete_page),
                            tint = StudioPalette.Danger
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallTagChip(text: String, highlighted: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = if (highlighted) StudioPalette.CobaltSoft else StudioPalette.CardMuted
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontSize = 11.sp,
            color = if (highlighted) StudioPalette.Cobalt else StudioPalette.InkSecondary,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun IdCardA4Banner(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = StudioPalette.CardWhite,
        border = BorderStroke(1.dp, StudioPalette.Hairline),
        shadowElevation = 1.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(StudioPalette.CobaltSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Badge,
                    contentDescription = stringResource(R.string.idcard_title),
                    tint = StudioPalette.Cobalt,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.idcard_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = StudioPalette.InkPrimary,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = StudioPalette.CobaltSoft
                    ) {
                        Text(
                            text = stringResource(R.string.idcard_home_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = StudioPalette.CobaltDeep,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.idcard_home_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = StudioPalette.InkSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = null,
                tint = StudioPalette.Cobalt,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

