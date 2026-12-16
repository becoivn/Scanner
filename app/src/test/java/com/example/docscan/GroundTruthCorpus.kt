package com.example.docscan

import com.example.docscan.model.DocumentQuad
import com.example.docscan.model.PointF2
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Clean unannotated ground-truth image corpus (PNG images with zero drawn overlays + manifest.json).
 * Supports loading external real-world photos added to `manifest.json` alongside realistic
 * camera-artifact test fixtures (chroma-only contrast, steep keystone, open book spine/curl,
 * inner printed table borders, ruled notebooks, glare, vignetting, occlusion, hard negatives).
 */
object GroundTruthCorpus {

    data class GroundTruthSample(
        val id: String,
        val imageFile: File,
        val category: String,
        val expectedQuad: DocumentQuad?, // null for hard negatives
        val description: String
    )

    data class YuvFrame(
        val width: Int,
        val height: Int,
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray,
        val uvRowStride: Int,
        val uvPixelStride: Int
    )

    fun resolveCorpusDir(): File {
        val candidates = listOf(
            File("src/test/resources/ground_truth"),
            File("app/src/test/resources/ground_truth")
        )
        return candidates.firstOrNull { it.parentFile?.exists() == true } ?: candidates.first()
    }

    fun ensureDefaultCorpusOnDisk(dir: File = resolveCorpusDir()): File {
        dir.mkdirs()
        val manifestFile = File(dir, "manifest.json")
        val specs = buildDefaultSpecs()
        if (manifestFile.exists()) {
            val existing = runCatching { loadSamples(dir) }.getOrNull()
            if (!existing.isNullOrEmpty() && existing.size >= specs.size && existing.all { it.imageFile.exists() }) {
                return dir
            }
        }
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"version\": 1,\n")
        sb.append("  \"notes\": \"Clean unannotated images (no drawn overlays) with [tl, tr, br, bl] ground-truth coordinates.\",\n")
        sb.append("  \"samples\": [\n")
        specs.forEachIndexed { idx, spec ->
            val file = File(dir, spec.filename)
            val img = spec.renderer()
            ImageIO.write(img, "png", file)

            sb.append("    {\n")
            sb.append("      \"id\": \"${escapeJson(spec.id)}\",\n")
            sb.append("      \"file\": \"${escapeJson(spec.filename)}\",\n")
            sb.append("      \"category\": \"${escapeJson(spec.category)}\",\n")
            sb.append("      \"description\": \"${escapeJson(spec.description)}\",\n")
            if (spec.quad != null) {
                val q = spec.quad.normalizedOrder()
                val pts = q.points().joinToString(", ") { "[${it.x}, ${it.y}]" }
                sb.append("      \"corners\": [$pts]\n")
            } else {
                sb.append("      \"corners\": null\n")
            }
            sb.append(if (idx == specs.lastIndex) "    }\n" else "    },\n")
        }
        sb.append("  ]\n")
        sb.append("}\n")
        manifestFile.writeText(sb.toString())
        return dir
    }

    fun loadSamples(dir: File = resolveCorpusDir()): List<GroundTruthSample> {
        val text = File(dir, "manifest.json").readText()
        val samplesIdx = text.indexOf("\"samples\"")
        if (samplesIdx < 0) return emptyList()
        val arrayStart = text.indexOf('[', samplesIdx)
        val arrayEnd = text.lastIndexOf(']')
        if (arrayStart < 0 || arrayEnd <= arrayStart) return emptyList()

        val body = text.substring(arrayStart + 1, arrayEnd)
        val objects = splitTopLevelObjects(body)
        val out = ArrayList<GroundTruthSample>(objects.size)
        for (objText in objects) {
            val id = extractJsonString(objText, "id") ?: continue
            val filename = extractJsonString(objText, "file") ?: continue
            val category = extractJsonString(objText, "category") ?: "general"
            val desc = extractJsonString(objText, "description") ?: ""
            val quad = extractCorners(objText)
            out.add(GroundTruthSample(id, File(dir, filename), category, quad, desc))
        }
        return out
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun splitTopLevelObjects(s: String): List<String> {
        val list = ArrayList<String>()
        var depth = 0
        var start = -1
        var inString = false
        var escape = false
        for (i in s.indices) {
            val ch = s[i]
            if (escape) {
                escape = false
                continue
            }
            if (ch == '\\' && inString) {
                escape = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (ch == '{') {
                if (depth == 0) start = i
                depth++
            } else if (ch == '}') {
                depth--
                if (depth == 0 && start >= 0) {
                    list.add(s.substring(start, i + 1))
                    start = -1
                }
            }
        }
        return list
    }

    private fun extractJsonString(obj: String, key: String): String? {
        val regex = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        return regex.find(obj)?.groupValues?.get(1)?.replace("\\\"", "\"")?.replace("\\\\", "\\")
    }

    private fun extractCorners(obj: String): DocumentQuad? {
        val nullCheck = Regex("\"corners\"\\s*:\\s*null")
        if (nullCheck.containsMatchIn(obj)) return null
        val keyIdx = obj.indexOf("\"corners\"")
        if (keyIdx < 0) return null
        val start = obj.indexOf('[', keyIdx)
        if (start < 0) return null
        var depth = 0
        var end = -1
        for (i in start until obj.length) {
            when (obj[i]) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
        }
        if (end < 0) return null
        val arrText = obj.substring(start, end + 1)
        val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(arrText).map { it.value.toFloat() }.toList()
        if (nums.size != 8) return null
        return DocumentQuad(
            tl = PointF2(nums[0], nums[1]),
            tr = PointF2(nums[2], nums[3]),
            br = PointF2(nums[4], nums[5]),
            bl = PointF2(nums[6], nums[7])
        ).normalizedOrder()
    }

    fun decodeImageToYuv420(file: File): YuvFrame {
        val img = ImageIO.read(file)
        val w = img.width
        val h = img.height
        val y = ByteArray(w * h)
        val uvw = (w + 1) / 2
        val uvh = (h + 1) / 2
        val u = ByteArray(uvw * uvh)
        val v = ByteArray(uvw * uvh)

        val rgb = IntArray(w * h)
        img.getRGB(0, 0, w, h, rgb, 0, w)

        for (py in 0 until h) {
            val row = py * w
            for (px in 0 until w) {
                val p = rgb[row + px]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val yv = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                y[row + px] = yv.coerceIn(0, 255).toByte()
            }
        }
        for (cy in 0 until uvh) {
            val py0 = cy * 2
            val py1 = min(h - 1, py0 + 1)
            for (cx in 0 until uvw) {
                val px0 = cx * 2
                val px1 = min(w - 1, px0 + 1)
                var sr = 0; var sg = 0; var sb = 0
                val ps = intArrayOf(
                    rgb[py0 * w + px0], rgb[py0 * w + px1],
                    rgb[py1 * w + px0], rgb[py1 * w + px1]
                )
                for (p in ps) {
                    sr += (p ushr 16) and 0xFF
                    sg += (p ushr 8) and 0xFF
                    sb += p and 0xFF
                }
                val r = sr shr 2; val g = sg shr 2; val b = sb shr 2
                val uv = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val vv = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                u[cy * uvw + cx] = uv.coerceIn(0, 255).toByte()
                v[cy * uvw + cx] = vv.coerceIn(0, 255).toByte()
            }
        }
        return YuvFrame(w, h, y, u, v, uvw, 1)
    }

    private data class Spec(
        val id: String,
        val filename: String,
        val category: String,
        val quad: DocumentQuad?,
        val description: String,
        val renderer: () -> BufferedImage
    )

    private fun buildDefaultSpecs(): List<Spec> {
        val w = 640
        val h = 480

        val q1 = rotatedRectQuad(320f, 240f, 236f, 308f, 11f)
        val q2 = DocumentQuad(PointF2(185f, 55f), PointF2(445f, 65f), PointF2(548f, 415f), PointF2(95f, 405f))
        val q3 = rotatedRectQuad(320f, 240f, 390f, 275f, 4f)
        val q4 = rotatedRectQuad(318f, 242f, 246f, 316f, -9f)
        val q5 = rotatedRectQuad(322f, 238f, 242f, 312f, 16f)
        val q6 = DocumentQuad(PointF2(158f, 76f), PointF2(468f, 84f), PointF2(486f, 402f), PointF2(142f, 396f))
        val q7 = rotatedRectQuad(320f, 240f, 240f, 310f, -15f)
        val q8 = rotatedRectQuad(320f, 240f, 236f, 304f, 13f)
        val q9 = DocumentQuad(PointF2(52f, 22f), PointF2(582f, 34f), PointF2(598f, 444f), PointF2(42f, 438f))
        val q10 = rotatedRectQuad(322f, 242f, 232f, 306f, 24f)
        val q11 = rotatedRectQuad(320f, 240f, 386f, 268f, -6f)
        val q12 = rotatedRectQuad(318f, 242f, 168f, 326f, 32f)

        return listOf(
            Spec(
                id = "GT01_chroma_cream_on_beige_wood",
                filename = "gt01_chroma_cream_on_beige_wood.png",
                category = "low_luma_contrast",
                quad = q1,
                description = "Cream paper with matching luma (~198) on warm beige wood desk (~194), separated primarily by color",
                renderer = {
                    renderDocumentRgb(
                        w, h, q1,
                        bgStyle = BgStyle.WARM_BEIGE_WOOD,
                        docColor = intArrayOf(202, 200, 192),
                        withText = true,
                        vignette = 0.14f,
                        blurPasses = 1,
                        seed = 101
                    )
                }
            ),
            Spec(
                id = "GT02_steep_perspective_keystone",
                filename = "gt02_steep_perspective_keystone.png",
                category = "steep_perspective",
                quad = q2,
                description = "Tilted phone camera angle causing ~36deg convergence between left and right sides",
                renderer = {
                    renderDocumentRgb(
                        w, h, q2,
                        bgStyle = BgStyle.DARK_MATTE,
                        docColor = intArrayOf(228, 226, 220),
                        withText = true,
                        vignette = 0.18f,
                        blurPasses = 1,
                        seed = 102
                    )
                }
            ),
            Spec(
                id = "GT03_open_book_spine_shadow",
                filename = "gt03_open_book_spine_shadow.png",
                category = "open_book",
                quad = q3,
                description = "Open 2-page book with strong vertical center spine crease and soft gutter shading",
                renderer = {
                    renderDocumentRgb(
                        w, h, q3,
                        bgStyle = BgStyle.DARK_WOOD,
                        docColor = intArrayOf(232, 227, 214),
                        withText = true,
                        openBookSpine = true,
                        vignette = 0.15f,
                        blurPasses = 1,
                        seed = 103
                    )
                }
            ),
            Spec(
                id = "GT04_inner_bold_table_border",
                filename = "gt04_inner_bold_table_border.png",
                category = "inner_border",
                quad = q4,
                description = "Printed black table box 14px inside light-gray desk paper edge; must lock outer paper edge",
                renderer = {
                    renderDocumentRgb(
                        w, h, q4,
                        bgStyle = BgStyle.LIGHT_GRAY_DESK,
                        docColor = intArrayOf(232, 232, 228),
                        withText = true,
                        innerBoxBorder = true,
                        vignette = 0.12f,
                        blurPasses = 1,
                        seed = 104
                    )
                }
            ),
            Spec(
                id = "GT05_dense_text_diagonal_shadow",
                filename = "gt05_dense_text_diagonal_shadow.png",
                category = "shadow_and_dense_text",
                quad = q5,
                description = "Dense printed text + harsh diagonal phone/hand shadow crossing bottom-right corner",
                renderer = {
                    renderDocumentRgb(
                        w, h, q5,
                        bgStyle = BgStyle.DARK_WOOD,
                        docColor = intArrayOf(226, 224, 218),
                        withText = true,
                        denseText = true,
                        diagonalShadow = true,
                        vignette = 0.16f,
                        blurPasses = 1,
                        seed = 105
                    )
                }
            ),
            Spec(
                id = "GT06_specular_glare_top_corner",
                filename = "gt06_specular_glare_top_corner.png",
                category = "glare",
                quad = q6,
                description = "Bright lamp glare hotspot washing out top-right corner contrast on light desk",
                renderer = {
                    renderDocumentRgb(
                        w, h, q6,
                        bgStyle = BgStyle.MEDIUM_SLATE,
                        docColor = intArrayOf(222, 222, 218),
                        withText = true,
                        specularGlare = true,
                        vignette = 0.14f,
                        blurPasses = 1,
                        seed = 106
                    )
                }
            ),
            Spec(
                id = "GT07_thumb_occlusion_blurry",
                filename = "gt07_thumb_occlusion_blurry.png",
                category = "occlusion_blur",
                quad = q7,
                description = "Thumb occluding ~30% of right edge with mild camera motion blur",
                renderer = {
                    renderDocumentRgb(
                        w, h, q7,
                        bgStyle = BgStyle.DARK_WOOD,
                        docColor = intArrayOf(224, 222, 216),
                        withText = true,
                        thumbOcclusion = true,
                        vignette = 0.15f,
                        blurPasses = 2,
                        seed = 107
                    )
                }
            ),
            Spec(
                id = "GT08_dark_book_cover_on_white_table",
                filename = "gt08_dark_book_cover_on_white_table.png",
                category = "inverted_polarity",
                quad = q8,
                description = "Dark navy book cover on bright white desk (inverted luma polarity)",
                renderer = {
                    renderDocumentRgb(
                        w, h, q8,
                        bgStyle = BgStyle.WHITE_DESK,
                        docColor = intArrayOf(42, 54, 78),
                        withText = false,
                        vignette = 0.12f,
                        blurPasses = 1,
                        seed = 108
                    )
                }
            ),
            Spec(
                id = "GT09_closeup_clipped_a4",
                filename = "gt09_closeup_clipped_a4.png",
                category = "closeup_a4",
                quad = q9,
                description = "Large close-up A4 sheet filling ~78% of frame near boundaries",
                renderer = {
                    renderDocumentRgb(
                        w, h, q9,
                        bgStyle = BgStyle.DARK_MATTE,
                        docColor = intArrayOf(226, 225, 220),
                        withText = true,
                        vignette = 0.16f,
                        blurPasses = 1,
                        seed = 109
                    )
                }
            ),
            Spec(
                id = "GT10_ruled_notebook_wood",
                filename = "gt10_ruled_notebook_wood.png",
                category = "ruled_notebook",
                quad = q10,
                description = "Ruled notebook sheet rotated 24deg with lines extending to edges on wood desk",
                renderer = {
                    renderDocumentRgb(
                        w, h, q10,
                        bgStyle = BgStyle.DARK_WOOD,
                        docColor = intArrayOf(234, 232, 224),
                        withText = true,
                        ruledLines = true,
                        vignette = 0.15f,
                        blurPasses = 1,
                        seed = 110
                    )
                }
            ),
            Spec(
                id = "GT11_open_book_curved_gutter",
                filename = "gt11_open_book_curved_gutter.png",
                category = "open_book_curved",
                quad = q11,
                description = "Open book spread with 8px curved page dip near center spine and gutter shading",
                renderer = {
                    renderDocumentRgb(
                        w, h, q11,
                        bgStyle = BgStyle.DARK_WOOD,
                        docColor = intArrayOf(230, 224, 210),
                        withText = true,
                        openBookSpine = true,
                        curvedSpineDipPx = 8f,
                        vignette = 0.15f,
                        blurPasses = 1,
                        seed = 111
                    )
                }
            ),
            Spec(
                id = "GT12_tilted_narrow_receipt",
                filename = "gt12_tilted_narrow_receipt.png",
                category = "narrow_receipt",
                quad = q12,
                description = "Narrow ~2:1 thermal receipt tilted 32deg on medium slate desk",
                renderer = {
                    renderDocumentRgb(
                        w, h, q12,
                        bgStyle = BgStyle.MEDIUM_SLATE,
                        docColor = intArrayOf(228, 230, 232),
                        withText = true,
                        vignette = 0.16f,
                        blurPasses = 1,
                        seed = 112
                    )
                }
            ),
            Spec(
                id = "NEG01_empty_wood_desk",
                filename = "neg01_empty_wood_desk.png",
                category = "hard_negative",
                quad = null,
                description = "Empty wood grain desk with subtle vignette",
                renderer = { renderNegativeRgb(w, h, BgStyle.DARK_WOOD, vignette = 0.18f, seed = 201) }
            ),
            Spec(
                id = "NEG02_keyboard_clutter",
                filename = "neg02_keyboard_clutter.png",
                category = "hard_negative",
                quad = null,
                description = "Keyboard grid pattern on dark desk",
                renderer = { renderNegativeRgb(w, h, BgStyle.KEYBOARD, vignette = 0.15f, seed = 202) }
            ),
            Spec(
                id = "NEG03_tiled_grout_grid",
                filename = "neg03_tiled_grout_grid.png",
                category = "hard_negative",
                quad = null,
                description = "Tiled table surface with dark grout lines",
                renderer = { renderNegativeRgb(w, h, BgStyle.TILED_GRID, vignette = 0.14f, seed = 203) }
            ),
            Spec(
                id = "NEG04_diagonal_shadow_empty",
                filename = "neg04_diagonal_shadow_empty.png",
                category = "hard_negative",
                quad = null,
                description = "Empty light desk with sharp cast diagonal shadow",
                renderer = { renderNegativeRgb(w, h, BgStyle.LIGHT_GRAY_DESK, diagonalShadow = true, vignette = 0.15f, seed = 204) }
            )
        )
    }

    private enum class BgStyle {
        DARK_MATTE,
        MEDIUM_SLATE,
        LIGHT_GRAY_DESK,
        WHITE_DESK,
        WARM_BEIGE_WOOD,
        DARK_WOOD,
        TILED_GRID,
        KEYBOARD
    }

    private fun rotatedRectQuad(cx: Float, cy: Float, rw: Float, rh: Float, angleDeg: Float): DocumentQuad {
        val rad = Math.toRadians(angleDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val hw = rw * 0.5f
        val hh = rh * 0.5f
        fun rot(lx: Float, ly: Float) = PointF2(cx + lx * c - ly * s, cy + lx * s + ly * c)
        return DocumentQuad(rot(-hw, -hh), rot(hw, -hh), rot(hw, hh), rot(-hw, hh)).normalizedOrder()
    }

    private fun renderDocumentRgb(
        w: Int,
        h: Int,
        quad: DocumentQuad,
        bgStyle: BgStyle,
        docColor: IntArray,
        withText: Boolean,
        denseText: Boolean = false,
        innerBoxBorder: Boolean = false,
        openBookSpine: Boolean = false,
        curvedSpineDipPx: Float = 0f,
        ruledLines: Boolean = false,
        diagonalShadow: Boolean = false,
        specularGlare: Boolean = false,
        thumbOcclusion: Boolean = false,
        vignette: Float = 0.14f,
        blurPasses: Int = 1,
        seed: Int = 1
    ): BufferedImage {
        val rBuf = FloatArray(w * h)
        val gBuf = FloatArray(w * h)
        val bBuf = FloatArray(w * h)
        fillBgRgb(w, h, rBuf, gBuf, bBuf, bgStyle, seed)

        val rng = Random(seed + 99)
        val pts = quad.points()
        val cx = pts.map { it.x }.average().toFloat()
        val cy = pts.map { it.y }.average().toFloat()

        // Compute quad local axes for text/lines/spine alignment
        val topMidX = (pts[0].x + pts[1].x) * 0.5f
        val topMidY = (pts[0].y + pts[1].y) * 0.5f
        val botMidX = (pts[3].x + pts[2].x) * 0.5f
        val botMidY = (pts[3].y + pts[2].y) * 0.5f
        val spineDx = botMidX - topMidX
        val spineDy = botMidY - topMidY
        val spineLen = hypot(spineDx, spineDy).coerceAtLeast(1f)
        val ux = (pts[1].x - pts[0].x)
        val uy = (pts[1].y - pts[0].y)
        val uLen = hypot(ux, uy).coerceAtLeast(1f)
        val ax = ux / uLen
        val ay = uy / uLen
        val bx = -ay
        val by = ax

        val halfSpanW = hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y) * 0.5f
        val halfSpanH = hypot(pts[3].x - pts[0].x, pts[3].y - pts[0].y) * 0.5f

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val lx = (x - cx) * ax + (y - cy) * ay
                val ly = (x - cx) * bx + (y - cy) * by
                var inside = pointInConvexQuad(x + 0.5f, y + 0.5f, pts)
                if (inside && curvedSpineDipPx > 0f) {
                    val gutterMask = exp(-(lx * lx) / (46f * 46f))
                    val allowedHalfH = halfSpanH - curvedSpineDipPx * gutterMask
                    if (abs(ly) > allowedHalfH) inside = false
                }
                if (inside) {
                    var dr = docColor[0].toFloat()
                    var dg = docColor[1].toFloat()
                    var db = docColor[2].toFloat()

                    val edgeDist = minEdgeDistance(x.toFloat(), y.toFloat(), pts)

                    if (openBookSpine) {
                        // Spine valley shading near center crease
                        val distSpine = abs((x - topMidX) * spineDy - (y - topMidY) * spineDx) / spineLen
                        val creaseShade = exp(-(distSpine * distSpine) / (18f * 18f)) * 0.34f
                        val gutterDark = exp(-(distSpine * distSpine) / (3.2f * 3.2f)) * 0.48f
                        val factor = 1f - creaseShade - gutterDark
                        dr *= factor; dg *= factor; db *= factor
                    }

                    if (ruledLines && abs((ly + 400f) % 18f) < 1.2f && edgeDist > 6f) {
                        dr -= 32f; dg -= 24f; db -= 10f
                    }

                    if (innerBoxBorder && edgeDist in 11f..15.5f) {
                        dr = 28f; dg = 28f; db = 32f
                    }

                    if (withText) {
                        val rowPeriod = if (denseText) 12f else 18f
                        val inTextLine = abs((ly + 500f) % rowPeriod) < (if (denseText) 4.2f else 3.8f)
                        val wordGap = abs((lx + 500f) % 52f) < 40f
                        val marginGate = if (innerBoxBorder) 22f else 18f
                        val notSpine = !openBookSpine || abs(lx) > 22f
                        if (inTextLine && wordGap && edgeDist > marginGate && notSpine) {
                            dr -= 95f; dg -= 95f; db -= 90f
                        }
                    }

                    val n = rng.nextInt(-4, 5).toFloat()
                    rBuf[idx] = dr + n
                    gBuf[idx] = dg + n
                    bBuf[idx] = db + n
                }

                if (diagonalShadow && (x * 0.65f + y * 0.85f) > 470f) {
                    rBuf[idx] *= 0.56f; gBuf[idx] *= 0.57f; bBuf[idx] *= 0.62f
                }

                if (specularGlare) {
                    val dGlare = hypot(x - 445f, y - 95f)
                    val glare = exp(-(dGlare * dGlare) / (68f * 68f)) * 95f
                    rBuf[idx] += glare; gBuf[idx] += glare; bBuf[idx] += glare
                }

                if (thumbOcclusion && x in 382..508 && y in 188..286) {
                    // Warm skin-tone thumb blob crossing right boundary
                    val dxT = (x - 455f) / 66f
                    val dyT = (y - 237f) / 48f
                    if (dxT * dxT + dyT * dyT <= 1f) {
                        rBuf[idx] = 178f; gBuf[idx] = 132f; bBuf[idx] = 108f
                    }
                }
            }
        }

        applyBlurAndVignette(w, h, rBuf, gBuf, bBuf, blurPasses, vignette, rng)
        return toBufferedImage(w, h, rBuf, gBuf, bBuf)
    }

    private fun renderNegativeRgb(
        w: Int,
        h: Int,
        bgStyle: BgStyle,
        diagonalShadow: Boolean = false,
        vignette: Float = 0.16f,
        seed: Int = 1
    ): BufferedImage {
        val rBuf = FloatArray(w * h)
        val gBuf = FloatArray(w * h)
        val bBuf = FloatArray(w * h)
        fillBgRgb(w, h, rBuf, gBuf, bBuf, bgStyle, seed)
        if (diagonalShadow) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    if (x * 0.65f + y * 0.85f > 420f) {
                        val idx = y * w + x
                        rBuf[idx] *= 0.56f; gBuf[idx] *= 0.57f; bBuf[idx] *= 0.60f
                    }
                }
            }
        }
        applyBlurAndVignette(w, h, rBuf, gBuf, bBuf, blurPasses = 1, vignette = vignette, rng = Random(seed))
        return toBufferedImage(w, h, rBuf, gBuf, bBuf)
    }

    private fun fillBgRgb(w: Int, h: Int, rBuf: FloatArray, gBuf: FloatArray, bBuf: FloatArray, style: BgStyle, seed: Int) {
        val rng = Random(seed)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val n = rng.nextInt(-3, 4).toFloat()
                when (style) {
                    BgStyle.DARK_MATTE -> {
                        rBuf[idx] = 52f + n; gBuf[idx] = 56f + n; bBuf[idx] = 62f + n
                    }
                    BgStyle.MEDIUM_SLATE -> {
                        rBuf[idx] = 108f + n; gBuf[idx] = 114f + n; bBuf[idx] = 122f + n
                    }
                    BgStyle.LIGHT_GRAY_DESK -> {
                        rBuf[idx] = 162f + n; gBuf[idx] = 164f + n; bBuf[idx] = 166f + n
                    }
                    BgStyle.WHITE_DESK -> {
                        rBuf[idx] = 232f + n; gBuf[idx] = 230f + n; bBuf[idx] = 224f + n
                    }
                    BgStyle.WARM_BEIGE_WOOD -> {
                        // Luma ~194 (close to cream paper ~200), distinct orange/brown chroma
                        val grain = (sin(y * 0.18 + sin(x * 0.025) * 2.2) * 8.0).toFloat()
                        rBuf[idx] = 226f + grain + n
                        gBuf[idx] = 186f + grain * 0.8f + n
                        bBuf[idx] = 132f + grain * 0.5f + n
                    }
                    BgStyle.DARK_WOOD -> {
                        val grain = (sin(y * 0.21 + sin(x * 0.03) * 2.5) * 12.0).toFloat()
                        rBuf[idx] = 122f + grain + n
                        gBuf[idx] = 88f + grain * 0.7f + n
                        bBuf[idx] = 62f + grain * 0.5f + n
                    }
                    BgStyle.TILED_GRID -> {
                        val grout = (x % 96 < 4) || (y % 96 < 4)
                        val base = if (grout) 66f else 118f
                        rBuf[idx] = base + n; gBuf[idx] = base + n; bBuf[idx] = base + n
                    }
                    BgStyle.KEYBOARD -> {
                        val key = (x in 76..564 && y in 118..362) && ((x % 34 in 3..29) && (y % 34 in 3..29))
                        val base = if (key) 44f else 98f
                        rBuf[idx] = base + n; gBuf[idx] = base + 2f + n; bBuf[idx] = base + 6f + n
                    }
                }
            }
        }
    }

    private fun applyBlurAndVignette(
        w: Int,
        h: Int,
        rBuf: FloatArray,
        gBuf: FloatArray,
        bBuf: FloatArray,
        blurPasses: Int,
        vignette: Float,
        rng: Random
    ) {
        repeat(blurPasses) {
            boxBlur3x3(w, h, rBuf)
            boxBlur3x3(w, h, gBuf)
            boxBlur3x3(w, h, bBuf)
        }
        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = hypot(cx, cy).coerceAtLeast(1f)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val rn = hypot(x - cx, y - cy) / maxR
                val vig = 1f - vignette * rn * rn
                val sensor = rng.nextInt(-2, 3).toFloat()
                rBuf[idx] = (rBuf[idx] * vig + sensor).coerceIn(0f, 255f)
                gBuf[idx] = (gBuf[idx] * vig + sensor).coerceIn(0f, 255f)
                bBuf[idx] = (bBuf[idx] * vig + sensor).coerceIn(0f, 255f)
            }
        }
    }

    private fun boxBlur3x3(w: Int, h: Int, buf: FloatArray) {
        val copy = buf.copyOf()
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                buf[i] = (
                    copy[i - w - 1] + 2f * copy[i - w] + copy[i - w + 1] +
                        2f * copy[i - 1] + 4f * copy[i] + 2f * copy[i + 1] +
                        copy[i + w - 1] + 2f * copy[i + w] + copy[i + w + 1]
                    ) / 16f
            }
        }
    }

    private fun toBufferedImage(w: Int, h: Int, rBuf: FloatArray, gBuf: FloatArray, bBuf: FloatArray): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val out = IntArray(w * h)
        for (i in out.indices) {
            val r = rBuf[i].roundToInt().coerceIn(0, 255)
            val g = gBuf[i].roundToInt().coerceIn(0, 255)
            val b = bBuf[i].roundToInt().coerceIn(0, 255)
            out[i] = (r shl 16) or (g shl 8) or b
        }
        img.setRGB(0, 0, w, h, out, 0, w)
        return img
    }

    private fun pointInConvexQuad(px: Float, py: Float, pts: List<PointF2>): Boolean {
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) and 3]
            val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
            if (cross >= 0f) pos++ else neg++
        }
        return pos == 4 || neg == 4
    }

    private fun minEdgeDistance(px: Float, py: Float, pts: List<PointF2>): Float {
        var best = Float.POSITIVE_INFINITY
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) and 3]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val d = abs(dx * (py - a.y) - dy * (px - a.x)) / len
            best = min(best, d)
        }
        return best
    }
}
