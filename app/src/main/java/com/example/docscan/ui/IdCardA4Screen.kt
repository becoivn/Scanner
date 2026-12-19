package com.example.docscan.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.docscan.engine.BatchSessionRepository
import com.example.docscan.engine.IdCardA4Config
import com.example.docscan.engine.IdCardComposer
import com.example.docscan.engine.IdCardFaceData
import com.example.docscan.engine.ScanFilterMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Dedicated `IDcard - A4` workspace:
 * - Real-time A4 sheet preview (`210 × 297 mm`) with centered `MẶT TRƯỚC` & `MẶT SAU` slots
 * - Exact ISO/IEC 7810 ID-1 card sizing (`85.6 × 54.0 mm` at 100%)
 * - Outward border expansion (`Nới viền thẻ %`, default 1.8%) preserving rounded corners
 * - Optional custom PDF filename dialog before generating the 300 DPI A4 PDF
 */
@Composable
fun IdCardA4Screen(
    frontFace: IdCardFaceData?,
    backFace: IdCardFaceData?,
    config: IdCardA4Config,
    isBusy: Boolean,
    defaultPdfNameProvider: () -> String,
    onBack: () -> Unit,
    onDiscardAndExit: () -> Unit,
    onCaptureFront: () -> Unit,
    onCaptureBack: () -> Unit,
    onPickPhotos: (targetSlot: Int) -> Unit, // 0=front, 1=back, 2=auto fill both
    onEditCorners: (isFront: Boolean) -> Unit,
    onRotateFace: (isFront: Boolean) -> Unit,
    onDeleteFace: (isFront: Boolean) -> Unit,
    onSwapFaces: () -> Unit,
    onConfigChange: (IdCardA4Config, rerenderFaces: Boolean) -> Unit,
    onExportPdf: (finalFileName: String) -> Unit
) {
    val hasAnyFace = frontFace != null || backFace != null
    var showNameDialog by remember { mutableStateOf(false) }
    var activeDefaultName by remember { mutableStateOf("") }
    var confirmExit by remember { mutableStateOf(false) }
    var selectedFaceSlot by remember { mutableStateOf<Boolean?>(null) } // true=front, false=back

    BackHandler {
        if (hasAnyFace) confirmExit = true else onBack()
    }

    val frontBmp by produceState<Bitmap?>(
        initialValue = null,
        frontFace?.processedImagePath,
        frontFace?.revision
    ) {
        value = frontFace?.let {
            withContext(Dispatchers.IO) {
                BatchSessionRepository.loadDisplayBitmap(it.processedImagePath, maxDim = 900)
            }
        }
    }

    val backBmp by produceState<Bitmap?>(
        initialValue = null,
        backFace?.processedImagePath,
        backFace?.revision
    ) {
        value = backFace?.let {
            withContext(Dispatchers.IO) {
                BatchSessionRepository.loadDisplayBitmap(it.processedImagePath, maxDim = 900)
            }
        }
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
                    // Top Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { if (hasAnyFace) confirmExit = true else onBack() },
                            modifier = Modifier.testTag("idcard_back_btn")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.home_back_home)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.idcard_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(
                                    R.string.idcard_a4_footer,
                                    IdCardComposer.CARD_WIDTH_MM * config.scalePercent / 100f,
                                    IdCardComposer.CARD_HEIGHT_MM * config.scalePercent / 100f,
                                    config.scalePercent
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }

                        Button(
                            onClick = {
                                activeDefaultName = defaultPdfNameProvider()
                                showNameDialog = true
                            },
                            enabled = hasAnyFace && !isBusy,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = StudioPalette.Cobalt),
                            modifier = Modifier
                                .height(48.dp)
                                .padding(end = 4.dp)
                                .testTag("idcard_create_pdf_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PictureAsPdf,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.batch_create_pdf), maxLines = 1)
                        }
                    }

                    if (isBusy) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                        )
                    }

                    // Scrollable content: Live A4 Preview + Controls
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Real-time A4 sheet preview
                        val previewLayout = remember(config.scalePercent, config.gapMm, config.topMarginMm) {
                            IdCardComposer.computeSheetLayout(config, dpi = 100)
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color.White,
                            shadowElevation = 8.dp,
                            modifier = Modifier
                                .fillMaxWidth(0.76f)
                                .aspectRatio(IdCardComposer.A4_WIDTH_MM / IdCardComposer.A4_HEIGHT_MM)
                                .testTag("idcard_a4_preview")
                        ) {
                            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                val sheetW = maxWidth
                                val sheetH = maxHeight
                                val sx = 1f / previewLayout.widthPx.toFloat()
                                val sy = 1f / previewLayout.heightPx.toFloat()

                                // Front slot
                                val fSlot = previewLayout.frontSlot
                                A4CardSlotPreview(
                                    label = stringResource(R.string.idcard_front_label),
                                    bitmap = frontBmp,
                                    selected = selectedFaceSlot == true,
                                    modifier = Modifier
                                        .offset(
                                            x = sheetW * (fSlot.left * sx),
                                            y = sheetH * (fSlot.top * sy)
                                        )
                                        .width(sheetW * (fSlot.width * sx))
                                        .height(sheetH * (fSlot.height * sy))
                                        .testTag("idcard_front_slot"),
                                    onClick = {
                                        if (frontFace == null) onCaptureFront()
                                        else selectedFaceSlot = if (selectedFaceSlot == true) null else true
                                    }
                                )

                                // Back slot
                                val bSlot = previewLayout.backSlot
                                A4CardSlotPreview(
                                    label = stringResource(R.string.idcard_back_label),
                                    bitmap = backBmp,
                                    selected = selectedFaceSlot == false,
                                    modifier = Modifier
                                        .offset(
                                            x = sheetW * (bSlot.left * sx),
                                            y = sheetH * (bSlot.top * sy)
                                        )
                                        .width(sheetW * (bSlot.width * sx))
                                        .height(sheetH * (bSlot.height * sy))
                                        .testTag("idcard_back_slot"),
                                    onClick = {
                                        if (backFace == null) onCaptureBack()
                                        else selectedFaceSlot = if (selectedFaceSlot == false) null else false
                                    }
                                )

                                // Subtle spec footer on the A4 sheet itself
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "A4 · %.1f×%.1fmm (%.0f%%)",
                                        previewLayout.cardWidthMm,
                                        previewLayout.cardHeightMm,
                                        config.scalePercent
                                    ),
                                    color = Color(0xFF6B7280),
                                    fontSize = 9.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 5.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Clear sequential step status hint
                        val stepHintRes = when {
                            frontFace == null && backFace == null -> R.string.idcard_step_front_first_hint
                            frontFace != null && backFace == null -> R.string.idcard_saved_front_hint
                            frontFace == null && backFace != null -> R.string.idcard_saved_back_hint
                            else -> R.string.idcard_both_ready_hint
                        }
                        val stepHintColor = when {
                            frontFace != null && backFace != null -> Color(0xFF4ADE80)
                            frontFace != null && backFace == null -> Color(0xFF8FB0FF)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = stringResource(stepHintRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = stepHintColor,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp)
                                .testTag("idcard_step_hint")
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        // Quick actions when a face on the A4 preview is tapped
                        val selFront = selectedFaceSlot
                        if (selFront != null) {
                            val faceExists = if (selFront) frontFace != null else backFace != null
                            if (faceExists) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xFF1A2233),
                                    border = BorderStroke(1.dp, StudioPalette.Cobalt),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = stringResource(if (selFront) R.string.idcard_front_short else R.string.idcard_back_short),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF8FB0FF),
                                            modifier = Modifier.padding(horizontal = 8.dp)
                                        )
                                        TextButton(
                                            onClick = { if (selFront) onCaptureFront() else onCaptureBack() },
                                            modifier = Modifier.height(48.dp)
                                        ) {
                                            Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.action_retake))
                                        }
                                        TextButton(
                                            onClick = { onEditCorners(selFront) },
                                            modifier = Modifier.height(48.dp)
                                        ) {
                                            Icon(Icons.Outlined.Crop, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.action_adjust_corners))
                                        }
                                        TextButton(
                                            onClick = { onRotateFace(selFront) },
                                            modifier = Modifier.height(48.dp)
                                        ) {
                                            Icon(Icons.AutoMirrored.Outlined.RotateRight, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.pdf_rotate))
                                        }
                                        TextButton(
                                            onClick = {
                                                onDeleteFace(selFront)
                                                selectedFaceSlot = null
                                            },
                                            modifier = Modifier.height(48.dp)
                                        ) {
                                            Icon(Icons.Outlined.DeleteOutline, null, Modifier.size(16.dp), tint = Color(0xFFFF7A7A))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.idcard_remove_face), color = Color(0xFFFF7A7A))
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                            }
                        }

                        // Separate sequential capture buttons: Front -> Back
                        val frontCaptured = frontFace != null
                        val backCaptured = backFace != null
                        val highlightFront = !frontCaptured
                        val highlightBack = frontCaptured && !backCaptured
                        val doneGreen = Color(0xFF4ADE80)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (highlightFront) {
                                Button(
                                    onClick = onCaptureFront,
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = StudioPalette.Cobalt),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("idcard_capture_front_btn")
                                ) {
                                    Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.idcard_capture_front_btn),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onCaptureFront,
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    border = BorderStroke(1.dp, doneGreen.copy(alpha = 0.55f)),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("idcard_capture_front_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.CheckCircle,
                                        contentDescription = null,
                                        tint = doneGreen,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.idcard_front_short),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (highlightBack) {
                                Button(
                                    onClick = onCaptureBack,
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = StudioPalette.Cobalt),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("idcard_capture_back_btn")
                                ) {
                                    Icon(Icons.Outlined.PhotoCamera, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.idcard_capture_back_btn),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onCaptureBack,
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    border = BorderStroke(
                                        1.dp,
                                        if (backCaptured) doneGreen.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outline
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("idcard_capture_back_btn")
                                ) {
                                    Icon(
                                        imageVector = if (backCaptured) Icons.Outlined.CheckCircle else Icons.Outlined.PhotoCamera,
                                        contentDescription = null,
                                        tint = if (backCaptured) doneGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(
                                            if (backCaptured) R.string.idcard_back_short else R.string.idcard_capture_back_btn
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        // Secondary row: Gallery import & Swap front/back
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val target = when {
                                        frontFace == null && backFace == null -> 2
                                        frontFace == null -> 0
                                        backFace == null -> 1
                                        else -> 2
                                    }
                                    onPickPhotos(target)
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("idcard_gallery_btn")
                            ) {
                                Icon(Icons.Outlined.AddPhotoAlternate, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.idcard_pick_gallery_btn), maxLines = 1)
                            }
                            if (hasAnyFace) {
                                OutlinedButton(
                                    onClick = onSwapFaces,
                                    shape = RoundedCornerShape(14.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("idcard_swap_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.SwapVert,
                                        contentDescription = stringResource(R.string.idcard_swap_btn),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.idcard_swap_btn), maxLines = 1)
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Smart filter chips for both card faces
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                ScanFilterMode.ORIGINAL to R.string.filter_original,
                                ScanFilterMode.AUTO_CLEAN to R.string.filter_auto_clean,
                                ScanFilterMode.ENHANCED to R.string.filter_enhanced,
                                ScanFilterMode.SHARP_DOC to R.string.filter_sharp_doc,
                                ScanFilterMode.GRAYSCALE to R.string.filter_grayscale
                            ).forEach { (mode, labelRes) ->
                                val selected = config.filterMode == mode
                                Surface(
                                    modifier = Modifier
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            if (!selected) onConfigChange(config.copy(filterMode = mode), true)
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) StudioPalette.Cobalt else MaterialTheme.colorScheme.surfaceVariant,
                                    border = BorderStroke(1.dp, if (selected) StudioPalette.Cobalt else MaterialTheme.colorScheme.outline)
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 14.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = stringResource(labelRes),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Fine-tuning card (Border expand %, Scale %, Gap mm, Top margin mm)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.idcard_expand_label, config.borderExpandPercent),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    TextButton(
                                        onClick = {
                                            onConfigChange(
                                                IdCardA4Config(filterMode = config.filterMode),
                                                true
                                            )
                                        },
                                        modifier = Modifier.height(48.dp)
                                    ) {
                                        Icon(Icons.Outlined.RestartAlt, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.idcard_reset_btn))
                                    }
                                }
                                Slider(
                                    value = config.borderExpandPercent,
                                    onValueChange = { v ->
                                        val snapped = (v * 10f).roundToInt() / 10f
                                        onConfigChange(config.copy(borderExpandPercent = snapped), false)
                                    },
                                    onValueChangeFinished = {
                                        onConfigChange(config, true)
                                    },
                                    valueRange = 0f..5f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = StudioPalette.Cobalt,
                                        activeTrackColor = StudioPalette.Cobalt
                                    ),
                                    modifier = Modifier.testTag("idcard_expand_slider")
                                )

                                Text(
                                    text = stringResource(R.string.idcard_scale_label, config.scalePercent),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Slider(
                                    value = config.scalePercent,
                                    onValueChange = { v ->
                                        val snapped = v.roundToInt().toFloat()
                                        onConfigChange(config.copy(scalePercent = snapped), false)
                                    },
                                    valueRange = 80f..130f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = StudioPalette.Cobalt,
                                        activeTrackColor = StudioPalette.Cobalt
                                    ),
                                    modifier = Modifier.testTag("idcard_scale_slider")
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.idcard_gap_label, config.gapMm),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Slider(
                                            value = config.gapMm,
                                            onValueChange = { onConfigChange(config.copy(gapMm = it.roundToInt().toFloat()), false) },
                                            valueRange = 4f..30f
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.idcard_top_margin_label, config.topMarginMm),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Slider(
                                            value = config.topMarginMm,
                                            onValueChange = { onConfigChange(config.copy(topMarginMm = it.roundToInt().toFloat()), false) },
                                            valueRange = 10f..60f
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }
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
                    text = {
                        val count = (if (frontFace != null) 1 else 0) + (if (backFace != null) 1 else 0)
                        Text(stringResource(R.string.batch_discard_confirm_body, count))
                    },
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
private fun A4CardSlotPreview(
    label: String,
    bitmap: Bitmap?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .then(
                if (bitmap == null) {
                    Modifier.drawBehind {
                        drawRoundRect(
                            color = Color(0xFF9AA7B8),
                            cornerRadius = CornerRadius(6f, 6f),
                            style = Stroke(
                                width = 2.5f,
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                            )
                        )
                    }
                } else {
                    Modifier.border(
                        width = if (selected) 2.5.dp else 0.75.dp,
                        color = if (selected) StudioPalette.Cobalt else Color(0xFFB5BFC9),
                        shape = RoundedCornerShape(3.dp)
                    )
                }
            )
            .clip(RoundedCornerShape(3.dp))
            .background(if (bitmap == null) Color(0xFFF7F9FC) else Color.White)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = label,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Column(
                modifier = Modifier.fillMaxHeight().padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhotoCamera,
                    contentDescription = null,
                    tint = Color(0xFF8A99AD),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = label,
                    color = Color(0xFF7B8B9F),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 1
                )
            }
        }
    }
}
