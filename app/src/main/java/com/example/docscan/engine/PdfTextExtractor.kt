package com.example.docscan.engine

import com.example.docscan.model.PdfTextSpan
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin PDF text & bounding-box extractor supporting:
 * - Uncompressed & FlateDecode content streams
 * - PDF 1.5 compressed Object Streams (/Type /ObjStm)
 * - /ToUnicode CMap decoding (beginbfchar / beginbfrange)
 * - Text positioning operators (Tm, Td, TD, T*, TL, Tj, TJ, ', ")
 */
object PdfTextExtractor {

    private data class PdfObj(val header: String, val streamBytes: ByteArray?)

    fun extractPagesText(pdfBytes: ByteArray): List<List<PdfTextSpan>> {
        if (pdfBytes.size < 16) return emptyList()
        val latin = String(pdfBytes, StandardCharsets.ISO_8859_1)
        val objects = parseIndirectObjects(pdfBytes, latin)
        expandObjectStreams(objects)

        val pageRefs = collectOrderedPageObjects(objects)
        if (pageRefs.isEmpty()) {
            // Fallback: extract text from all standalone content streams in order
            val fallback = ArrayList<PdfTextSpan>()
            for ((_, obj) in objects) {
                val raw = obj.streamBytes ?: continue
                if (!obj.header.contains("/Type /ObjStm") && !obj.header.contains("/Subtype /Image")) {
                    val decoded = decodeStreamIfFlate(obj.header, raw)
                    fallback.addAll(parseContentStream(decoded, 612f, 792f, emptyMap()))
                }
            }
            return if (fallback.isEmpty()) emptyList() else listOf(fallback)
        }

        val cmaps = collectToUnicodeMaps(objects)
        return pageRefs.map { pageObj ->
            val mediaBox = parseBox(pageObj.header) ?: floatArrayOf(0f, 0f, 612f, 792f)
            val pageW = (mediaBox[2] - mediaBox[0]).coerceAtLeast(72f)
            val pageH = (mediaBox[3] - mediaBox[1]).coerceAtLeast(72f)
            val contentIds = parseContentRefs(pageObj.header)
            val spans = ArrayList<PdfTextSpan>()
            for (cid in contentIds) {
                val contentObj = objects[cid] ?: continue
                val raw = contentObj.streamBytes ?: continue
                val decoded = decodeStreamIfFlate(contentObj.header, raw)
                spans.addAll(parseContentStream(decoded, pageW, pageH, cmaps, mediaBox[0], mediaBox[1]))
            }
            spans
        }
    }

    fun searchSpanMatches(spans: List<PdfTextSpan>, query: String): List<PdfTextSpan> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return spans.filter { it.text.lowercase().contains(q) }
    }

    private fun parseIndirectObjects(pdfBytes: ByteArray, latin: String): MutableMap<Int, PdfObj> {
        val map = LinkedHashMap<Int, PdfObj>()
        val objRegex = Regex("""(\d+)\s+\d+\s+obj\b""")
        val matches = objRegex.findAll(latin).toList()

        for (i in matches.indices) {
            val m = matches[i]
            val id = m.groupValues[1].toIntOrNull() ?: continue
            val bodyStart = m.range.last + 1
            val nextStart = if (i + 1 < matches.size) matches[i + 1].range.first else latin.length
            val endObjIdx = latin.indexOf("endobj", bodyStart).let {
                if (it in bodyStart until nextStart) it else nextStart
            }
            val streamIdx = findStreamKeyword(latin, bodyStart, endObjIdx)
            if (streamIdx >= 0) {
                val header = latin.substring(bodyStart, streamIdx)
                var dataStart = streamIdx + 6
                if (dataStart < pdfBytes.size && pdfBytes[dataStart] == '\r'.code.toByte()) dataStart++
                if (dataStart < pdfBytes.size && pdfBytes[dataStart] == '\n'.code.toByte()) dataStart++
                val endStreamIdx = latin.lastIndexOf("endstream", endObjIdx)
                val dataEnd = if (endStreamIdx > dataStart) {
                    var e = endStreamIdx
                    if (e > dataStart && pdfBytes[e - 1] == '\n'.code.toByte()) e--
                    if (e > dataStart && pdfBytes[e - 1] == '\r'.code.toByte()) e--
                    e
                } else {
                    dataStart
                }
                val slice = if (dataEnd > dataStart) pdfBytes.copyOfRange(dataStart, dataEnd) else ByteArray(0)
                map[id] = PdfObj(header, slice)
            } else {
                map[id] = PdfObj(latin.substring(bodyStart, endObjIdx), null)
            }
        }
        return map
    }

    private fun findStreamKeyword(text: String, start: Int, end: Int): Int {
        var idx = start
        while (idx < end) {
            val found = text.indexOf("stream", idx)
            if (found < 0 || found >= end) return -1
            val beforeOk = found == start || text[found - 1].isWhitespace() || text[found - 1] == '>'
            val afterIdx = found + 6
            val afterOk = afterIdx < end && (text[afterIdx] == '\r' || text[afterIdx] == '\n')
            if (beforeOk && afterOk) return found
            idx = found + 6
        }
        return -1
    }

    private fun expandObjectStreams(objects: MutableMap<Int, PdfObj>) {
        val objStms = objects.values.filter { it.header.contains("/Type") && it.header.contains("/ObjStm") }
        for (stm in objStms) {
            val raw = stm.streamBytes ?: continue
            val decoded = decodeStreamIfFlate(stm.header, raw)
            if (decoded.isEmpty()) continue
            val n = Regex("""/N\s+(\d+)""").find(stm.header)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val first = Regex("""/First\s+(\d+)""").find(stm.header)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val text = String(decoded, StandardCharsets.ISO_8859_1)
            if (first > text.length) continue
            val tableTokens = text.substring(0, first).trim().split(Regex("""\s+"""))
            if (tableTokens.size < n * 2) continue
            for (i in 0 until n) {
                val objId = tableTokens[i * 2].toIntOrNull() ?: continue
                val offset = first + (tableTokens[i * 2 + 1].toIntOrNull() ?: continue)
                val nextOffset = if (i + 1 < n) {
                    first + (tableTokens[(i + 1) * 2 + 1].toIntOrNull() ?: text.length)
                } else {
                    text.length
                }
                if (offset in 0 until nextOffset && nextOffset <= text.length) {
                    objects.putIfAbsent(objId, PdfObj(text.substring(offset, nextOffset), null))
                }
            }
        }
    }

    private fun collectOrderedPageObjects(objects: Map<Int, PdfObj>): List<PdfObj> {
        val catalog = objects.values.firstOrNull { it.header.contains("/Type") && it.header.contains("/Catalog") }
        if (catalog != null) {
            val rootPagesId = Regex("""/Pages\s+(\d+)\s+\d+\s+R""").find(catalog.header)?.groupValues?.get(1)?.toIntOrNull()
            if (rootPagesId != null) {
                val ordered = ArrayList<PdfObj>()
                val visited = HashSet<Int>()
                fun walk(nodeId: Int) {
                    if (!visited.add(nodeId)) return
                    val node = objects[nodeId] ?: return
                    if (node.header.contains("/Kids")) {
                        val kidsMatch = Regex("""/Kids\s*\[([^\]]*)]""").find(node.header)
                        val kidsBlock = kidsMatch?.groupValues?.get(1).orEmpty()
                        for (m in Regex("""(\d+)\s+\d+\s+R""").findAll(kidsBlock)) {
                            m.groupValues[1].toIntOrNull()?.let { walk(it) }
                        }
                    } else if (node.header.contains("/Type") && node.header.contains("/Page")) {
                        ordered.add(node)
                    }
                }
                walk(rootPagesId)
                if (ordered.isNotEmpty()) return ordered
            }
        }
        return objects.entries
            .filter { (_, o) -> Regex("""/Type\s*/Page\b""").containsMatchIn(o.header) && !o.header.contains("/Pages") }
            .sortedBy { it.key }
            .map { it.value }
    }

    private fun parseContentRefs(pageHeader: String): List<Int> {
        val arrayMatch = Regex("""/Contents\s*\[([^\]]*)]""").find(pageHeader)
        if (arrayMatch != null) {
            return Regex("""(\d+)\s+\d+\s+R""").findAll(arrayMatch.groupValues[1])
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .toList()
        }
        val singleMatch = Regex("""/Contents\s+(\d+)\s+\d+\s+R""").find(pageHeader)
        val id = singleMatch?.groupValues?.get(1)?.toIntOrNull()
        return if (id != null) listOf(id) else emptyList()
    }

    private fun parseBox(header: String): FloatArray? {
        val m = Regex("""/(?:CropBox|MediaBox)\s*\[\s*([-\d.]+)\s+([-\d.]+)\s+([-\d.]+)\s+([-\d.]+)\s*]""")
            .find(header) ?: return null
        return floatArrayOf(
            m.groupValues[1].toFloatOrNull() ?: 0f,
            m.groupValues[2].toFloatOrNull() ?: 0f,
            m.groupValues[3].toFloatOrNull() ?: 612f,
            m.groupValues[4].toFloatOrNull() ?: 792f
        )
    }

    private fun collectToUnicodeMaps(objects: Map<Int, PdfObj>): Map<Int, String> {
        val cmap = HashMap<Int, String>()
        for (obj in objects.values) {
            val raw = obj.streamBytes ?: continue
            val decoded = decodeStreamIfFlate(obj.header, raw)
            if (decoded.isEmpty()) continue
            val text = String(decoded, StandardCharsets.ISO_8859_1)
            if (!text.contains("beginbfchar") && !text.contains("beginbfrange")) continue

            for (block in Regex("""beginbfchar(.*?)endbfchar""", RegexOption.DOT_MATCHES_ALL).findAll(text)) {
                for (pair in Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""").findAll(block.groupValues[1])) {
                    val code = pair.groupValues[1].toIntOrNull(16) ?: continue
                    val uni = decodeHexUtf16OrAscii(pair.groupValues[2])
                    cmap[code] = uni
                }
            }
            for (block in Regex("""beginbfrange(.*?)endbfrange""", RegexOption.DOT_MATCHES_ALL).findAll(text)) {
                for (triple in Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""").findAll(block.groupValues[1])) {
                    val start = triple.groupValues[1].toIntOrNull(16) ?: continue
                    val end = triple.groupValues[2].toIntOrNull(16) ?: continue
                    var target = triple.groupValues[3].toIntOrNull(16) ?: continue
                    if (end - start in 0..512) {
                        for (c in start..end) {
                            cmap[c] = target.toChar().toString()
                            target++
                        }
                    }
                }
            }
        }
        return cmap
    }

    private fun decodeHexUtf16OrAscii(hex: String): String {
        val clean = hex.trim()
        if (clean.length == 4) {
            val cp = clean.toIntOrNull(16) ?: return ""
            return cp.toChar().toString()
        }
        val sb = StringBuilder()
        var i = 0
        while (i + 3 < clean.length) {
            val cp = clean.substring(i, i + 4).toIntOrNull(16)
            if (cp != null && cp > 0) sb.append(cp.toChar())
            i += 4
        }
        if (sb.isNotEmpty()) return sb.toString()
        val single = clean.toIntOrNull(16) ?: return ""
        return single.toChar().toString()
    }

    private fun decodeStreamIfFlate(header: String, raw: ByteArray): ByteArray {
        if (!header.contains("/FlateDecode")) return raw
        return try {
            val inflater = Inflater()
            inflater.setInput(raw)
            val out = ByteArrayOutputStream(raw.size * 2)
            val buf = ByteArray(4096)
            var guard = 0
            while (!inflater.finished() && guard < 2000) {
                val count = inflater.inflate(buf)
                if (count <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, count)
                }
                guard++
            }
            inflater.end()
            out.toByteArray()
        } catch (_: Throwable) {
            ByteArray(0)
        }
    }

    private fun parseContentStream(
        bytes: ByteArray,
        pageW: Float,
        pageH: Float,
        cmap: Map<Int, String>,
        boxX0: Float = 0f,
        boxY0: Float = 0f
    ): List<PdfTextSpan> {
        if (bytes.isEmpty()) return emptyList()
        val s = String(bytes, StandardCharsets.ISO_8859_1)
        val spans = ArrayList<PdfTextSpan>()

        var inText = false
        var tx = 0f
        var ty = 0f
        var lineX = 0f
        var lineY = 0f
        var fontSize = 12f
        var leading = 14f

        val tokens = tokenizeContent(s)
        val operandStack = ArrayList<String>(12)

        for (tok in tokens) {
            when (tok) {
                "BT" -> {
                    inText = true
                    tx = 0f; ty = 0f; lineX = 0f; lineY = 0f
                    operandStack.clear()
                }
                "ET" -> {
                    inText = false
                    operandStack.clear()
                }
                "Tf" -> {
                    if (operandStack.size >= 2) {
                        fontSize = (operandStack.last().toFloatOrNull() ?: fontSize).coerceIn(4f, 96f)
                    }
                    operandStack.clear()
                }
                "TL" -> {
                    operandStack.lastOrNull()?.toFloatOrNull()?.let { leading = it }
                    operandStack.clear()
                }
                "Td", "TD" -> {
                    if (inText && operandStack.size >= 2) {
                        val dx = operandStack[operandStack.size - 2].toFloatOrNull() ?: 0f
                        val dy = operandStack.last().toFloatOrNull() ?: 0f
                        lineX += dx
                        lineY += dy
                        tx = lineX
                        ty = lineY
                        if (tok == "TD") leading = -dy
                    }
                    operandStack.clear()
                }
                "Tm" -> {
                    if (inText && operandStack.size >= 6) {
                        val a = operandStack[operandStack.size - 6].toFloatOrNull() ?: 1f
                        val e = operandStack[operandStack.size - 2].toFloatOrNull() ?: 0f
                        val f = operandStack.last().toFloatOrNull() ?: 0f
                        if (a > 1f) fontSize = a.coerceIn(4f, 96f)
                        lineX = e; lineY = f
                        tx = e; ty = f
                    }
                    operandStack.clear()
                }
                "T*" -> {
                    if (inText) {
                        lineY -= leading
                        tx = lineX
                        ty = lineY
                    }
                    operandStack.clear()
                }
                "Tj", "'", "\"" -> {
                    if (inText && operandStack.isNotEmpty()) {
                        if (tok == "'" || tok == "\"") {
                            lineY -= leading
                            tx = lineX
                            ty = lineY
                        }
                        val decoded = decodePdfStringToken(operandStack.last(), cmap)
                        if (decoded.isNotBlank()) {
                            addSpan(spans, decoded, tx, ty, fontSize, pageW, pageH, boxX0, boxY0)
                            tx += decoded.length * fontSize * 0.52f
                        }
                    }
                    operandStack.clear()
                }
                "TJ" -> {
                    if (inText && operandStack.isNotEmpty()) {
                        val sb = StringBuilder()
                        val rawArr = operandStack.last()
                        val innerTokens = tokenizeContent(rawArr.removePrefix("[").removeSuffix("]"))
                        for (itok in innerTokens) {
                            if (itok.startsWith("(") || itok.startsWith("<")) {
                                sb.append(decodePdfStringToken(itok, cmap))
                            } else {
                                val kerning = itok.toFloatOrNull()
                                if (kerning != null && kerning < -180f && sb.isNotEmpty() && sb.last() != ' ') {
                                    sb.append(' ')
                                }
                            }
                        }
                        val text = sb.toString()
                        if (text.isNotBlank()) {
                            addSpan(spans, text, tx, ty, fontSize, pageW, pageH, boxX0, boxY0)
                            tx += text.length * fontSize * 0.52f
                        }
                    }
                    operandStack.clear()
                }
                else -> {
                    if (isPdfOperator(tok)) {
                        operandStack.clear()
                    } else {
                        operandStack.add(tok)
                    }
                }
            }
        }
        return spans
    }

    private fun addSpan(
        out: MutableList<PdfTextSpan>,
        text: String,
        tx: Float,
        ty: Float,
        fontSize: Float,
        pageW: Float,
        pageH: Float,
        boxX0: Float,
        boxY0: Float
    ) {
        val estWidth = max(fontSize * 0.8f, text.length * fontSize * 0.52f)
        val x0 = ((tx - boxX0) / pageW).coerceIn(0f, 0.98f)
        val x1 = ((tx + estWidth - boxX0) / pageW).coerceIn(min(1f, x0 + 0.02f), 1f)
        // PDF origin is bottom-left; image/view origin is top-left
        val yBottom = 1f - ((ty - fontSize * 0.25f - boxY0) / pageH)
        val yTop = 1f - ((ty + fontSize * 0.95f - boxY0) / pageH)
        out.add(
            PdfTextSpan(
                text = text.trim(),
                left = x0,
                top = yTop.coerceIn(0f, 0.98f),
                right = x1,
                bottom = yBottom.coerceIn(min(1f, yTop.coerceIn(0f, 0.98f) + 0.015f), 1f)
            )
        )
    }

    private fun isPdfOperator(tok: String): Boolean {
        if (tok.isEmpty()) return false
        val c = tok[0]
        if (c == '(' || c == '<' || c == '[' || c == '/' || c.isDigit() || c == '-' || c == '+' || c == '.') {
            return false
        }
        return true
    }

    private fun tokenizeContent(s: String): List<String> {
        val list = ArrayList<String>()
        var i = 0
        val n = s.length
        while (i < n) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c == '%' -> {
                    while (i < n && s[i] != '\n' && s[i] != '\r') i++
                }
                c == '(' -> {
                    val start = i
                    var depth = 0
                    while (i < n) {
                        val ch = s[i]
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == '(') depth++
                        else if (ch == ')') {
                            depth--
                            if (depth == 0) {
                                i++
                                break
                            }
                        }
                        i++
                    }
                    list.add(s.substring(start, min(i, n)))
                }
                c == '<' -> {
                    if (i + 1 < n && s[i + 1] == '<') {
                        i += 2
                    } else {
                        val end = s.indexOf('>', i + 1)
                        val stop = if (end >= 0) end + 1 else n
                        list.add(s.substring(i, stop))
                        i = stop
                    }
                }
                c == '[' -> {
                    val start = i
                    var depth = 0
                    var inParen = false
                    while (i < n) {
                        val ch = s[i]
                        if (inParen) {
                            if (ch == '\\') {
                                i += 2
                                continue
                            }
                            if (ch == ')') inParen = false
                        } else {
                            if (ch == '(') inParen = true
                            else if (ch == '[') depth++
                            else if (ch == ']') {
                                depth--
                                if (depth == 0) {
                                    i++
                                    break
                                }
                            }
                        }
                        i++
                    }
                    list.add(s.substring(start, min(i, n)))
                }
                c == '\'' || c == '"' -> {
                    list.add(c.toString())
                    i++
                }
                else -> {
                    val start = i
                    while (i < n && !s[i].isWhitespace() && s[i] !in charArrayOf('(', ')', '<', '>', '[', ']', '%', '\'')) {
                        i++
                    }
                    if (i > start) list.add(s.substring(start, i)) else i++
                }
            }
        }
        return list
    }

    private fun decodePdfStringToken(tok: String, cmap: Map<Int, String>): String {
        if (tok.startsWith("(") && tok.endsWith(")") && tok.length >= 2) {
            val inner = tok.substring(1, tok.length - 1)
            val sb = StringBuilder(inner.length)
            var i = 0
            while (i < inner.length) {
                val c = inner[i]
                if (c == '\\' && i + 1 < inner.length) {
                    val nxt = inner[i + 1]
                    when (nxt) {
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'b', 'f' -> { i += 2 }
                        '(', ')', '\\' -> { sb.append(nxt); i += 2 }
                        in '0'..'7' -> {
                            var oct = 0
                            var k = 0
                            while (k < 3 && i + 1 + k < inner.length && inner[i + 1 + k] in '0'..'7') {
                                oct = oct * 8 + (inner[i + 1 + k] - '0')
                                k++
                            }
                            sb.append(cmap[oct] ?: oct.toChar().toString())
                            i += 1 + k
                        }
                        else -> { sb.append(nxt); i += 2 }
                    }
                } else {
                    val mapped = cmap[c.code]
                    if (mapped != null) sb.append(mapped) else sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        if (tok.startsWith("<") && tok.endsWith(">") && tok.length >= 2) {
            val hex = tok.substring(1, tok.length - 1).replace(Regex("""\s+"""), "")
            val sb = StringBuilder()
            if (cmap.isNotEmpty() && hex.length % 4 == 0) {
                var i = 0
                while (i + 3 < hex.length) {
                    val code = hex.substring(i, i + 4).toIntOrNull(16)
                    if (code != null) sb.append(cmap[code] ?: code.toChar().toString())
                    i += 4
                }
                return sb.toString()
            }
            var i = 0
            while (i + 1 < hex.length) {
                val code = hex.substring(i, i + 2).toIntOrNull(16)
                if (code != null) sb.append(cmap[code] ?: code.toChar().toString())
                i += 2
            }
            return sb.toString()
        }
        return ""
    }
}
