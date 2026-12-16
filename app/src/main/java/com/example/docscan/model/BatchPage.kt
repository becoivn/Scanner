package com.example.docscan.model

import com.example.docscan.engine.ScanFilterMode

data class BatchPage(
    val id: String,
    val rawImagePath: String,
    val processedImagePath: String,
    val quad: DocumentQuad?,
    val autoFlatten: Boolean = true,
    val forceA4: Boolean = true,
    val rotationDegrees: Int = 0,
    val filterMode: ScanFilterMode = ScanFilterMode.ENHANCED,
    val revision: Long = 1L
)
