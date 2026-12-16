package com.example.docscan.model

enum class HighlightColor(val argb: Int) {
    YELLOW(0x72FFE033),
    GREEN(0x664CE89A),
    PINK(0x66FF76A8)
}

/**
 * Highlight rectangle normalized in [0f..1f] relative to the UNROTATED source page.
 * Storing in unrotated coordinates guarantees highlights stay anchored when rotating pages.
 */
data class PdfHighlight(
    val id: Long,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val colorArgb: Int
)

/** Extracted text span normalized in [0f..1f] relative to the unrotated source page. */
data class PdfTextSpan(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class PdfSearchMatch(
    val pageId: Long,
    val activePageIndex: Int,
    val span: PdfTextSpan
)

data class PdfPageState(
    val pageId: Long,
    val sourcePageIndex: Int,
    val rotationDegrees: Int = 0,
    val highlights: List<PdfHighlight> = emptyList()
)

sealed class PdfUndoAction {
    data class AddHighlight(val pageId: Long, val highlightId: Long) : PdfUndoAction()
    data class RotatePage(val pageId: Long, val previousRotation: Int) : PdfUndoAction()
    data class DeletePage(val deletedAtIndex: Int, val pageState: PdfPageState) : PdfUndoAction()
}

/**
 * Maps a point normalized in [0..1] of the rotated display view back to
 * [0..1] of the unrotated PDF source page.
 */
fun mapRotatedNormToSource(nx: Float, ny: Float, rotationDegrees: Int): Pair<Float, Float> {
    val rot = ((rotationDegrees % 360) + 360) % 360
    val x = nx.coerceIn(0f, 1f)
    val y = ny.coerceIn(0f, 1f)
    return when (rot) {
        90 -> y to (1f - x)
        180 -> (1f - x) to (1f - y)
        270 -> (1f - y) to x
        else -> x to y
    }
}

/** Maps an unrotated [0..1] rectangle into the rotated display coordinate space. */
fun mapSourceRectToRotated(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    rotationDegrees: Int
): FloatArray {
    val rot = ((rotationDegrees % 360) + 360) % 360
    return when (rot) {
        90 -> floatArrayOf(1f - bottom, left, 1f - top, right)
        180 -> floatArrayOf(1f - right, 1f - bottom, 1f - left, 1f - top)
        270 -> floatArrayOf(top, 1f - right, bottom, 1f - left)
        else -> floatArrayOf(left, top, right, bottom)
    }
}
