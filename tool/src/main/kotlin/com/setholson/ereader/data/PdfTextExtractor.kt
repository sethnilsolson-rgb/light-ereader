package com.setholson.ereader.data

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

@Serializable
enum class PdfExtractionMode(
    val shortLabel: String,
    val displayName: String,
    val description: String,
) {
    SMART_LAYOUT(
        shortLabel = "Smart",
        displayName = "Smart Layout",
        description = "Separates boxes, sidebars & columns in reading order",
    ),
    SINGLE_COLUMN(
        shortLabel = "Top-Down",
        displayName = "Top-to-Bottom",
        description = "Reads strictly top to bottom across full page width",
    ),
    STREAM_ORDER(
        shortLabel = "Original",
        displayName = "PDF Stream Order",
        description = "Follows the PDF's internal text order (fallback)",
    );

    companion object {
        fun fromName(name: String?): PdfExtractionMode =
            entries.firstOrNull { it.name == name } ?: SMART_LAYOUT
    }
}

@Serializable
data class CachedPdfTextBlock(
    val text: String,
    val isHeading: Boolean = false,
    val boldRanges: List<Int> = emptyList(),
)

@Serializable
data class CachedPdfTextPage(
    val pageIndex: Int,
    val blocks: List<CachedPdfTextBlock>,
    val hasImage: Boolean = false,
    val preferImageView: Boolean = false,
)

@Serializable
data class CachedPdfTextBook(
    val pageCount: Int,
    val pages: List<CachedPdfTextPage>,
    val extractorVersion: Int = 1,
    val modeName: String = PdfExtractionMode.SMART_LAYOUT.name,
)

sealed class PdfTextExtractionResult {
    data class Success(val book: CachedPdfTextBook) : PdfTextExtractionResult()
    data object Encrypted : PdfTextExtractionResult()
    data object NoTextFound : PdfTextExtractionResult()
    data class Error(val message: String) : PdfTextExtractionResult()
}

/**
 * Pure-Kotlin, zero-dependency PDF text extractor designed for LightOS.
 *
 * Supports:
 * - PDF 1.0–2.0 indirect objects, incremental updates, and PDF 1.5+ compressed `/ObjStm` object streams
 * - `/FlateDecode` (zlib + raw deflate fallback, plus PNG predictors), `/ASCIIHexDecode`, `/ASCII85Decode`
 * - `/Catalog` -> `/Pages` tree traversal with `/Resources` & `/Rotate` inheritance
 * - `/ToUnicode` CMap streams (`codespacerange`, `bfchar`, `bfrange`, 1-byte & 2-byte CID, UTF-16BE, ligatures)
 * - `/WinAnsiEncoding`, `/MacRomanEncoding`, `/StandardEncoding`, and `/Differences` glyph tables
 * - Real PDF glyph `/Widths` & CID `/W`+`/DW` metrics, bold/faux-bold heading detection, and image detection
 * - Full 2D affine matrix tracking (`cm`, `q`, `Q`, `Tm`, `Td`, `TD`, `T*`, `TL`, `Tc`, `Tw`, `Tz`, `Ts`, `Tr`,
 *   `Tj`, `TJ`, `'`, `"`, and Form XObject `/Do` with `/Matrix`), including flipped-Y & rotated pages
 * - Smart recursive XY-cut layout segmentation for callout boxes, sidebars, multi-column books,
 *   tables, and charts, plus Top-to-Bottom and PDF Stream Order fallback modes
 */
object PdfTextExtractor {

    const val EXTRACTOR_VERSION = 4

    private const val MAX_PDF_BYTES = 120 * 1024 * 1024 // 120 MB safety guard
    private const val MAX_DECOMPRESSED_STREAM_BYTES = 32 * 1024 * 1024

    fun extract(
        file: File,
        mode: PdfExtractionMode = PdfExtractionMode.SMART_LAYOUT,
        onProgress: (currentPage: Int, totalPages: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): PdfTextExtractionResult {
        if (!file.isFile) return PdfTextExtractionResult.Error("PDF file not found.")
        if (file.length() > MAX_PDF_BYTES) {
            return PdfTextExtractionResult.Error("PDF is too large for on-device text extraction.")
        }
        return extractBytes(file.readBytes(), mode, onProgress, isCancelled)
    }

    fun extractBytes(
        bytes: ByteArray,
        mode: PdfExtractionMode = PdfExtractionMode.SMART_LAYOUT,
        onProgress: (currentPage: Int, totalPages: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): PdfTextExtractionResult {
        return try {
            val doc = parseDocument(bytes)
            if (doc.isEncrypted) {
                return PdfTextExtractionResult.Encrypted
            }

            val pageNodes = doc.collectPages()
            if (pageNodes.isEmpty()) {
                return PdfTextExtractionResult.NoTextFound
            }

            val total = pageNodes.size
            val extractedPages = ArrayList<CachedPdfTextPage>(total)
            var totalAlphaNumChars = 0

            val fontCache = HashMap<Int, PdfFontDecoder>()

            for ((idx, pageNode) in pageNodes.withIndex()) {
                if (isCancelled()) {
                    return PdfTextExtractionResult.Error("Cancelled")
                }
                if (idx == 0 || idx == total - 1 || idx % 3 == 0) {
                    onProgress(idx + 1, total)
                }

                val pageData = extractPageData(doc, pageNode, fontCache, mode)
                var pageAlphaNum = 0
                for (b in pageData.blocks) {
                    pageAlphaNum += b.text.count { it.isLetterOrDigit() }
                }
                totalAlphaNumChars += pageAlphaNum
                val preferImage = pageData.blocks.isEmpty() ||
                    (pageData.hasImage && pageAlphaNum < 45 && pageData.blocks.size <= 2)
                extractedPages.add(
                    CachedPdfTextPage(
                        pageIndex = idx,
                        blocks = pageData.blocks,
                        hasImage = pageData.hasImage,
                        preferImageView = preferImage,
                    )
                )
            }

            val minAlphaNum = min(total * 2, 12).coerceAtLeast(3)
            if (totalAlphaNumChars < minAlphaNum) {
                return PdfTextExtractionResult.NoTextFound
            }

            PdfTextExtractionResult.Success(
                CachedPdfTextBook(
                    pageCount = total,
                    pages = extractedPages,
                    extractorVersion = EXTRACTOR_VERSION,
                    modeName = mode.name,
                )
            )
        } catch (t: Throwable) {
            PdfTextExtractionResult.Error(t.message ?: "Unable to extract text from this PDF.")
        }
    }

    // -------------------------------------------------------------------------
    // PDF Object Model & Parser
    // -------------------------------------------------------------------------

    private sealed class PdfVal {
        data object Null : PdfVal()
        data class Bool(val value: Boolean) : PdfVal()
        data class Num(val value: Double) : PdfVal() {
            val asInt: Int get() = value.toInt()
            val asFloat: Float get() = value.toFloat()
        }
        data class Str(val bytes: ByteArray) : PdfVal()
        data class Name(val name: String) : PdfVal()
        data class Arr(val items: List<PdfVal>) : PdfVal()
        data class Dict(val map: Map<String, PdfVal>) : PdfVal() {
            operator fun get(key: String): PdfVal? = map[key]
        }
        data class Ref(val objNum: Int, val gen: Int) : PdfVal()
        data class Stream(val dict: Dict, val rawBytes: ByteArray) : PdfVal()
    }

    private data class PageNode(
        val dict: PdfVal.Dict,
        val inheritedResources: PdfVal.Dict?,
        val rotationDegrees: Int = 0,
    )

    private class PdfDocument(
        val objects: MutableMap<Int, PdfVal>,
        val trailerDicts: List<PdfVal.Dict>,
        val isEncrypted: Boolean,
    ) {
        fun resolve(value: PdfVal?, depth: Int = 0): PdfVal? {
            if (value == null || depth > 12) return value
            return if (value is PdfVal.Ref) resolve(objects[value.objNum], depth + 1) else value
        }

        fun resolveDict(value: PdfVal?): PdfVal.Dict? = when (val r = resolve(value)) {
            is PdfVal.Dict -> r
            is PdfVal.Stream -> r.dict
            else -> null
        }

        fun resolveInt(value: PdfVal?): Int? = (resolve(value) as? PdfVal.Num)?.asInt

        fun resolveStreamBytes(value: PdfVal?): ByteArray? {
            val stream = resolve(value) as? PdfVal.Stream ?: return null
            return decodeStream(stream.rawBytes, stream.dict, this)
        }

        fun collectPages(): List<PageNode> {
            // Find Catalog from trailer /Root first, then fall back to scanning objects for /Type /Catalog
            var rootObj: PdfVal.Dict? = null
            for (tr in trailerDicts.asReversed()) {
                val root = resolveDict(tr["Root"])
                if (root != null) {
                    rootObj = root
                    break
                }
            }
            if (rootObj == null) {
                rootObj = objects.values.firstOrNull { v ->
                    val d = when (v) {
                        is PdfVal.Dict -> v
                        is PdfVal.Stream -> v.dict
                        else -> null
                    }
                    (d?.get("Type") as? PdfVal.Name)?.name == "Catalog"
                }?.let { resolveDict(it) }
            }

            val pagesRoot = resolveDict(rootObj?.get("Pages"))
            val result = ArrayList<PageNode>()
            val visited = HashSet<Int>()

            if (pagesRoot != null) {
                walkPagesTree(pagesRoot, null, 0, result, visited)
            }

            // Fallback if catalog/tree is unusual: collect all /Type /Page objects in object-number order
            if (result.isEmpty()) {
                for ((_, v) in objects.entries.sortedBy { it.key }) {
                    val d = v as? PdfVal.Dict ?: continue
                    if ((d["Type"] as? PdfVal.Name)?.name == "Page") {
                        val rot = ((resolveInt(d["Rotate"]) ?: 0) % 360 + 360) % 360
                        result.add(PageNode(d, null, rot))
                    }
                }
            }
            return result
        }

        private fun walkPagesTree(
            node: PdfVal.Dict,
            inheritedResources: PdfVal.Dict?,
            inheritedRotation: Int,
            out: MutableList<PageNode>,
            visited: MutableSet<Int>,
        ) {
            val res = resolveDict(node["Resources"]) ?: inheritedResources
            val rot = resolveInt(node["Rotate"])?.let { ((it % 360) + 360) % 360 } ?: inheritedRotation
            val typeName = (node["Type"] as? PdfVal.Name)?.name
            val kids = resolve(node["Kids"]) as? PdfVal.Arr

            if (typeName == "Page" || (kids == null && node["Contents"] != null)) {
                out.add(PageNode(node, res, rot))
                return
            }
            if (kids == null) return

            for (kidRef in kids.items) {
                if (kidRef is PdfVal.Ref) {
                    if (!visited.add(kidRef.objNum)) continue
                }
                val kidDict = resolveDict(kidRef) ?: continue
                walkPagesTree(kidDict, res, rot, out, visited)
            }
        }
    }

    private fun parseDocument(data: ByteArray): PdfDocument {
        val objects = HashMap<Int, PdfVal>()
        val trailers = ArrayList<PdfVal.Dict>()
        var encrypted = false

        val scanner = PdfByteScanner(data)
        val n = data.size

        // Pass 1: Scan top-level indirect objects & trailers cleanly (skipping stream payloads!)
        var pos = 0
        while (pos < n) {
            // Skip whitespace & comments
            pos = scanner.skipWsAndComments(pos)
            if (pos >= n) break

            // Check for "trailer" keyword
            if (scanner.matchKeyword(pos, "trailer")) {
                val afterTrailer = scanner.skipWsAndComments(pos + 7)
                if (afterTrailer + 1 < n && data[afterTrailer] == '<'.code.toByte() && data[afterTrailer + 1] == '<'.code.toByte()) {
                    val (valObj, nextPos) = scanner.parseValue(afterTrailer)
                    if (valObj is PdfVal.Dict) {
                        trailers.add(valObj)
                        if (valObj["Encrypt"] != null) encrypted = true
                    }
                    pos = max(nextPos, afterTrailer + 2)
                    continue
                }
            }

            // Try to match "<int> <int> obj" at start of token
            if (data[pos] in '0'.code.toByte()..'9'.code.toByte()) {
                val objHeader = scanner.tryParseObjHeader(pos)
                if (objHeader != null) {
                    val (objNum, bodyStart) = objHeader
                    val (parsedVal, afterVal) = scanner.parseValue(bodyStart)
                    var cur = scanner.skipWsAndComments(afterVal)

                    if (parsedVal is PdfVal.Dict && scanner.matchKeyword(cur, "stream")) {
                        // Stream payload starts immediately after \r\n or \n
                        var streamStart = cur + 6
                        if (streamStart < n && data[streamStart] == '\r'.code.toByte()) streamStart++
                        if (streamStart < n && data[streamStart] == '\n'.code.toByte()) streamStart++

                        val declaredLen = (parsedVal["Length"] as? PdfVal.Num)?.asInt
                        var streamEnd = -1
                        if (declaredLen != null && declaredLen >= 0 && streamStart + declaredLen <= n) {
                            val checkPos = scanner.skipLineBreaks(streamStart + declaredLen)
                            if (scanner.matchKeyword(checkPos, "endstream")) {
                                streamEnd = streamStart + declaredLen
                                cur = checkPos + 9
                            }
                        }
                        if (streamEnd < 0) {
                            val found = scanner.findKeyword(streamStart, "endstream")
                            if (found >= 0) {
                                streamEnd = found
                                // Trim single trailing CRLF or LF before endstream
                                if (streamEnd > streamStart && data[streamEnd - 1] == '\n'.code.toByte()) {
                                    streamEnd--
                                    if (streamEnd > streamStart && data[streamEnd - 1] == '\r'.code.toByte()) {
                                        streamEnd--
                                    }
                                }
                                cur = found + 9
                            } else {
                                streamEnd = n
                                cur = n
                            }
                        }

                        val rawBytes = if (streamEnd >= streamStart) {
                            data.copyOfRange(streamStart, streamEnd)
                        } else {
                            ByteArray(0)
                        }
                        val streamObj = PdfVal.Stream(parsedVal, rawBytes)
                        objects[objNum] = streamObj

                        // XRef streams also carry /Root and /Encrypt
                        if ((parsedVal["Type"] as? PdfVal.Name)?.name == "XRef") {
                            trailers.add(parsedVal)
                            if (parsedVal["Encrypt"] != null) encrypted = true
                        }
                    } else {
                        objects[objNum] = parsedVal
                    }

                    // Advance past endobj if right ahead
                    val afterObj = scanner.skipWsAndComments(cur)
                    pos = if (scanner.matchKeyword(afterObj, "endobj")) afterObj + 6 else max(cur, pos + 1)
                    continue
                }
            }

            // Advance to next token/line boundary
            pos = scanner.skipToNextToken(pos)
        }

        val doc = PdfDocument(objects, trailers, encrypted)
        if (encrypted) return doc

        // Pass 2: Unpack PDF 1.5+ compressed Object Streams (/Type /ObjStm)
        val objStms = objects.values.filterIsInstance<PdfVal.Stream>().filter {
            (it.dict["Type"] as? PdfVal.Name)?.name == "ObjStm"
        }
        for (stm in objStms) {
            val count = doc.resolveInt(stm.dict["N"]) ?: continue
            val firstOffset = doc.resolveInt(stm.dict["First"]) ?: continue
            val decoded = decodeStream(stm.rawBytes, stm.dict, doc) ?: continue
            if (firstOffset < 0 || firstOffset > decoded.size) continue

            val subScanner = PdfByteScanner(decoded)
            val entries = ArrayList<Pair<Int, Int>>(count)
            var hPos = 0
            for (i in 0 until count) {
                val (numVal, p1) = subScanner.parseValue(hPos)
                val (offVal, p2) = subScanner.parseValue(p1)
                if (numVal is PdfVal.Num && offVal is PdfVal.Num) {
                    entries.add(numVal.asInt to offVal.asInt)
                }
                hPos = p2
            }
            for ((embeddedNum, relOff) in entries) {
                val absOff = firstOffset + relOff
                if (absOff in 0 until decoded.size) {
                    val (embeddedVal, _) = subScanner.parseValue(absOff)
                    // Only fill if not overridden by a newer top-level object
                    objects.putIfAbsent(embeddedNum, embeddedVal)
                }
            }
        }

        return doc
    }

    // -------------------------------------------------------------------------
    // Low-Level Byte Scanner for PDF Syntax
    // -------------------------------------------------------------------------

    private class PdfByteScanner(val data: ByteArray) {
        val len: Int = data.size

        fun isWhitespace(b: Byte): Boolean = when (b.toInt() and 0xFF) {
            0, 9, 10, 12, 13, 32 -> true
            else -> false
        }

        fun isDelimiter(b: Byte): Boolean = when (b.toInt() and 0xFF) {
            '('.code, ')'.code, '<'.code, '>'.code, '['.code, ']'.code,
            '{'.code, '}'.code, '/'.code, '%'.code -> true
            else -> false
        }

        fun skipWsAndComments(start: Int): Int {
            var p = start
            while (p < len) {
                val b = data[p]
                if (isWhitespace(b)) {
                    p++
                } else if (b == '%'.code.toByte()) {
                    while (p < len && data[p] != '\n'.code.toByte() && data[p] != '\r'.code.toByte()) p++
                } else {
                    break
                }
            }
            return p
        }

        fun skipLineBreaks(start: Int): Int {
            var p = start
            while (p < len && (data[p] == '\r'.code.toByte() || data[p] == '\n'.code.toByte() || data[p] == ' '.code.toByte())) {
                p++
            }
            return p
        }

        fun skipToNextToken(start: Int): Int {
            var p = start
            if (p >= len) return len
            if (isDelimiter(data[p])) return p + 1
            while (p < len && !isWhitespace(data[p]) && !isDelimiter(data[p])) p++
            return p
        }

        fun matchKeyword(pos: Int, kw: String): Boolean {
            if (pos < 0 || pos + kw.length > len) return false
            for (i in kw.indices) {
                if ((data[pos + i].toInt() and 0xFF) != kw[i].code) return false
            }
            val end = pos + kw.length
            return end == len || isWhitespace(data[end]) || isDelimiter(data[end])
        }

        fun findKeyword(start: Int, kw: String): Int {
            val first = kw[0].code.toByte()
            val limit = len - kw.length
            var p = start
            while (p <= limit) {
                if (data[p] == first) {
                    var ok = true
                    for (i in 1 until kw.length) {
                        if (data[p + i] != kw[i].code.toByte()) {
                            ok = false
                            break
                        }
                    }
                    if (ok) {
                        val beforeOk = p == 0 || isWhitespace(data[p - 1]) || isDelimiter(data[p - 1])
                        val afterPos = p + kw.length
                        val afterOk = afterPos == len || isWhitespace(data[afterPos]) || isDelimiter(data[afterPos])
                        if (beforeOk && afterOk) return p
                    }
                }
                p++
            }
            return -1
        }

        fun tryParseObjHeader(start: Int): Pair<Int, Int>? {
            var p = start
            val numStart = p
            while (p < len && data[p] in '0'.code.toByte()..'9'.code.toByte()) p++
            if (p == numStart || p >= len || !isWhitespace(data[p])) return null
            val objNum = String(data, numStart, p - numStart, Charsets.ISO_8859_1).toIntOrNull() ?: return null

            p = skipWsAndComments(p)
            val genStart = p
            while (p < len && data[p] in '0'.code.toByte()..'9'.code.toByte()) p++
            if (p == genStart || p >= len || !isWhitespace(data[p])) return null

            p = skipWsAndComments(p)
            if (!matchKeyword(p, "obj")) return null
            return objNum to (p + 3)
        }

        fun parseValue(start: Int, depth: Int = 0): Pair<PdfVal, Int> {
            if (depth > 32) return PdfVal.Null to min(start + 1, len)
            val p = skipWsAndComments(start)
            if (p >= len) return PdfVal.Null to len

            val b = data[p].toInt() and 0xFF
            return when {
                // Dictionary << ... >>
                b == '<'.code && p + 1 < len && data[p + 1] == '<'.code.toByte() -> parseDict(p + 2, depth + 1)
                // Hex string < ... >
                b == '<'.code -> parseHexString(p + 1)
                // Literal string ( ... )
                b == '('.code -> parseLiteralString(p + 1)
                // Array [ ... ]
                b == '['.code -> parseArray(p + 1, depth + 1)
                // Name /...
                b == '/'.code -> parseName(p + 1)
                // Number or indirect Ref (N G R)
                b in '0'.code..'9'.code || b == '+'.code || b == '-'.code || b == '.'.code -> parseNumberOrRef(p)
                // Keywords: true, false, null
                matchKeyword(p, "true") -> PdfVal.Bool(true) to (p + 4)
                matchKeyword(p, "false") -> PdfVal.Bool(false) to (p + 5)
                matchKeyword(p, "null") -> PdfVal.Null to (p + 4)
                else -> {
                    val end = skipToNextToken(p)
                    val tok = String(data, p, end - p, Charsets.ISO_8859_1)
                    PdfVal.Name(tok) to end
                }
            }
        }

        private fun parseDict(start: Int, depth: Int): Pair<PdfVal.Dict, Int> {
            val map = LinkedHashMap<String, PdfVal>()
            var p = start
            while (p < len) {
                p = skipWsAndComments(p)
                if (p >= len) break
                if (data[p] == '>'.code.toByte() && p + 1 < len && data[p + 1] == '>'.code.toByte()) {
                    return PdfVal.Dict(map) to (p + 2)
                }
                if (data[p] != '/'.code.toByte()) {
                    p = skipToNextToken(p)
                    continue
                }
                val (keyVal, afterKey) = parseName(p + 1)
                val (valObj, afterVal) = parseValue(afterKey, depth + 1)
                map[keyVal.name] = valObj
                p = max(afterVal, afterKey)
            }
            return PdfVal.Dict(map) to p
        }

        private fun parseArray(start: Int, depth: Int): Pair<PdfVal.Arr, Int> {
            val items = ArrayList<PdfVal>()
            var p = start
            while (p < len) {
                p = skipWsAndComments(p)
                if (p >= len) break
                if (data[p] == ']'.code.toByte()) {
                    return PdfVal.Arr(items) to (p + 1)
                }
                val (item, nextP) = parseValue(p, depth + 1)
                items.add(item)
                p = max(nextP, p + 1)
            }
            return PdfVal.Arr(items) to p
        }

        private fun parseName(start: Int): Pair<PdfVal.Name, Int> {
            var p = start
            val sb = StringBuilder()
            while (p < len && !isWhitespace(data[p]) && !isDelimiter(data[p])) {
                if (data[p] == '#'.code.toByte() && p + 2 < len) {
                    val h1 = hexDigit(data[p + 1])
                    val h2 = hexDigit(data[p + 2])
                    if (h1 >= 0 && h2 >= 0) {
                        sb.append(((h1 shl 4) or h2).toChar())
                        p += 3
                        continue
                    }
                }
                sb.append((data[p].toInt() and 0xFF).toChar())
                p++
            }
            return PdfVal.Name(sb.toString()) to p
        }

        fun parseLiteralString(start: Int): Pair<PdfVal.Str, Int> {
            val out = ByteArrayOutputStream()
            var p = start
            var parenDepth = 1
            while (p < len && parenDepth > 0) {
                val c = data[p].toInt() and 0xFF
                when (c) {
                    '('.code -> {
                        parenDepth++
                        out.write(c)
                        p++
                    }
                    ')'.code -> {
                        parenDepth--
                        if (parenDepth > 0) out.write(c)
                        p++
                    }
                    '\\'.code -> {
                        p++
                        if (p >= len) break
                        val esc = data[p].toInt() and 0xFF
                        when (esc) {
                            'n'.code -> { out.write('\n'.code); p++ }
                            'r'.code -> { out.write('\r'.code); p++ }
                            't'.code -> { out.write('\t'.code); p++ }
                            'b'.code -> { out.write('\b'.code); p++ }
                            'f'.code -> { out.write(12); p++ }
                            '\r'.code -> {
                                p++
                                if (p < len && data[p] == '\n'.code.toByte()) p++
                            }
                            '\n'.code -> { p++ }
                            in '0'.code..'7'.code -> {
                                var oct = esc - '0'.code
                                p++
                                var digits = 1
                                while (digits < 3 && p < len) {
                                    val d = data[p].toInt() and 0xFF
                                    if (d in '0'.code..'7'.code) {
                                        oct = (oct shl 3) or (d - '0'.code)
                                        p++
                                        digits++
                                    } else break
                                }
                                out.write(oct and 0xFF)
                            }
                            else -> { out.write(esc); p++ }
                        }
                    }
                    '\r'.code -> {
                        out.write('\n'.code)
                        p++
                        if (p < len && data[p] == '\n'.code.toByte()) p++
                    }
                    else -> {
                        out.write(c)
                        p++
                    }
                }
            }
            return PdfVal.Str(out.toByteArray()) to p
        }

        fun parseHexString(start: Int): Pair<PdfVal.Str, Int> {
            val out = ByteArrayOutputStream()
            var p = start
            var hi = -1
            while (p < len) {
                val b = data[p]
                p++
                if (b == '>'.code.toByte()) break
                val d = hexDigit(b)
                if (d < 0) continue
                if (hi < 0) {
                    hi = d
                } else {
                    out.write((hi shl 4) or d)
                    hi = -1
                }
            }
            if (hi >= 0) out.write(hi shl 4)
            return PdfVal.Str(out.toByteArray()) to p
        }

        private fun parseNumberOrRef(start: Int): Pair<PdfVal, Int> {
            val (num1, p1) = readNumber(start)
            // Check if followed by "<int> R"
            if (num1 == num1.toInt().toDouble() && num1 >= 0) {
                val q1 = skipWsAndComments(p1)
                if (q1 < len && data[q1] in '0'.code.toByte()..'9'.code.toByte()) {
                    val (num2, p2) = readNumber(q1)
                    if (num2 == num2.toInt().toDouble() && num2 >= 0) {
                        val q2 = skipWsAndComments(p2)
                        if (matchKeyword(q2, "R")) {
                            return PdfVal.Ref(num1.toInt(), num2.toInt()) to (q2 + 1)
                        }
                    }
                }
            }
            return PdfVal.Num(num1) to p1
        }

        private fun readNumber(start: Int): Pair<Double, Int> {
            var p = start
            while (p < len && !isWhitespace(data[p]) && !isDelimiter(data[p])) p++
            val s = String(data, start, p - start, Charsets.ISO_8859_1)
            return (s.toDoubleOrNull() ?: 0.0) to p
        }
    }

    private fun hexDigit(b: Byte): Int = when (val c = b.toInt() and 0xFF) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    // -------------------------------------------------------------------------
    // Stream Filters (FlateDecode, PNG Predictor, ASCIIHex, ASCII85)
    // -------------------------------------------------------------------------

    private fun decodeStream(raw: ByteArray, dict: PdfVal.Dict, doc: PdfDocument): ByteArray? {
        val filterVal = doc.resolve(dict["Filter"])
        val filters = when (filterVal) {
            is PdfVal.Name -> listOf(filterVal.name)
            is PdfVal.Arr -> filterVal.items.mapNotNull { (doc.resolve(it) as? PdfVal.Name)?.name }
            else -> emptyList()
        }
        val parmsVal = doc.resolve(dict["DecodeParms"])
        val parmsList: List<PdfVal.Dict?> = when (parmsVal) {
            is PdfVal.Dict -> listOf(parmsVal)
            is PdfVal.Arr -> parmsVal.items.map { doc.resolveDict(it) }
            else -> emptyList()
        }

        var current = raw
        for ((idx, filter) in filters.withIndex()) {
            val parms = parmsList.getOrNull(idx)
            current = when (filter) {
                "FlateDecode", "Fl" -> {
                    val inflated = inflateBytes(current) ?: return null
                    applyPredictorIfNeeded(inflated, parms, doc)
                }
                "ASCIIHexDecode", "AHx" -> decodeAsciiHex(current)
                "ASCII85Decode", "A85" -> decodeAscii85(current)
                else -> return null // Unsupported image/binary filter
            }
        }
        return current
    }

    private fun inflateBytes(input: ByteArray): ByteArray? {
        return tryInflate(input, nowrap = false) ?: tryInflate(input, nowrap = true)
    }

    private fun tryInflate(input: ByteArray, nowrap: Boolean): ByteArray? {
        val inflater = Inflater(nowrap)
        return try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(min(input.size * 3, 65536))
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count > 0) {
                    total += count
                    if (total > MAX_DECOMPRESSED_STREAM_BYTES) return null
                    out.write(buf, 0, count)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
            }
            if (total == 0 && input.isNotEmpty()) null else out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun applyPredictorIfNeeded(data: ByteArray, parms: PdfVal.Dict?, doc: PdfDocument): ByteArray {
        if (parms == null) return data
        val predictor = doc.resolveInt(parms["Predictor"]) ?: 1
        if (predictor < 10) return data // Only PNG predictors (10..15) apply to XRef/ObjStm

        val columns = (doc.resolveInt(parms["Columns"]) ?: 1).coerceAtLeast(1)
        val colors = (doc.resolveInt(parms["Colors"]) ?: 1).coerceAtLeast(1)
        val bpc = (doc.resolveInt(parms["BitsPerComponent"]) ?: 8).coerceAtLeast(1)
        val bpp = max(1, (colors * bpc + 7) / 8)
        val rowBytes = (columns * colors * bpc + 7) / 8
        val stride = rowBytes + 1
        if (rowBytes <= 0 || data.size < stride) return data

        val rows = data.size / stride
        val out = ByteArray(rows * rowBytes)
        var prevRow = ByteArray(rowBytes)

        for (r in 0 until rows) {
            val srcOff = r * stride
            val filterType = data[srcOff].toInt() and 0xFF
            val curRow = ByteArray(rowBytes)
            for (i in 0 until rowBytes) {
                val raw = data[srcOff + 1 + i].toInt() and 0xFF
                val left = if (i >= bpp) curRow[i - bpp].toInt() and 0xFF else 0
                val up = prevRow[i].toInt() and 0xFF
                val upLeft = if (i >= bpp) prevRow[i - bpp].toInt() and 0xFF else 0
                val decoded = when (filterType) {
                    0 -> raw
                    1 -> (raw + left) and 0xFF
                    2 -> (raw + up) and 0xFF
                    3 -> (raw + ((left + up) ushr 1)) and 0xFF
                    4 -> (raw + paethPredictor(left, up, upLeft)) and 0xFF
                    else -> raw
                }
                curRow[i] = decoded.toByte()
            }
            System.arraycopy(curRow, 0, out, r * rowBytes, rowBytes)
            prevRow = curRow
        }
        return out
    }

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun decodeAsciiHex(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var hi = -1
        for (b in input) {
            if (b == '>'.code.toByte()) break
            val d = hexDigit(b)
            if (d < 0) continue
            if (hi < 0) hi = d else {
                out.write((hi shl 4) or d)
                hi = -1
            }
        }
        if (hi >= 0) out.write(hi shl 4)
        return out.toByteArray()
    }

    private fun decodeAscii85(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val group = IntArray(5)
        var count = 0
        var i = 0
        while (i < input.size) {
            val c = input[i].toInt() and 0xFF
            i++
            if (c <= 32) continue
            if (c == '~'.code) break
            if (c == 'z'.code && count == 0) {
                out.write(0); out.write(0); out.write(0); out.write(0)
                continue
            }
            if (c in 33..117) {
                group[count++] = c - 33
                if (count == 5) {
                    var v = 0L
                    for (k in 0 until 5) v = v * 85L + group[k]
                    out.write(((v shr 24) and 0xFF).toInt())
                    out.write(((v shr 16) and 0xFF).toInt())
                    out.write(((v shr 8) and 0xFF).toInt())
                    out.write((v and 0xFF).toInt())
                    count = 0
                }
            }
        }
        if (count > 1) {
            for (k in count until 5) group[k] = 84
            var v = 0L
            for (k in 0 until 5) v = v * 85L + group[k]
            for (b in 0 until count - 1) {
                out.write(((v shr (24 - b * 8)) and 0xFF).toInt())
            }
        }
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // Font Unicode Decoding (/ToUnicode CMap + /Encoding + /Differences)
    // -------------------------------------------------------------------------

    private data class DecodedTextRun(
        val text: String,
        val width1000: Float,
        val usedExactWidths: Boolean,
        val charCount: Int,
        val spaceCount: Int,
    )

    private class PdfFontDecoder(
        private val cmap1Byte: Map<Int, String>?,
        private val cmap2Byte: Map<Int, String>?,
        private val prefers2Byte: Boolean,
        private val singleByteTable: Array<String>,
        val isBold: Boolean = false,
        val spaceWidth1000: Float = 278f,
        private val widths1Byte: FloatArray? = null,
        private val firstChar: Int = 0,
        private val widths2Byte: Map<Int, Float>? = null,
        private val defaultCidWidth: Float? = null,
    ) {
        private fun lookup1ByteWidth(code: Int): Float? {
            val wArr = widths1Byte ?: return null
            val idx = code - firstChar
            if (idx !in wArr.indices) return null
            val w = wArr[idx]
            return if (w > 0f) w else null
        }

        private fun lookup2ByteWidth(code: Int): Float? {
            widths2Byte?.get(code)?.let { if (it > 0f) return it }
            return defaultCidWidth?.takeIf { it > 0f }
        }

        fun decodeWithWidth(raw: ByteArray): DecodedTextRun {
            if (raw.isEmpty()) return DecodedTextRun("", 0f, false, 0, 0)
            val sb = StringBuilder(raw.size)
            var widthSum = 0f
            var exactCount = 0
            var totalCodes = 0
            var spaceCount = 0

            fun appendPiece(piece: String, explicitWidth: Float?) {
                sb.append(piece)
                totalCodes++
                if (piece == " ") spaceCount++
                if (explicitWidth != null) {
                    widthSum += explicitWidth
                    exactCount++
                } else {
                    widthSum += estimateStringWidth1000(piece)
                }
            }

            if (prefers2Byte && cmap2Byte != null && raw.size >= 2) {
                var i = 0
                while (i + 1 < raw.size) {
                    val code2 = ((raw[i].toInt() and 0xFF) shl 8) or (raw[i + 1].toInt() and 0xFF)
                    val mapped = cmap2Byte[code2]
                    if (mapped != null) {
                        appendPiece(mapped, lookup2ByteWidth(code2))
                        i += 2
                    } else {
                        val b1 = raw[i].toInt() and 0xFF
                        val mapped1 = cmap1Byte?.get(b1)
                        if (mapped1 != null) {
                            appendPiece(mapped1, lookup1ByteWidth(b1))
                            i++
                        } else {
                            if (code2 in 0x20..0x7E) {
                                appendPiece(code2.toChar().toString(), lookup2ByteWidth(code2))
                            }
                            i += 2
                        }
                    }
                }
                if (i < raw.size) {
                    val b = raw[i].toInt() and 0xFF
                    val piece = cmap1Byte?.get(b) ?: singleByteTable[b]
                    if (piece.isNotEmpty()) appendPiece(piece, lookup1ByteWidth(b))
                }
                return DecodedTextRun(
                    text = normalizeLigatures(sb.toString()),
                    width1000 = widthSum,
                    usedExactWidths = totalCodes > 0 && exactCount * 2 >= totalCodes,
                    charCount = totalCodes,
                    spaceCount = spaceCount,
                )
            }

            if (cmap2Byte != null && cmap2Byte.isNotEmpty() && cmap1Byte.isNullOrEmpty() && raw.size % 2 == 0) {
                var i = 0
                while (i + 1 < raw.size) {
                    val code2 = ((raw[i].toInt() and 0xFF) shl 8) or (raw[i + 1].toInt() and 0xFF)
                    val mapped = cmap2Byte[code2]
                    if (mapped != null) {
                        appendPiece(mapped, lookup2ByteWidth(code2))
                    } else if (code2 in 0x20..0x7E) {
                        appendPiece(code2.toChar().toString(), lookup2ByteWidth(code2))
                    }
                    i += 2
                }
                return DecodedTextRun(
                    text = normalizeLigatures(sb.toString()),
                    width1000 = widthSum,
                    usedExactWidths = totalCodes > 0 && exactCount * 2 >= totalCodes,
                    charCount = totalCodes,
                    spaceCount = spaceCount,
                )
            }

            // Single-byte decoding (ToUnicode 1-byte -> Encoding + Differences -> WinAnsi fallback)
            for (byte in raw) {
                val code = byte.toInt() and 0xFF
                val piece = cmap1Byte?.get(code) ?: singleByteTable[code]
                if (piece.isNotEmpty()) {
                    appendPiece(piece, lookup1ByteWidth(code))
                }
            }
            return DecodedTextRun(
                text = normalizeLigatures(sb.toString()),
                width1000 = widthSum,
                usedExactWidths = totalCodes > 0 && exactCount * 2 >= totalCodes,
                charCount = totalCodes,
                spaceCount = spaceCount,
            )
        }

        fun decode(raw: ByteArray): String = decodeWithWidth(raw).text
    }

    private fun isBoldFontName(rawName: String?): Boolean {
        if (rawName.isNullOrBlank()) return false
        val name = rawName.substringAfter('+').lowercase()
        if (name.contains("bold") || name.contains("heavy") || name.contains("black") ||
            name.contains("demi") || name.contains("semibold") || name.contains("semi-bold") ||
            name.contains("extrabold") || name.contains("ultrabold") || name.contains("strong")
        ) {
            return true
        }
        return Regex("""(?:[-_,](?:bd|b|blk|hvy|sb|db))(?:$|[-_,])""").containsMatchIn(name)
    }

    private fun isBoldFromFontDescriptor(doc: PdfDocument, descriptorVal: PdfVal?): Boolean {
        val desc = doc.resolveDict(descriptorVal) ?: return false
        val fontName = (desc["FontName"] as? PdfVal.Name)?.name
        if (isBoldFontName(fontName)) return true
        val weight = doc.resolveInt(desc["FontWeight"])
        if (weight != null && weight >= 600) return true
        val flags = doc.resolveInt(desc["Flags"]) ?: 0
        // PDF Spec ISO 32000-1 Table 123: Bit 19 (1 << 18 = 0x40000) is ForceBold
        return (flags and 0x40000) != 0
    }

    private fun parseCidWidths(doc: PdfDocument, wVal: PdfVal?): Map<Int, Float>? {
        val arr = doc.resolve(wVal) as? PdfVal.Arr ?: return null
        if (arr.items.isEmpty()) return null
        val out = HashMap<Int, Float>()
        var i = 0
        while (i + 1 < arr.items.size) {
            val firstCid = doc.resolveInt(arr.items[i])
            if (firstCid == null) {
                i++
                continue
            }
            val next = doc.resolve(arr.items[i + 1])
            when (next) {
                is PdfVal.Arr -> {
                    for ((offset, wItem) in next.items.withIndex()) {
                        val w = (doc.resolve(wItem) as? PdfVal.Num)?.asFloat
                        if (w != null && w > 0f) out[firstCid + offset] = w
                    }
                    i += 2
                }
                is PdfVal.Num -> {
                    if (i + 2 < arr.items.size) {
                        val lastCid = next.asInt
                        val w = (doc.resolve(arr.items[i + 2]) as? PdfVal.Num)?.asFloat
                        if (w != null && w > 0f && lastCid >= firstCid && (lastCid - firstCid) <= 4096) {
                            for (cid in firstCid..lastCid) {
                                out[cid] = w
                            }
                        }
                        i += 3
                    } else {
                        break
                    }
                }
                else -> i += 2
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun buildFontDecoder(doc: PdfDocument, fontRefOrDict: PdfVal?, cache: MutableMap<Int, PdfFontDecoder>): PdfFontDecoder {
        if (fontRefOrDict is PdfVal.Ref) {
            cache[fontRefOrDict.objNum]?.let { return it }
        }
        val fontDict = doc.resolveDict(fontRefOrDict)
            ?: return PdfFontDecoder(null, null, false, WIN_ANSI_TABLE)

        val subtype = (fontDict["Subtype"] as? PdfVal.Name)?.name
        val encodingVal = doc.resolve(fontDict["Encoding"])
        val isIdentityCid = subtype == "Type0" ||
            (encodingVal as? PdfVal.Name)?.name?.startsWith("Identity") == true

        // 1. Parse /ToUnicode CMap if present
        var cmap1: MutableMap<Int, String>? = null
        var cmap2: MutableMap<Int, String>? = null
        var prefers2Byte = isIdentityCid

        val toUnicodeBytes = doc.resolveStreamBytes(fontDict["ToUnicode"])
        if (toUnicodeBytes != null && toUnicodeBytes.isNotEmpty()) {
            val parsedCmap = parseToUnicodeCMap(toUnicodeBytes)
            cmap1 = parsedCmap.map1Byte
            cmap2 = parsedCmap.map2Byte
            if (parsedCmap.has2ByteRange || (cmap2.isNotEmpty() && cmap1.isEmpty())) {
                prefers2Byte = true
            } else if (cmap1.isNotEmpty() && cmap2.isEmpty()) {
                prefers2Byte = false
            }
        }

        // 2. Build 1-byte encoding table + /Differences
        val baseTable = when (encodingVal) {
            is PdfVal.Name -> when (encodingVal.name) {
                "MacRomanEncoding" -> MAC_ROMAN_TABLE.copyOf()
                else -> WIN_ANSI_TABLE.copyOf()
            }
            is PdfVal.Dict -> {
                val baseName = (encodingVal["BaseEncoding"] as? PdfVal.Name)?.name
                val tbl = if (baseName == "MacRomanEncoding") MAC_ROMAN_TABLE.copyOf() else WIN_ANSI_TABLE.copyOf()
                val diffs = doc.resolve(encodingVal["Differences"]) as? PdfVal.Arr
                if (diffs != null) {
                    var code = 0
                    for (item in diffs.items) {
                        when (item) {
                            is PdfVal.Num -> code = item.asInt
                            is PdfVal.Name -> {
                                if (code in 0..255) {
                                    glyphNameToUnicode(item.name)?.let { tbl[code] = it }
                                }
                                code++
                            }
                            else -> Unit
                        }
                    }
                }
                tbl
            }
            else -> WIN_ANSI_TABLE.copyOf()
        }

        // 3. Detect font boldness & real glyph widths (/Widths for 1-byte, /DescendantFonts -> /W & /DW for Type0)
        val baseFontName = (fontDict["BaseFont"] as? PdfVal.Name)?.name
        var isBold = isBoldFontName(baseFontName) || isBoldFromFontDescriptor(doc, fontDict["FontDescriptor"])

        val firstChar = doc.resolveInt(fontDict["FirstChar"]) ?: 0
        val widths1Byte: FloatArray? = (doc.resolve(fontDict["Widths"]) as? PdfVal.Arr)?.let { arr ->
            if (arr.items.isEmpty()) null else FloatArray(arr.items.size) { idx ->
                (doc.resolve(arr.items[idx]) as? PdfVal.Num)?.asFloat ?: 0f
            }
        }

        var widths2Byte: Map<Int, Float>? = null
        var defaultCidWidth: Float? = null
        val descFonts = doc.resolve(fontDict["DescendantFonts"]) as? PdfVal.Arr
        val descFont = doc.resolveDict(descFonts?.items?.firstOrNull())
        if (descFont != null) {
            if (!isBold) {
                val descBaseFont = (descFont["BaseFont"] as? PdfVal.Name)?.name
                isBold = isBoldFontName(descBaseFont) || isBoldFromFontDescriptor(doc, descFont["FontDescriptor"])
            }
            widths2Byte = parseCidWidths(doc, descFont["W"])
            defaultCidWidth = (doc.resolve(descFont["DW"]) as? PdfVal.Num)?.asFloat?.takeIf { it > 0f }
        }

        // 4. Resolve font's real space width (in 1/1000 em units)
        var spaceWidth1000 = 278f
        if (widths1Byte != null) {
            val spaceIdx = 0x20 - firstChar
            val explicitSpaceW = if (spaceIdx in widths1Byte.indices) widths1Byte[spaceIdx] else 0f
            if (explicitSpaceW in 120f..650f) {
                spaceWidth1000 = explicitSpaceW
            } else {
                val mappedSpaceCode = cmap1?.entries?.firstOrNull { it.value == " " }?.key
                if (mappedSpaceCode != null) {
                    val idx2 = mappedSpaceCode - firstChar
                    val w2 = if (idx2 in widths1Byte.indices) widths1Byte[idx2] else 0f
                    if (w2 in 120f..650f) spaceWidth1000 = w2
                }
            }
        } else if (widths2Byte != null && cmap2 != null) {
            val spaceCid = cmap2.entries.firstOrNull { it.value == " " }?.key
            val w = spaceCid?.let { widths2Byte[it] }
            if (w != null && w in 120f..650f) {
                spaceWidth1000 = w
            }
        }

        val decoder = PdfFontDecoder(
            cmap1Byte = cmap1?.takeIf { it.isNotEmpty() },
            cmap2Byte = cmap2?.takeIf { it.isNotEmpty() },
            prefers2Byte = prefers2Byte,
            singleByteTable = baseTable,
            isBold = isBold,
            spaceWidth1000 = spaceWidth1000,
            widths1Byte = widths1Byte,
            firstChar = firstChar,
            widths2Byte = widths2Byte,
            defaultCidWidth = defaultCidWidth,
        )
        if (fontRefOrDict is PdfVal.Ref) {
            cache[fontRefOrDict.objNum] = decoder
        }
        return decoder
    }

    private data class ParsedCMap(
        val map1Byte: MutableMap<Int, String>,
        val map2Byte: MutableMap<Int, String>,
        val has2ByteRange: Boolean,
    )

    private fun parseToUnicodeCMap(cmapBytes: ByteArray): ParsedCMap {
        val map1 = HashMap<Int, String>()
        val map2 = HashMap<Int, String>()
        var has2ByteRange = false

        val text = String(cmapBytes, Charsets.ISO_8859_1)

        // Check codespacerange for 2-byte codes (e.g. <0000> <FFFF>)
        val csRegex = Regex("""begincodespacerange([\s\S]*?)endcodespacerange""")
        for (match in csRegex.findAll(text)) {
            val hexes = Regex("""<([0-9A-Fa-f]+)>""").findAll(match.groupValues[1]).map { it.groupValues[1] }.toList()
            if (hexes.any { it.length >= 4 }) has2ByteRange = true
        }

        // Parse beginbfchar ... endbfchar
        val bfCharRegex = Regex("""beginbfchar([\s\S]*?)endbfchar""")
        for (match in bfCharRegex.findAll(text)) {
            val hexes = Regex("""<([0-9A-Fa-f]+)>""").findAll(match.groupValues[1]).map { it.groupValues[1] }.toList()
            var i = 0
            while (i + 1 < hexes.size) {
                val srcHex = hexes[i]
                val dstHex = hexes[i + 1]
                val srcCode = srcHex.toIntOrNull(16)
                val unicode = decodeUtf16BeHex(dstHex)
                if (srcCode != null && unicode.isNotEmpty()) {
                    if (srcHex.length <= 2) map1[srcCode] = unicode else map2[srcCode] = unicode
                }
                i += 2
            }
        }

        // Parse beginbfrange ... endbfrange
        val bfRangeRegex = Regex("""beginbfrange([\s\S]*?)endbfrange""")
        val lineTokenRegex = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*(?:<([0-9A-Fa-f]+)>|\[([\s\S]*?)])""")
        for (match in bfRangeRegex.findAll(text)) {
            for (entry in lineTokenRegex.findAll(match.groupValues[1])) {
                val startHex = entry.groupValues[1]
                val endHex = entry.groupValues[2]
                val scalarDstHex = entry.groupValues[3]
                val arrayDstBody = entry.groupValues[4]

                val startCode = startHex.toIntOrNull(16) ?: continue
                val endCode = endHex.toIntOrNull(16) ?: continue
                if (endCode < startCode || endCode - startCode > 4096) continue
                val isTwoByte = startHex.length > 2 || endHex.length > 2

                if (scalarDstHex.isNotEmpty()) {
                    val baseUni = decodeUtf16BeHex(scalarDstHex)
                    if (baseUni.isEmpty()) continue
                    val targetMap = if (isTwoByte) map2 else map1
                    // Increment last code unit across the range
                    val prefix = baseUni.dropLast(1)
                    val lastCp = baseUni.last().code
                    for (code in startCode..endCode) {
                        val mappedChar = (lastCp + (code - startCode))
                        if (mappedChar in 1..0xFFFF) {
                            targetMap[code] = prefix + mappedChar.toChar()
                        }
                    }
                } else if (arrayDstBody.isNotEmpty()) {
                    val dstHexes = Regex("""<([0-9A-Fa-f]+)>""").findAll(arrayDstBody).map { it.groupValues[1] }.toList()
                    val targetMap = if (isTwoByte) map2 else map1
                    for ((offset, dstHex) in dstHexes.withIndex()) {
                        val code = startCode + offset
                        if (code > endCode) break
                        val uni = decodeUtf16BeHex(dstHex)
                        if (uni.isNotEmpty()) targetMap[code] = uni
                    }
                }
            }
        }

        return ParsedCMap(map1, map2, has2ByteRange)
    }

    private fun decodeUtf16BeHex(hex: String): String {
        val clean = if (hex.length % 2 == 1) "0$hex" else hex
        if (clean.length == 2) {
            val v = clean.toIntOrNull(16) ?: return ""
            return if (v > 0) v.toChar().toString() else ""
        }
        val sb = StringBuilder()
        var i = 0
        while (i + 3 < clean.length) {
            val u16 = clean.substring(i, i + 4).toIntOrNull(16) ?: 0
            if (u16 > 0) sb.append(u16.toChar())
            i += 4
        }
        return sb.toString()
    }

    // -------------------------------------------------------------------------
    // 2D Affine Matrix, Content Stream Interpreter & Layout Reflow Engine
    // -------------------------------------------------------------------------

    /**
     * Standard PDF 2D affine transformation matrix in row-vector convention:
     *   [ a  b  0 ]
     *   [ c  d  0 ]
     *   [ e  f  1 ]
     * Correctly handles translation, scaling, rotation, skew, flipped Y-axes,
     * and nested Form XObject `/Matrix` transforms.
     */
    private data class Matrix2D(
        val a: Float,
        val b: Float,
        val c: Float,
        val d: Float,
        val e: Float,
        val f: Float,
    ) {
        fun concat(other: Matrix2D): Matrix2D = Matrix2D(
            a = a * other.a + b * other.c,
            b = a * other.b + b * other.d,
            c = c * other.a + d * other.c,
            d = c * other.b + d * other.d,
            e = e * other.a + f * other.c + other.e,
            f = e * other.b + f * other.d + other.f,
        )

        fun transformPoint(x: Float, y: Float): Pair<Float, Float> =
            (a * x + c * y + e) to (b * x + d * y + f)

        fun scaleX(): Float {
            val sx = hypot(a, b)
            return if (sx > 0.001f) sx else hypot(c, d).coerceAtLeast(0.001f)
        }

        fun scaleY(): Float {
            val sy = hypot(c, d)
            return if (sy > 0.001f) sy else hypot(a, b).coerceAtLeast(0.001f)
        }

        companion object {
            val IDENTITY = Matrix2D(1f, 0f, 0f, 1f, 0f, 0f)
            fun translate(tx: Float, ty: Float) = Matrix2D(1f, 0f, 0f, 1f, tx, ty)
        }
    }

    private data class TextRun(
        val text: String,
        val x: Float,
        val endX: Float,
        val y: Float,
        val fontSize: Float,
        val streamIndex: Int,
        val isBold: Boolean = false,
        val spaceWidthPt: Float = fontSize * 0.278f,
        val hasExactWidth: Boolean = false,
    )

    private data class ExtractedPageData(
        val blocks: List<CachedPdfTextBlock>,
        val hasImage: Boolean,
    )

    private fun extractPageData(
        doc: PdfDocument,
        pageNode: PageNode,
        fontCache: MutableMap<Int, PdfFontDecoder>,
        mode: PdfExtractionMode,
    ): ExtractedPageData {
        val resources = doc.resolveDict(pageNode.dict["Resources"]) ?: pageNode.inheritedResources
        val contentStreams = collectContentStreams(doc, pageNode.dict["Contents"])
        if (contentStreams.isEmpty()) return ExtractedPageData(emptyList(), hasImage = false)

        // Per ISO 32000-1 §7.7.3.3, an array of /Contents streams forms one continuous
        // logical content stream where graphics state & fonts carry across chunks.
        val combinedStream = if (contentStreams.size == 1) {
            contentStreams[0]
        } else {
            val out = ByteArrayOutputStream(contentStreams.sumOf { it.size + 1 })
            for ((idx, chunk) in contentStreams.withIndex()) {
                if (idx > 0) out.write('\n'.code)
                out.write(chunk)
            }
            out.toByteArray()
        }

        val runs = ArrayList<TextRun>()
        val seqCounter = IntArray(1)
        val hasImageFlag = BooleanArray(1)
        interpretContentStream(
            streamBytes = combinedStream,
            resources = resources,
            doc = doc,
            fontCache = fontCache,
            initialCtm = Matrix2D.IDENTITY,
            pageRotation = pageNode.rotationDegrees,
            outRuns = runs,
            seqCounter = seqCounter,
            hasImageFlag = hasImageFlag,
            formDepth = 0,
        )

        return ExtractedPageData(
            blocks = reflowRunsToBlocks(runs, mode),
            hasImage = hasImageFlag[0],
        )
    }

    private fun collectContentStreams(doc: PdfDocument, contentsVal: PdfVal?): List<ByteArray> {
        return when (val resolved = doc.resolve(contentsVal)) {
            is PdfVal.Stream -> listOfNotNull(decodeStream(resolved.rawBytes, resolved.dict, doc))
            is PdfVal.Arr -> resolved.items.mapNotNull { doc.resolveStreamBytes(it) }
            else -> emptyList()
        }
    }

    private fun rotateToVisualCoords(x: Float, y: Float, rotationDegrees: Int): Pair<Float, Float> =
        when (rotationDegrees) {
            90 -> y to -x
            180 -> -x to -y
            270 -> -y to x
            else -> x to y
        }

    private fun estimateStringWidth1000(text: String): Float {
        if (text.isEmpty()) return 0f
        var width = 0f
        for (ch in text) {
            width += when (ch) {
                ' ' -> 278f
                'i', 'l', 'I', 'j', '!', '|', '.', ',', ':', ';', '\'', '\u2018', '\u2019' -> 278f
                'f', 'r', 't', '(', ')', '[', ']', '-', '"', '\u201C', '\u201D', '1' -> 350f
                'm', 'w', 'M', 'W', '—', '–', '%', '@' -> 760f
                in 'A'..'Z' -> 640f
                in '0'..'9' -> 556f
                else -> 510f
            }
        }
        return width
    }

    private fun sanitizeExtractedText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch == '\u0000' || ch == '\uFFFD' -> Unit
                ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u00A0' -> sb.append(' ')
                ch.code < 0x20 -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun interpretContentStream(
        streamBytes: ByteArray,
        resources: PdfVal.Dict?,
        doc: PdfDocument,
        fontCache: MutableMap<Int, PdfFontDecoder>,
        initialCtm: Matrix2D,
        pageRotation: Int,
        outRuns: MutableList<TextRun>,
        seqCounter: IntArray,
        hasImageFlag: BooleanArray,
        formDepth: Int,
    ) {
        if (formDepth > 6 || streamBytes.isEmpty()) return

        val fontDict = doc.resolveDict(resources?.get("Font"))
        val xObjectDict = doc.resolveDict(resources?.get("XObject"))
        val pageFonts = HashMap<String, PdfFontDecoder>()

        fun fontFor(name: String): PdfFontDecoder {
            return pageFonts.getOrPut(name) {
                buildFontDecoder(doc, fontDict?.get(name), fontCache)
            }
        }

        val scanner = PdfByteScanner(streamBytes)
        val operands = ArrayList<PdfVal>(16)

        data class GState(
            val ctm: Matrix2D,
            val font: PdfFontDecoder,
            val fontSize: Float,
            val textLeading: Float,
            val horizScale: Float,
            val charSpacing: Float,
            val wordSpacing: Float,
            val textRise: Float,
            val textRenderMode: Int,
        )

        var inText = false
        var ctm = initialCtm
        var currentFont = PdfFontDecoder(null, null, false, WIN_ANSI_TABLE)
        var fontSize = 11f
        var textLeading = 14f
        var horizScale = 1f
        var charSpacing = 0f
        var wordSpacing = 0f
        var textRise = 0f
        var textRenderMode = 0

        var tm = Matrix2D.IDENTITY
        var lm = Matrix2D.IDENTITY
        val gStack = ArrayDeque<GState>()

        fun computeAdvance(decoded: DecodedTextRun): Float {
            val glyphWidthPt = (decoded.width1000 / 1000f) * fontSize
            val spacingPt = decoded.charCount * charSpacing + decoded.spaceCount * wordSpacing
            return (glyphWidthPt + spacingPt) * horizScale
        }

        fun emitRunAt(str: String, startTm: Matrix2D, textAdvance: Float, usedExactWidths: Boolean) {
            val cleaned = sanitizeExtractedText(str)
            if (cleaned.isBlank()) return
            val trm = startTm.concat(ctm)
            val (rawSx, rawSy) = trm.transformPoint(0f, textRise)
            val (rawEx, rawEy) = trm.transformPoint(textAdvance, textRise)
            val (visSx, visSy) = rotateToVisualCoords(rawSx, rawSy, pageRotation)
            val (visEx, _) = rotateToVisualCoords(rawEx, rawEy, pageRotation)
            val effSize = abs(fontSize * trm.scaleY()).coerceIn(4f, 96f)
            val effSpaceWidth = abs((currentFont.spaceWidth1000 / 1000f) * fontSize * horizScale * trm.scaleX())
                .coerceIn(effSize * 0.18f, effSize * 0.65f)
            val xMin = min(visSx, visEx)
            val xMax = max(visSx, visEx).coerceAtLeast(xMin + effSize * 0.25f)
            val runIsBold = currentFont.isBold || textRenderMode == 2
            outRuns.add(
                TextRun(
                    text = cleaned,
                    x = xMin,
                    endX = xMax,
                    y = visSy,
                    fontSize = effSize,
                    streamIndex = seqCounter[0]++,
                    isBold = runIsBold,
                    spaceWidthPt = effSpaceWidth,
                    hasExactWidth = usedExactWidths,
                )
            )
        }

        fun emitBytes(rawBytes: ByteArray) {
            val decoded = currentFont.decodeWithWidth(rawBytes)
            if (decoded.text.isEmpty()) return
            val adv = computeAdvance(decoded)
            emitRunAt(decoded.text, tm, adv, decoded.usedExactWidths)
            tm = Matrix2D.translate(adv, 0f).concat(tm)
        }

        var pos = 0
        while (pos < scanner.len) {
            pos = scanner.skipWsAndComments(pos)
            if (pos >= scanner.len) break

            val b = streamBytes[pos].toInt() and 0xFF
            when {
                b == '('.code -> {
                    val (s, next) = scanner.parseLiteralString(pos + 1)
                    operands.add(s)
                    pos = next
                }
                b == '<'.code && pos + 1 < scanner.len && streamBytes[pos + 1] == '<'.code.toByte() -> {
                    val (d, next) = scanner.parseValue(pos)
                    operands.add(d)
                    pos = next
                }
                b == '<'.code -> {
                    val (s, next) = scanner.parseHexString(pos + 1)
                    operands.add(s)
                    pos = next
                }
                b == '['.code -> {
                    val (arr, next) = scanner.parseValue(pos)
                    operands.add(arr)
                    pos = next
                }
                b == '/'.code -> {
                    val (nm, next) = scanner.parseValue(pos)
                    operands.add(nm)
                    pos = next
                }
                b in '0'.code..'9'.code || b == '+'.code || b == '-'.code || b == '.'.code -> {
                    val end = scanner.skipToNextToken(pos)
                    val num = String(streamBytes, pos, end - pos, Charsets.ISO_8859_1).toDoubleOrNull() ?: 0.0
                    operands.add(PdfVal.Num(num))
                    pos = end
                }
                else -> {
                    val end = scanner.skipToNextToken(pos)
                    val op = String(streamBytes, pos, end - pos, Charsets.ISO_8859_1)
                    pos = end

                    when (op) {
                        "q" -> gStack.addLast(
                            GState(ctm, currentFont, fontSize, textLeading, horizScale, charSpacing, wordSpacing, textRise, textRenderMode)
                        )
                        "Q" -> if (gStack.isNotEmpty()) {
                            val prev = gStack.removeLast()
                            ctm = prev.ctm
                            currentFont = prev.font
                            fontSize = prev.fontSize
                            textLeading = prev.textLeading
                            horizScale = prev.horizScale
                            charSpacing = prev.charSpacing
                            wordSpacing = prev.wordSpacing
                            textRise = prev.textRise
                            textRenderMode = prev.textRenderMode
                        }
                        "cm" -> if (operands.size >= 6) {
                            val a = (operands[operands.size - 6] as? PdfVal.Num)?.asFloat ?: 1f
                            val bM = (operands[operands.size - 5] as? PdfVal.Num)?.asFloat ?: 0f
                            val cM = (operands[operands.size - 4] as? PdfVal.Num)?.asFloat ?: 0f
                            val d = (operands[operands.size - 3] as? PdfVal.Num)?.asFloat ?: 1f
                            val e = (operands[operands.size - 2] as? PdfVal.Num)?.asFloat ?: 0f
                            val f = (operands[operands.size - 1] as? PdfVal.Num)?.asFloat ?: 0f
                            ctm = Matrix2D(a, bM, cM, d, e, f).concat(ctm)
                        }
                        "BT" -> {
                            inText = true
                            tm = Matrix2D.IDENTITY
                            lm = Matrix2D.IDENTITY
                        }
                        "ET" -> inText = false
                        "Tf" -> if (operands.size >= 2) {
                            val fName = (operands[operands.size - 2] as? PdfVal.Name)?.name
                            val fSize = (operands[operands.size - 1] as? PdfVal.Num)?.asFloat
                            if (fName != null) currentFont = fontFor(fName)
                            if (fSize != null && abs(fSize) > 0.01f) fontSize = abs(fSize)
                        }
                        "Tr" -> if (operands.isNotEmpty()) {
                            textRenderMode = (operands.last() as? PdfVal.Num)?.asInt ?: 0
                        }
                        "TL" -> if (operands.isNotEmpty()) {
                            textLeading = (operands.last() as? PdfVal.Num)?.asFloat ?: textLeading
                        }
                        "Tz" -> if (operands.isNotEmpty()) {
                            val pct = (operands.last() as? PdfVal.Num)?.asFloat ?: 100f
                            if (abs(pct) > 1f) horizScale = (pct / 100f).coerceIn(0.1f, 10f)
                        }
                        "Tc" -> if (operands.isNotEmpty()) {
                            charSpacing = (operands.last() as? PdfVal.Num)?.asFloat ?: 0f
                        }
                        "Tw" -> if (operands.isNotEmpty()) {
                            wordSpacing = (operands.last() as? PdfVal.Num)?.asFloat ?: 0f
                        }
                        "Ts" -> if (operands.isNotEmpty()) {
                            textRise = (operands.last() as? PdfVal.Num)?.asFloat ?: 0f
                        }
                        "Tm" -> if (operands.size >= 6) {
                            val a = (operands[operands.size - 6] as? PdfVal.Num)?.asFloat ?: 1f
                            val bM = (operands[operands.size - 5] as? PdfVal.Num)?.asFloat ?: 0f
                            val cM = (operands[operands.size - 4] as? PdfVal.Num)?.asFloat ?: 0f
                            val d = (operands[operands.size - 3] as? PdfVal.Num)?.asFloat ?: 1f
                            val e = (operands[operands.size - 2] as? PdfVal.Num)?.asFloat ?: 0f
                            val f = (operands[operands.size - 1] as? PdfVal.Num)?.asFloat ?: 0f
                            tm = Matrix2D(a, bM, cM, d, e, f)
                            lm = tm
                        }
                        "Td" -> if (operands.size >= 2) {
                            val tx = (operands[operands.size - 2] as? PdfVal.Num)?.asFloat ?: 0f
                            val ty = (operands[operands.size - 1] as? PdfVal.Num)?.asFloat ?: 0f
                            lm = Matrix2D.translate(tx, ty).concat(lm)
                            tm = lm
                        }
                        "TD" -> if (operands.size >= 2) {
                            val tx = (operands[operands.size - 2] as? PdfVal.Num)?.asFloat ?: 0f
                            val ty = (operands[operands.size - 1] as? PdfVal.Num)?.asFloat ?: 0f
                            textLeading = -ty
                            lm = Matrix2D.translate(tx, ty).concat(lm)
                            tm = lm
                        }
                        "T*" -> {
                            lm = Matrix2D.translate(0f, -textLeading).concat(lm)
                            tm = lm
                        }
                        "Tj" -> if (inText && operands.isNotEmpty()) {
                            val s = operands.last() as? PdfVal.Str
                            if (s != null) emitBytes(s.bytes)
                        }
                        "'" -> if (inText && operands.isNotEmpty()) {
                            lm = Matrix2D.translate(0f, -textLeading).concat(lm)
                            tm = lm
                            val s = operands.last() as? PdfVal.Str
                            if (s != null) emitBytes(s.bytes)
                        }
                        "\"" -> if (inText && operands.isNotEmpty()) {
                            if (operands.size >= 3) {
                                wordSpacing = (operands[operands.size - 3] as? PdfVal.Num)?.asFloat ?: wordSpacing
                                charSpacing = (operands[operands.size - 2] as? PdfVal.Num)?.asFloat ?: charSpacing
                            }
                            lm = Matrix2D.translate(0f, -textLeading).concat(lm)
                            tm = lm
                            val s = operands.last() as? PdfVal.Str
                            if (s != null) emitBytes(s.bytes)
                        }
                        "TJ" -> if (inText && operands.isNotEmpty()) {
                            val arr = operands.last() as? PdfVal.Arr
                            if (arr != null) {
                                val sb = StringBuilder()
                                var segStartTm = tm
                                var segAdvance = 0f
                                var segStrPieces = 0
                                var segExactPieces = 0
                                val tjSpaceThreshold = -(currentFont.spaceWidth1000 * 0.78f).coerceIn(210f, 340f)

                                fun flushSegment() {
                                    if (sb.isNotEmpty()) {
                                        emitRunAt(
                                            str = sb.toString(),
                                            startTm = segStartTm,
                                            textAdvance = segAdvance,
                                            usedExactWidths = segStrPieces > 0 && segExactPieces * 2 >= segStrPieces,
                                        )
                                        sb.clear()
                                    }
                                    tm = Matrix2D.translate(segAdvance, 0f).concat(segStartTm)
                                    segStartTm = tm
                                    segAdvance = 0f
                                    segStrPieces = 0
                                    segExactPieces = 0
                                }

                                // Pre-decode string items so we can look ahead cleanly for punctuation guards
                                val decodedItems = Array<DecodedTextRun?>(arr.items.size) { idx ->
                                    val it = arr.items[idx]
                                    if (it is PdfVal.Str) currentFont.decodeWithWidth(it.bytes) else null
                                }

                                for ((idx, item) in arr.items.withIndex()) {
                                    when (item) {
                                        is PdfVal.Str -> {
                                            val decoded = decodedItems[idx]
                                            if (decoded != null && decoded.text.isNotEmpty()) {
                                                sb.append(decoded.text)
                                                segAdvance += computeAdvance(decoded)
                                                segStrPieces++
                                                if (decoded.usedExactWidths) segExactPieces++
                                            }
                                        }
                                        is PdfVal.Num -> {
                                            val disp = (-item.value.toFloat() / 1000f) * fontSize * horizScale
                                            // Large horizontal jump (> 1.15 ems forward or > 1.4 ems back)
                                            // indicates a column gutter, table cell, or reposition — split into separate positioned runs
                                            if (item.value < -1150.0 || item.value > 1400.0) {
                                                flushSegment()
                                                tm = Matrix2D.translate(disp, 0f).concat(tm)
                                                segStartTm = tm
                                            } else {
                                                if (item.value < tjSpaceThreshold && sb.isNotEmpty() && !sb.last().isWhitespace()) {
                                                    val nextFirstChar = (idx + 1 until arr.items.size)
                                                        .firstNotNullOfOrNull { decodedItems[it]?.text?.firstOrNull() }
                                                    val suppressPunct =
                                                        (nextFirstChar != null && nextFirstChar in ",.;:!?)]}\u2019\u201D") ||
                                                        sb.last() in "([{\u2018\u201C"
                                                    if (!suppressPunct || item.value < tjSpaceThreshold * 1.65f) {
                                                        sb.append(' ')
                                                    }
                                                }
                                                segAdvance += disp
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                                flushSegment()
                            }
                        }
                        "BI" -> {
                            hasImageFlag[0] = true
                        }
                        "Do" -> if (operands.isNotEmpty()) {
                            val xName = (operands.last() as? PdfVal.Name)?.name
                            if (xName != null && xObjectDict != null) {
                                val xObj = doc.resolve(xObjectDict[xName]) as? PdfVal.Stream
                                val xSubtype = (xObj?.dict?.get("Subtype") as? PdfVal.Name)?.name
                                if (xSubtype == "Image") {
                                    hasImageFlag[0] = true
                                } else if (xObj != null && xSubtype == "Form") {
                                    val formBytes = decodeStream(xObj.rawBytes, xObj.dict, doc)
                                    val formRes = doc.resolveDict(xObj.dict["Resources"]) ?: resources
                                    val formMatrix = parseMatrixArray(doc, xObj.dict["Matrix"])
                                    val formCtm = formMatrix.concat(ctm)
                                    if (formBytes != null) {
                                        interpretContentStream(
                                            streamBytes = formBytes,
                                            resources = formRes,
                                            doc = doc,
                                            fontCache = fontCache,
                                            initialCtm = formCtm,
                                            pageRotation = pageRotation,
                                            outRuns = outRuns,
                                            seqCounter = seqCounter,
                                            hasImageFlag = hasImageFlag,
                                            formDepth = formDepth + 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    operands.clear()
                }
            }
        }
    }

    private fun parseMatrixArray(doc: PdfDocument, value: PdfVal?): Matrix2D {
        val arr = doc.resolve(value) as? PdfVal.Arr ?: return Matrix2D.IDENTITY
        if (arr.items.size < 6) return Matrix2D.IDENTITY
        val nums = arr.items.take(6).map { (doc.resolve(it) as? PdfVal.Num)?.asFloat ?: return Matrix2D.IDENTITY }
        return Matrix2D(nums[0], nums[1], nums[2], nums[3], nums[4], nums[5])
    }

    private data class VisualLine(
        val y: Float,
        val minX: Float,
        val maxX: Float,
        val fontSize: Float,
        val text: String,
        val isBold: Boolean = false,
        val boldFraction: Float = 0f,
        val boldRanges: List<Int> = emptyList(),
    )

    private data class JoinedLine(
        val text: String,
        val boldRanges: List<Int>,
    )

    private fun computeBoldFraction(bucket: List<TextRun>): Float {
        var totalNonWs = 0
        var boldNonWs = 0
        for (r in bucket) {
            val count = r.text.count { !it.isWhitespace() }
            totalNonWs += count
            if (r.isBold) boldNonWs += count
        }
        return if (totalNonWs > 0) boldNonWs.toFloat() / totalNonWs.toFloat() else 0f
    }

    private fun deduplicateFauxBoldRuns(runs: List<TextRun>): List<TextRun> {
        if (runs.size <= 1) return runs
        val out = ArrayList<TextRun>(runs.size)
        for (run in runs) {
            val trimmed = run.text.trim()
            if (trimmed.isEmpty()) continue
            var dupIdx = -1
            val startCheck = max(0, out.size - 12)
            val xyTol = max(1.2f, run.fontSize * 0.11f)
            for (i in out.size - 1 downTo startCheck) {
                val prev = out[i]
                if (prev.text.trim() == trimmed &&
                    abs(prev.x - run.x) <= xyTol &&
                    abs(prev.y - run.y) <= xyTol
                ) {
                    dupIdx = i
                    break
                }
            }
            if (dupIdx >= 0) {
                // Faux-bold double-stamp detected: mark the kept run as bold!
                if (!out[dupIdx].isBold) {
                    out[dupIdx] = out[dupIdx].copy(isBold = true)
                }
            } else {
                out.add(run)
            }
        }
        return out
    }

    private fun reflowRunsToBlocks(
        rawRuns: List<TextRun>,
        mode: PdfExtractionMode,
    ): List<CachedPdfTextBlock> {
        val runs = deduplicateFauxBoldRuns(rawRuns)
        if (runs.isEmpty()) return emptyList()

        val sortedSizes = runs.map { it.fontSize }.sorted()
        val pageBodyFontSize = sortedSizes[sortedSizes.size / 2]

        return when (mode) {
            PdfExtractionMode.STREAM_ORDER -> reflowStreamOrder(runs, pageBodyFontSize)
            PdfExtractionMode.SINGLE_COLUMN -> reflowSingleColumn(runs, pageBodyFontSize)
            PdfExtractionMode.SMART_LAYOUT -> reflowSmartLayout(runs, pageBodyFontSize)
        }
    }

    private val trackedCapsRegex = Regex("""\b([A-Z](?: [A-Z]){3,})\b""")

    private fun collapseTrackedLetters(line: String): String {
        if (line.length < 7 || !line.contains(' ')) return line
        return trackedCapsRegex.replace(line) { m ->
            m.groupValues[1].replace(" ", "")
        }
    }

    private fun normalizeLineAndBold(raw: String, rawBoldFlags: BooleanArray): JoinedLine {
        val len = raw.length
        if (len == 0) return JoinedLine("", emptyList())

        // Collapse whitespace runs + trim while preserving per-character bold flags
        val outChars = StringBuilder(len)
        val outBold = ArrayList<Boolean>(len)
        var prevWasSpace = true
        for (i in 0 until len) {
            val c = raw[i]
            val isWs = c == ' ' || c == '\t' || c == '\u00A0'
            if (isWs) {
                if (!prevWasSpace) {
                    outChars.append(' ')
                    outBold.add(false)
                    prevWasSpace = true
                }
            } else {
                outChars.append(c)
                outBold.add(if (i < rawBoldFlags.size) rawBoldFlags[i] else false)
                prevWasSpace = false
            }
        }
        if (outChars.isNotEmpty() && outChars.last() == ' ') {
            outChars.deleteCharAt(outChars.length - 1)
            outBold.removeAt(outBold.lastIndex)
        }
        if (outChars.isEmpty()) return JoinedLine("", emptyList())

        var text = outChars.toString()
        val collapsed = collapseTrackedLetters(text)
        if (collapsed != text) {
            // Recompute simple bold flag array if tracked caps were collapsed
            val wasMostlyBold = outBold.count { it } * 2 >= outBold.size
            text = collapsed
            outBold.clear()
            repeat(text.length) { outBold.add(wasMostlyBold) }
        }

        // Convert per-char bold flags into clean [start, end] pairs, bridging single spaces between bold words
        for (i in 1 until outBold.size - 1) {
            if (!outBold[i] && text[i] == ' ' && outBold[i - 1] && outBold[i + 1]) {
                outBold[i] = true
            }
        }

        val ranges = ArrayList<Int>()
        var spanStart = -1
        for (i in outBold.indices) {
            if (outBold[i]) {
                if (spanStart < 0) spanStart = i
            } else if (spanStart >= 0) {
                ranges.add(spanStart)
                ranges.add(i)
                spanStart = -1
            }
        }
        if (spanStart >= 0) {
            ranges.add(spanStart)
            ranges.add(outBold.size)
        }

        return JoinedLine(text = text, boldRanges = ranges)
    }

    private fun joinRunsToLineWithBold(bucket: List<TextRun>): JoinedLine {
        val sb = StringBuilder()
        val boldFlags = ArrayList<Boolean>()
        var prevEndX = Float.NaN
        var prevRun: TextRun? = null
        for (r in bucket) {
            val t = r.text
            if (t.isEmpty()) continue
            if (sb.isNotEmpty() && !prevEndX.isNaN() && prevRun != null) {
                // Guard against duplicate overlapping glyph stamps that fall completely inside prevRun
                if (r.x < prevEndX - r.fontSize * 0.35f &&
                    r.endX <= prevEndX + 0.6f &&
                    t.trim().isNotEmpty() &&
                    prevRun.text.trim().endsWith(t.trim())
                ) {
                    continue
                }
                val gap = r.x - prevEndX
                val lastChar = sb.last()
                val firstChar = t.first()
                val threshold = if (prevRun.hasExactWidth) {
                    max(prevRun.spaceWidthPt * 0.62f, prevRun.fontSize * 0.18f)
                } else {
                    max(prevRun.spaceWidthPt * 0.78f, prevRun.fontSize * 0.24f)
                }
                val suppressPunct =
                    firstChar in ",.;:!?)]}\u2019\u201D" ||
                    lastChar in "([{\u2018\u201C"
                val needsSpace = gap > threshold &&
                    !lastChar.isWhitespace() &&
                    !firstChar.isWhitespace() &&
                    (!suppressPunct || gap > threshold * 1.65f)
                if (needsSpace) {
                    sb.append(' ')
                    boldFlags.add(false)
                }
            }
            sb.append(t)
            for (ch in t) {
                boldFlags.add(r.isBold && !ch.isWhitespace())
            }
            prevEndX = max(prevEndX.takeIf { !it.isNaN() } ?: r.endX, r.endX)
            prevRun = r
        }
        val flagArr = BooleanArray(boldFlags.size) { boldFlags[it] }
        return normalizeLineAndBold(sb.toString(), flagArr)
    }

    private fun joinRunsToLineText(bucket: List<TextRun>): String =
        joinRunsToLineWithBold(bucket).text

    private fun sortBucketRuns(bucket: MutableList<TextRun>) {
        // Stable X ordering that respects streamIndex whenever two runs share nearly identical X
        bucket.sortWith { a, b ->
            val dx = a.x - b.x
            if (abs(dx) <= 0.45f) {
                a.streamIndex.compareTo(b.streamIndex)
            } else {
                dx.compareTo(0f)
            }
        }
    }

    private fun groupRunsIntoClosestYBuckets(
        runs: List<TextRun>,
        pageBodyFontSize: Float,
    ): List<MutableList<TextRun>> {
        val sortedByY = runs.sortedWith(
            compareByDescending<TextRun> { it.y }
                .thenBy { it.x }
                .thenBy { it.streamIndex }
        )
        val buckets = ArrayList<MutableList<TextRun>>()
        for (run in sortedByY) {
            val runIsDropCap = isDropCapCandidateRun(run, pageBodyFontSize)
            var bestBucket: MutableList<TextRun>? = null
            var bestDy = Float.POSITIVE_INFINITY
            if (!runIsDropCap) {
                for (bucket in buckets) {
                    val ref = bucket.first()
                    if (isDropCapCandidateRun(ref, pageBodyFontSize)) continue
                    val tol = max(1.8f, min(ref.fontSize, run.fontSize) * 0.32f)
                    val dy = abs(ref.y - run.y)
                    if (dy <= tol && dy < bestDy) {
                        bestDy = dy
                        bestBucket = bucket
                    }
                }
            }
            if (bestBucket != null) {
                bestBucket.add(run)
            } else {
                buckets.add(mutableListOf(run))
            }
        }
        return buckets
    }

    private fun reflowStreamOrder(
        runs: List<TextRun>,
        pageBodyFontSize: Float,
    ): List<CachedPdfTextBlock> {
        val ordered = runs.sortedBy { it.streamIndex }
        val lines = ArrayList<VisualLine>()
        val curBucket = ArrayList<TextRun>()

        fun flushBucket() {
            if (curBucket.isEmpty()) return
            val joined = joinRunsToLineWithBold(curBucket)
            if (joined.text.isNotEmpty()) {
                val medianSize = curBucket.map { it.fontSize }.sorted()[curBucket.size / 2]
                val bf = computeBoldFraction(curBucket)
                lines.add(
                    VisualLine(
                        y = curBucket.first().y,
                        minX = curBucket.minOf { it.x },
                        maxX = curBucket.maxOf { it.endX },
                        fontSize = medianSize,
                        text = joined.text,
                        isBold = bf >= 0.85f,
                        boldFraction = bf,
                        boldRanges = joined.boldRanges,
                    )
                )
            }
            curBucket.clear()
        }

        for (run in ordered) {
            if (curBucket.isEmpty()) {
                curBucket.add(run)
                continue
            }
            val first = curBucket.first()
            val last = curBucket.last()
            val tolY = max(1.8f, min(first.fontSize, run.fontSize) * 0.34f)
            val sameLine = abs(first.y - run.y) <= tolY && run.x >= last.x - run.fontSize * 0.5f
            if (sameLine) {
                curBucket.add(run)
            } else {
                flushBucket()
                curBucket.add(run)
            }
        }
        flushBucket()
        return mergeLinesToBlocks(lines, pageBodyFontSize, checkVerticalGaps = true)
    }

    private fun isDropCapCandidateRun(run: TextRun, bodyFontSize: Float): Boolean {
        val trimmed = run.text.trim()
        return trimmed.length == 1 && trimmed[0].isUpperCase() && run.fontSize >= bodyFontSize * 1.55f
    }

    private fun reflowSingleColumn(
        runs: List<TextRun>,
        pageBodyFontSize: Float,
    ): List<CachedPdfTextBlock> {
        val lineBuckets = groupRunsIntoClosestYBuckets(runs, pageBodyFontSize)

        val lines = lineBuckets.mapNotNull { bucket ->
            sortBucketRuns(bucket)
            val joined = joinRunsToLineWithBold(bucket)
            val bf = computeBoldFraction(bucket)
            if (joined.text.isEmpty()) null else VisualLine(
                y = bucket.first().y,
                minX = bucket.first().x,
                maxX = bucket.maxOf { it.endX },
                fontSize = bucket.map { it.fontSize }.sorted()[bucket.size / 2],
                text = joined.text,
                isBold = bf >= 0.85f,
                boldFraction = bf,
                boldRanges = joined.boldRanges,
            )
        }.sortedByDescending { it.y }

        return mergeLinesToBlocks(mergeDropCaps(lines, pageBodyFontSize), pageBodyFontSize, checkVerticalGaps = true)
    }

    /**
     * Geometrically merges ornamental Drop Caps (e.g. a large "T" at 34pt positioned immediately
     * left of "he morning sun...") back onto the opening word of the paragraph without adding a space.
     */
    private fun mergeDropCaps(
        segments: List<VisualLine>,
        bodyFontSize: Float,
    ): List<VisualLine> {
        if (segments.size <= 1) return segments
        val consumed = HashSet<Int>()
        val updated = segments.toMutableList()

        for (i in segments.indices) {
            if (i in consumed) continue
            val dc = updated[i]
            if (dc.text.length != 1 || !dc.text[0].isUpperCase()) continue
            if (dc.fontSize < bodyFontSize * 1.55f) continue

            // Find the topmost body-sized line immediately to the right of this drop cap
            var bestIdx = -1
            var bestY = Float.NEGATIVE_INFINITY
            for (j in updated.indices) {
                if (j == i || j in consumed) continue
                val cand = updated[j]
                if (cand.fontSize > bodyFontSize * 1.25f) continue
                if (cand.minX < dc.minX - 2f || cand.minX > dc.maxX + bodyFontSize * 2.4f) continue
                // Drop cap baseline can sit on the same baseline or 1-3 body lines lower than the first line
                if (cand.y < dc.y - bodyFontSize * 0.6f || cand.y > dc.y + dc.fontSize * 1.45f) continue
                if (cand.y > bestY) {
                    bestY = cand.y
                    bestIdx = j
                }
            }
            if (bestIdx >= 0) {
                val target = updated[bestIdx]
                val firstTargetChar = target.text.firstOrNull()
                val gap = target.minX - dc.maxX
                val addSpace = (dc.text == "A" || dc.text == "I") &&
                    firstTargetChar != null &&
                    (firstTargetChar.isUpperCase() || gap > bodyFontSize * 0.75f)
                val prefixLen = if (addSpace) 2 else 1
                val mergedText = if (addSpace) "${dc.text} ${target.text}" else "${dc.text}${target.text}"
                val shiftedBold = target.boldRanges.map { it + prefixLen }
                updated[bestIdx] = target.copy(
                    minX = min(dc.minX, target.minX),
                    text = mergedText,
                    boldRanges = shiftedBold,
                )
                consumed.add(i)
            }
        }
        if (consumed.isEmpty()) return segments
        return updated.filterIndexed { idx, _ -> idx !in consumed }
    }

    private fun reflowSmartLayout(
        runs: List<TextRun>,
        pageBodyFontSize: Float,
    ): List<CachedPdfTextBlock> {
        // 1. Group runs by closest Y coordinate, then split wide horizontal gaps into separate LineSegments
        //    so side-by-side columns, callout boxes, tables, and sidebars stay completely un-interleaved.
        val yBuckets = groupRunsIntoClosestYBuckets(runs, pageBodyFontSize)

        val rawSegments = ArrayList<VisualLine>()
        for (bucket in yBuckets) {
            sortBucketRuns(bucket)
            val cur = ArrayList<TextRun>()

            fun flushSeg() {
                if (cur.isEmpty()) return
                val joined = joinRunsToLineWithBold(cur)
                if (joined.text.isNotEmpty()) {
                    val bf = computeBoldFraction(cur)
                    rawSegments.add(
                        VisualLine(
                            y = cur.first().y,
                            minX = cur.minOf { it.x },
                            maxX = cur.maxOf { it.endX },
                            fontSize = cur.map { it.fontSize }.sorted()[cur.size / 2],
                            text = joined.text,
                            isBold = bf >= 0.85f,
                            boldFraction = bf,
                            boldRanges = joined.boldRanges,
                        )
                    )
                }
                cur.clear()
            }

            var prevEndX = Float.NaN
            var prevSize = bucket.first().fontSize
            for (r in bucket) {
                if (cur.isNotEmpty() && !prevEndX.isNaN()) {
                    val gap = r.x - prevEndX
                    val splitThreshold = max(prevSize * 1.95f, 16f)
                    if (gap > splitThreshold) {
                        flushSeg()
                    }
                }
                cur.add(r)
                prevEndX = max(prevEndX.takeIf { !it.isNaN() } ?: r.endX, r.endX)
                prevSize = r.fontSize
            }
            flushSeg()
        }

        val segments = mergeDropCaps(rawSegments, pageBodyFontSize)
        if (segments.isEmpty()) return emptyList()

        // 2. Recursively segment into reading-order regions (XY-Cut: columns, callout boxes, bands, tables, charts)
        val regions = segmentRegions(segments, pageBodyFontSize, depth = 0)

        // 3. Reflow each region independently (formatting charts & tables cleanly instead of mashing them into prose)
        val allBlocks = ArrayList<CachedPdfTextBlock>()
        for (region in regions) {
            allBlocks.addAll(reflowRegionToBlocks(region, pageBodyFontSize))
        }
        return allBlocks
    }

    private fun groupSegmentsIntoRows(segments: List<VisualLine>): List<List<VisualLine>> {
        if (segments.isEmpty()) return emptyList()
        val sorted = segments.sortedWith(compareByDescending<VisualLine> { it.y }.thenBy { it.minX })
        val rows = ArrayList<MutableList<VisualLine>>()
        for (seg in sorted) {
            var bestRow: MutableList<VisualLine>? = null
            var bestDy = Float.POSITIVE_INFINITY
            // Check recent rows so tightly stacked table rows match their exact baseline
            val startIdx = max(0, rows.size - 4)
            for (i in rows.size - 1 downTo startIdx) {
                val row = rows[i]
                val ref = row.first()
                val tol = max(1.8f, min(ref.fontSize, seg.fontSize) * 0.34f)
                val dy = abs(ref.y - seg.y)
                if (dy <= tol && dy < bestDy) {
                    bestDy = dy
                    bestRow = row
                }
            }
            if (bestRow != null) {
                bestRow.add(seg)
            } else {
                rows.add(mutableListOf(seg))
            }
        }
        for (row in rows) {
            row.sortBy { it.minX }
        }
        return rows
    }

    private val numericOrTickRegex = Regex(
        """^(?:[+\-~$€£¥]?\d[\d,.]*(?:%|k|K|m|M|b|B|x|X)?|Q[1-4]|FY\d{2,4}|(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)\.?|\d{4}(?:[-–]\d{2,4})?)$""",
        RegexOption.IGNORE_CASE,
    )

    private fun isNumericOrShortDataCell(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (numericOrTickRegex.matches(t)) return true
        val digits = t.count { it.isDigit() }
        return digits > 0 && t.length <= 16
    }

    private fun isLikelyProseSentence(text: String): Boolean {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.size >= 7 && text.length >= 38
    }

    /**
     * Detects chart / graph / axis-tick soup (e.g. Y-axis numbers 0..100 + X-axis months/quarters
     * + floating data labels) so it isn't dumped into sentences.
     */
    private fun detectChartRegion(
        segments: List<VisualLine>,
        bodyFontSize: Float,
    ): List<CachedPdfTextBlock>? {
        if (segments.size < 6) return null
        val rows = groupSegmentsIntoRows(segments)
        // If it looks like a well-structured multi-row data table, let the table formatter handle it!
        if (isStructuredTableRows(rows, bodyFontSize)) return null

        val nonTitleSegs = ArrayList<VisualLine>()
        val titleSegs = ArrayList<VisualLine>()

        for (seg in segments) {
            val t = seg.text.trim()
            val isDescriptiveTitle =
                (t.length >= 14 && t.count { it.isLetter() } >= 10 &&
                    (seg.fontSize >= bodyFontSize * 1.05f || seg.isBold ||
                        t.startsWith("Figure", ignoreCase = true) ||
                        t.startsWith("Fig.", ignoreCase = true) ||
                        t.startsWith("Chart", ignoreCase = true) ||
                        t.startsWith("Graph", ignoreCase = true)))
            if (isDescriptiveTitle) {
                titleSegs.add(seg)
            } else {
                nonTitleSegs.add(seg)
            }
        }

        if (nonTitleSegs.size < 5) return null
        val proseCount = nonTitleSegs.count { isLikelyProseSentence(it.text) }
        if (proseCount > 1) return null

        val shortCount = nonTitleSegs.count { it.text.trim().length <= 12 }
        val tickCount = nonTitleSegs.count { numericOrTickRegex.matches(it.text.trim()) }
        val shortRatio = shortCount.toFloat() / nonTitleSegs.size.toFloat()
        val tickRatio = tickCount.toFloat() / nonTitleSegs.size.toFloat()

        if (shortRatio < 0.72f || tickRatio < 0.38f) return null

        val blocks = ArrayList<CachedPdfTextBlock>()
        for (tSeg in titleSegs.sortedByDescending { it.y }) {
            blocks.add(
                CachedPdfTextBlock(
                    text = tSeg.text.trim(),
                    isHeading = tSeg.isBold || tSeg.fontSize >= bodyFontSize * 1.1f,
                )
            )
        }
        blocks.add(CachedPdfTextBlock(text = "[Chart / Figure — tap Page to view]", isHeading = false))
        return blocks
    }

    private fun countWrappedProseTransitions(rows: List<List<VisualLine>>): Int {
        var wraps = 0
        for (i in 0 until rows.size - 1) {
            val r1 = rows[i]
            val r2 = rows[i + 1]
            if (r1.size != r2.size || r1.size != 2) continue
            for (c in 0 until 2) {
                val prev = r1[c].text.trim()
                val next = r2[c].text.trim()
                if (prev.isEmpty() || next.isEmpty()) continue
                val prevWords = prev.split(Regex("\\s+")).size
                val prevEndsSentence = prev.last() in ".!?:;"
                if (prevWords >= 3 && !prevEndsSentence && next.first().isLowerCase()) {
                    wraps++
                }
            }
        }
        return wraps
    }

    /**
     * Identifies genuine tabular grids while explicitly rejecting 2-column book prose
     * and side-by-side callout boxes (which belong to the vertical XY-cut splitter).
     */
    private fun isStructuredTableRows(
        rows: List<List<VisualLine>>,
        bodyFontSize: Float,
    ): Boolean {
        if (rows.size < 2) return false
        val threePlusRows = rows.count { it.size >= 3 }
        val twoPlusRows = rows.count { it.size >= 2 }

        // 3+ column tables (e.g., Plan | Price | Storage)
        if (threePlusRows >= 2) {
            val nonProseCells = rows.filter { it.size >= 3 }.flatten()
            val avgLen = nonProseCells.map { it.text.length }.average()
            if (avgLen <= 42.0) return true
        }

        // 2-column tables (e.g., Metric | Value, Term | Definition, Schedule | Time)
        if (twoPlusRows >= 3 && twoPlusRows >= (rows.size * 0.6f).toInt().coerceAtLeast(3)) {
            val multiRows = rows.filter { it.size >= 2 }
            // Reject 2-column prose & callout boxes with wrapped lowercase continuations
            val proseWraps = countWrappedProseTransitions(multiRows)
            if (proseWraps >= 2 || (multiRows.size <= 3 && proseWraps >= 1)) return false

            val col0 = multiRows.map { it[0].text.trim() }
            val col1 = multiRows.map { it[1].text.trim() }
            val col0NumericRatio = col0.count { isNumericOrShortDataCell(it) }.toFloat() / col0.size
            val col1NumericRatio = col1.count { isNumericOrShortDataCell(it) }.toFloat() / col1.size
            val hasNumericCol = col0NumericRatio >= 0.55f || col1NumericRatio >= 0.55f

            val firstRow = multiRows.first()
            val hasBoldHeader = firstRow.all { it.isBold || it.fontSize >= bodyFontSize * 1.06f }
            val avgCellLen = multiRows.flatten().map { it.text.length }.average()
            val col0ShortLabels = col0.all { it.split(Regex("\\s+")).size <= 3 && it.length <= 22 }

            if (hasNumericCol && avgCellLen <= 36.0) return true
            if (hasBoldHeader && avgCellLen <= 28.0 && proseWraps == 0) return true
            if (col0ShortLabels && avgCellLen <= 26.0 && proseWraps == 0) return true
        }

        return false
    }

    private data class ColumnSlot(
        var minX: Float,
        var maxX: Float,
    ) {
        val centerX: Float get() = (minX + maxX) * 0.5f
    }

    private fun buildTableColumnSlots(
        tableRows: List<List<VisualLine>>,
        bodyFontSize: Float,
    ): List<ColumnSlot> {
        val multiCellSegs = tableRows.filter { it.size >= 2 }.flatten()
        val sourceSegs = if (multiCellSegs.isNotEmpty()) multiCellSegs else tableRows.flatten()
        if (sourceSegs.isEmpty()) return emptyList()

        val sorted = sourceSegs.sortedBy { it.minX }
        val mergeGap = max(bodyFontSize * 0.45f, 4f)
        val slots = ArrayList<ColumnSlot>()
        for (seg in sorted) {
            val last = slots.lastOrNull()
            if (last != null && seg.minX <= last.maxX + mergeGap) {
                last.maxX = max(last.maxX, seg.maxX)
            } else {
                slots.add(ColumnSlot(seg.minX, seg.maxX))
            }
        }
        return slots
    }

    private fun bestColumnSlotIndex(seg: VisualLine, slots: List<ColumnSlot>): Int {
        if (slots.size <= 1) return 0
        var bestIdx = 0
        var bestOverlap = -1f
        for (i in slots.indices) {
            val slot = slots[i]
            val overlap = min(seg.maxX, slot.maxX) - max(seg.minX, slot.minX)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                bestIdx = i
            }
        }
        if (bestOverlap > 0f) return bestIdx
        val segCenter = (seg.minX + seg.maxX) * 0.5f
        return slots.indices.minByOrNull { i ->
            min(
                abs(seg.minX - slots[i].minX),
                abs(segCenter - slots[i].centerX),
            )
        } ?: 0
    }

    private fun formatTableRows(
        rows: List<List<VisualLine>>,
        bodyFontSize: Float,
    ): List<CachedPdfTextBlock> {
        val blocks = ArrayList<CachedPdfTextBlock>()
        var dataRowsStartIdx = 0

        // Separate any leading single-line table title (e.g., "Table 1: Quarterly Results")
        if (rows.size >= 3 && rows[0].size == 1) {
            val titleSeg = rows[0][0]
            blocks.add(
                CachedPdfTextBlock(
                    text = titleSeg.text.trim(),
                    isHeading = titleSeg.isBold || titleSeg.fontSize >= bodyFontSize * 1.08f,
                )
            )
            dataRowsStartIdx = 1
        }

        val rawTableRows = rows.subList(dataRowsStartIdx, rows.size).filter { it.isNotEmpty() }
        if (rawTableRows.isEmpty()) return blocks

        // 1. Cluster all multi-cell X-intervals into canonical left-to-right column slots
        val slots = buildTableColumnSlots(rawTableRows, bodyFontSize)
        val numCols = slots.size.coerceAtLeast(1)

        data class AlignedRow(
            val y: Float,
            val cells: Array<String>,
            val isAllBoldOrLarge: Boolean,
        ) {
            fun occupiedCount(): Int = cells.count { it.isNotBlank() }
        }

        // 2. Align every visual row into its exact column slots (preserving empty cells!)
        val alignedRows = ArrayList<AlignedRow>(rawTableRows.size)
        for (row in rawTableRows) {
            val cells = Array(numCols) { "" }
            val rowY = row.first().y
            for (seg in row.sortedBy { it.minX }) {
                val colIdx = bestColumnSlotIndex(seg, slots).coerceIn(0, numCols - 1)
                val segTxt = seg.text.trim()
                if (segTxt.isNotEmpty()) {
                    cells[colIdx] = if (cells[colIdx].isEmpty()) segTxt else "${cells[colIdx]} $segTxt"
                }
            }
            val isAllBoldOrLarge = row.all { it.isBold || it.fontSize >= bodyFontSize * 1.06f }
            val current = AlignedRow(rowY, cells, isAllBoldOrLarge)

            // Merge wrapped continuation rows into the exact same column(s) of the previous row
            val prev = alignedRows.lastOrNull()
            val dy = if (prev != null) prev.y - current.y else Float.POSITIVE_INFINITY
            val isTightWrap = prev != null &&
                dy > 0f &&
                dy <= max(bodyFontSize * 1.85f, 21f) &&
                current.occupiedCount() < prev.occupiedCount() &&
                current.cells[0].isBlank() &&
                (0 until numCols).all { c -> current.cells[c].isBlank() || prev.cells[c].isNotBlank() }

            val isSingleCellContinuation = prev != null &&
                dy > 0f &&
                dy <= max(bodyFontSize * 1.85f, 21f) &&
                current.occupiedCount() == 1 &&
                prev.occupiedCount() >= 2 &&
                !current.isAllBoldOrLarge &&
                (0 until numCols).any { c -> current.cells[c].isNotBlank() && prev.cells[c].isNotBlank() }

            if (prev != null && (isTightWrap || isSingleCellContinuation)) {
                for (c in 0 until numCols) {
                    val add = current.cells[c]
                    if (add.isNotBlank()) {
                        prev.cells[c] = if (prev.cells[c].isBlank()) {
                            add
                        } else {
                            "${prev.cells[c]} $add".replace(Regex("\\s+"), " ").trim()
                        }
                    }
                }
            } else {
                alignedRows.add(current)
            }
        }

        if (alignedRows.isEmpty()) return blocks

        // 3. Detect header row using aligned column slots
        val firstRow = alignedRows.first()
        val secondRow = alignedRows.getOrNull(1)
        val firstNonBlank = firstRow.cells.filter { it.isNotBlank() }
        val firstRowHasDigits = firstNonBlank.any { isNumericOrShortDataCell(it) }
        val secondRowHasDigits = secondRow?.cells?.any { it.isNotBlank() && isNumericOrShortDataCell(it) } == true
        val hasHeaderRow = alignedRows.size >= 2 && firstNonBlank.size >= 2 && (
            firstRow.isAllBoldOrLarge ||
                (!firstRowHasDigits && secondRowHasDigits)
            )

        val headers: Array<String>? = if (hasHeaderRow) firstRow.cells else null
        if (headers != null) {
            blocks.add(
                CachedPdfTextBlock(
                    text = headers.filter { it.isNotBlank() }.joinToString(" | "),
                    isHeading = true,
                )
            )
        }

        // 4. Emit every data row with exact column-to-header mapping so missing cells NEVER shift columns
        val startBody = if (headers != null) 1 else 0
        for (rIdx in startBody until alignedRows.size) {
            val cells = alignedRows[rIdx].cells
            val populatedCols = (0 until numCols).filter { cells[it].isNotBlank() }
            if (populatedCols.isEmpty()) continue

            val hasGapsWithHeaders = headers != null && numCols >= 3 && populatedCols.size < numCols
            val totalLen = populatedCols.sumOf { cells[it].length }

            val formatted = when {
                populatedCols.size == 1 -> {
                    val c = populatedCols[0]
                    val hdr = headers?.getOrNull(c)?.takeIf { it.isNotBlank() }
                    if (hdr != null && c > 0) "• $hdr: ${cells[c]}" else cells[c]
                }
                numCols == 2 && populatedCols.size == 2 -> {
                    "• ${cells[populatedCols[0]]} — ${cells[populatedCols[1]]}"
                }
                headers != null && (hasGapsWithHeaders || totalLen > 48) -> {
                    val primaryCol = populatedCols.first()
                    val primaryHdr = headers.getOrNull(primaryCol)?.takeIf { it.isNotBlank() }
                    val primaryText = if (primaryCol > 0 && primaryHdr != null) {
                        "$primaryHdr: ${cells[primaryCol]}"
                    } else {
                        cells[primaryCol]
                    }
                    val details = populatedCols.drop(1).joinToString("\n") { c ->
                        val hdr = headers.getOrNull(c)?.takeIf { it.isNotBlank() }
                        if (hdr != null) "$hdr: ${cells[c]}" else cells[c]
                    }
                    "• $primaryText\n$details"
                }
                else -> "• ${populatedCols.joinToString(" | ") { cells[it] }}"
            }
            blocks.add(CachedPdfTextBlock(text = formatted, isHeading = false))
        }

        return blocks
    }

    private fun reflowRegionToBlocks(
        region: List<VisualLine>,
        pageBodyFontSize: Float,
    ): List<CachedPdfTextBlock> {
        if (region.isEmpty()) return emptyList()

        // 1. Whole-region chart check
        detectChartRegion(region, pageBodyFontSize)?.let { return it }

        // 2. Group into visual rows; check if the entire region or a contiguous sub-slice is a table
        val rows = groupSegmentsIntoRows(region)
        if (isStructuredTableRows(rows, pageBodyFontSize)) {
            return formatTableRows(rows, pageBodyFontSize)
        }

        // 3. Scan for an embedded table block sitting directly between prose paragraphs
        val result = ArrayList<CachedPdfTextBlock>()
        var i = 0
        val pendingProse = ArrayList<VisualLine>()

        fun flushProse() {
            if (pendingProse.isEmpty()) return
            val mergedLines = mergeSameYSegments(pendingProse)
            result.addAll(mergeLinesToBlocks(mergedLines, pageBodyFontSize, checkVerticalGaps = true))
            pendingProse.clear()
        }

        while (i < rows.size) {
            if (rows[i].size >= 2) {
                var end = i + 1
                while (end < rows.size) {
                    if (rows[end].size >= 2) {
                        end++
                    } else if (end + 1 < rows.size && rows[end + 1].size >= 2) {
                        // Allow a single wrapped continuation line inside the table
                        val dy = rows[end - 1].first().y - rows[end].first().y
                        if (dy > 0f && dy <= max(pageBodyFontSize * 1.9f, 22f)) {
                            end++
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }
                val slice = rows.subList(i, end)
                if (isStructuredTableRows(slice, pageBodyFontSize)) {
                    flushProse()
                    result.addAll(formatTableRows(slice, pageBodyFontSize))
                    i = end
                    continue
                }
            }
            pendingProse.addAll(rows[i])
            i++
        }
        flushProse()
        return result
    }

    private fun mergeSameYSegments(region: List<VisualLine>): List<VisualLine> {
        if (region.size <= 1) return region
        val sorted = region.sortedWith(compareByDescending<VisualLine> { it.y }.thenBy { it.minX })
        val out = ArrayList<VisualLine>()
        var current = sorted.first()
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val tolY = max(1.8f, min(current.fontSize, next.fontSize) * 0.34f)
            if (abs(current.y - next.y) <= tolY) {
                val cLen = current.text.count { !it.isWhitespace() }.coerceAtLeast(1)
                val nLen = next.text.count { !it.isWhitespace() }.coerceAtLeast(1)
                val combinedBf = (current.boldFraction * cLen + next.boldFraction * nLen) / (cLen + nLen)
                val nextOffset = current.text.length + 1
                val mergedBold = buildList {
                    addAll(current.boldRanges)
                    next.boldRanges.forEach { add(it + nextOffset) }
                }
                current = VisualLine(
                    y = current.y,
                    minX = min(current.minX, next.minX),
                    maxX = max(current.maxX, next.maxX),
                    fontSize = max(current.fontSize, next.fontSize),
                    text = "${current.text} ${next.text}",
                    isBold = combinedBf >= 0.85f,
                    boldFraction = combinedBf,
                    boldRanges = mergedBold,
                )
            } else {
                out.add(current)
                current = next
            }
        }
        out.add(current)
        return out
    }

    /**
     * Recursive XY-Cut layout analyzer:
     * 1. Protects structured tables & charts from being sliced vertically into columns.
     * 2. Tries a clean full-height vertical gutter split (e.g. 2 columns or body + sidebar box).
     * 3. Otherwise tries a clean horizontal whitespace band split (isolating headers, footers, tables, or stacked boxes).
     * 4. If a single full-width heading/footer spans across columns without a huge vertical gap,
     *    peels off the spanning line(s) at the top or bottom and retries the vertical column split!
     */
    private fun segmentRegions(
        segments: List<VisualLine>,
        bodyFontSize: Float,
        depth: Int,
    ): List<List<VisualLine>> {
        if (segments.size <= 3 || depth >= 6) return listOf(segments)

        // 0. Never slice an intact table or chart vertically into separate columns
        val wholeRows = groupSegmentsIntoRows(segments)
        if (isStructuredTableRows(wholeRows, bodyFontSize) || detectChartRegion(segments, bodyFontSize) != null) {
            return listOf(segments)
        }

        // 1. Clean full-height vertical gutter cut (left region completely before right region)
        val xCut = findBestVerticalGutter(segments, bodyFontSize)
        if (xCut != null) {
            val left = segments.filter { it.maxX <= xCut + 1f }
            val right = segments.filter { it.minX >= xCut - 1f }
            if (left.isNotEmpty() && right.isNotEmpty() && left.size + right.size == segments.size) {
                return segmentRegions(left, bodyFontSize, depth + 1) +
                    segmentRegions(right, bodyFontSize, depth + 1)
            }
        }

        // 2. Clean horizontal band cut on large whitespace gaps (separates full-width titles/boxes/tables/charts)
        val byY = segments.sortedWith(compareByDescending<VisualLine> { it.y }.thenBy { it.minX })
        val yBandThreshold = max(bodyFontSize * 2.4f, 26f)
        var bestYCutIdx = -1
        var bestYGap = 0f
        for (i in 1 until byY.size) {
            val gap = byY[i - 1].y - byY[i].y
            if (gap > yBandThreshold && gap > bestYGap) {
                bestYGap = gap
                bestYCutIdx = i
            }
        }
        if (bestYCutIdx > 0) {
            val top = byY.subList(0, bestYCutIdx)
            val bottom = byY.subList(bestYCutIdx, byY.size)
            val topInteresting = findBestVerticalGutter(top, bodyFontSize) != null ||
                isStructuredTableRows(groupSegmentsIntoRows(top), bodyFontSize) ||
                detectChartRegion(top, bodyFontSize) != null
            val bottomInteresting = findBestVerticalGutter(bottom, bodyFontSize) != null ||
                isStructuredTableRows(groupSegmentsIntoRows(bottom), bodyFontSize) ||
                detectChartRegion(bottom, bodyFontSize) != null
            if (topInteresting || bottomInteresting) {
                return segmentRegions(top, bodyFontSize, depth + 1) +
                    segmentRegions(bottom, bodyFontSize, depth + 1)
            }
        }

        // 3. Peel off wide spanning lines at top/bottom (e.g. tight title directly above 2 columns or table)
        val regionMinX = segments.minOf { it.minX }
        val regionMaxX = segments.maxOf { it.maxX }
        val regionWidth = regionMaxX - regionMinX
        if (regionWidth > bodyFontSize * 12f) {
            val midX = (regionMinX + regionMaxX) / 2f
            val firstNonSpan = byY.indexOfFirst { !(it.minX < midX && it.maxX > midX && (it.maxX - it.minX) > regionWidth * 0.6f) }
            if (firstNonSpan in 1 until (byY.size - 3)) {
                val topSpan = byY.subList(0, firstNonSpan)
                val rest = byY.subList(firstNonSpan, byY.size)
                val restInteresting = findBestVerticalGutter(rest, bodyFontSize) != null ||
                    isStructuredTableRows(groupSegmentsIntoRows(rest), bodyFontSize)
                if (restInteresting) {
                    return listOf(topSpan) + segmentRegions(rest, bodyFontSize, depth + 1)
                }
            }
            val lastNonSpan = byY.indexOfLast { !(it.minX < midX && it.maxX > midX && (it.maxX - it.minX) > regionWidth * 0.6f) }
            if (lastNonSpan in 3 until (byY.size - 1)) {
                val mainPart = byY.subList(0, lastNonSpan + 1)
                val bottomSpan = byY.subList(lastNonSpan + 1, byY.size)
                val mainInteresting = findBestVerticalGutter(mainPart, bodyFontSize) != null ||
                    isStructuredTableRows(groupSegmentsIntoRows(mainPart), bodyFontSize)
                if (mainInteresting) {
                    return segmentRegions(mainPart, bodyFontSize, depth + 1) + listOf(bottomSpan)
                }
            }
        }

        return listOf(segments)
    }

    private fun findBestVerticalGutter(
        segments: List<VisualLine>,
        bodyFontSize: Float,
    ): Float? {
        if (segments.size < 4) return null
        val minGutterWidth = max(bodyFontSize * 1.4f, 14f)

        // Sort unique candidate left boundaries by xEnd
        val sortedByEnd = segments.sortedBy { it.maxX }
        var bestMid: Float? = null
        var bestWidth = 0f

        for (i in 0 until sortedByEnd.size - 1) {
            val gapLeft = sortedByEnd[i].maxX
            // Find the leftmost segment starting strictly to the right of gapLeft
            var gapRight = Float.POSITIVE_INFINITY
            var leftCount = 0
            var rightCount = 0
            var crossed = false
            var leftMinY = Float.POSITIVE_INFINITY
            var leftMaxY = Float.NEGATIVE_INFINITY
            var rightMinY = Float.POSITIVE_INFINITY
            var rightMaxY = Float.NEGATIVE_INFINITY

            for (seg in segments) {
                when {
                    seg.maxX <= gapLeft + 0.5f -> {
                        leftCount++
                        if (seg.y < leftMinY) leftMinY = seg.y
                        if (seg.y > leftMaxY) leftMaxY = seg.y
                    }
                    seg.minX > gapLeft -> {
                        rightCount++
                        if (seg.minX < gapRight) gapRight = seg.minX
                        if (seg.y < rightMinY) rightMinY = seg.y
                        if (seg.y > rightMaxY) rightMaxY = seg.y
                    }
                    else -> {
                        crossed = true
                        break
                    }
                }
            }
            if (crossed || leftCount < 2 || rightCount < 2 || !gapRight.isFinite()) continue

            val gutterWidth = gapRight - gapLeft
            if (gutterWidth < minGutterWidth) continue

            // Ensure left and right actually overlap vertically (side-by-side columns/boxes)
            val verticalOverlap = min(leftMaxY, rightMaxY) >= max(leftMinY, rightMinY) - bodyFontSize
            if (!verticalOverlap) continue

            if (gutterWidth > bestWidth) {
                bestWidth = gutterWidth
                bestMid = (gapLeft + gapRight) / 2f
            }
        }
        return bestMid
    }

    private val bulletStartRegex = Regex("""^(?:•|▪|[-–—]\s+|\d+[.)]\s+)""")
    private val structuralCapsHeadingRegex = Regex(
        """^(?:CHAPTER|PART|SECTION|BOOK|PROLOGUE|EPILOGUE|INTRODUCTION|CONCLUSION|APPENDIX|PREFACE|FOREWORD|SUMMARY|CONTENTS)\b""",
    )

    private fun mergeLinesToBlocks(
        lines: List<VisualLine>,
        pageBodyFontSize: Float,
        checkVerticalGaps: Boolean,
    ): List<CachedPdfTextBlock> {
        if (lines.isEmpty()) return emptyList()

        val bodyLineGaps = (1 until lines.size)
            .filter { i ->
                abs(lines[i - 1].fontSize - pageBodyFontSize) <= 1.5f &&
                    abs(lines[i].fontSize - pageBodyFontSize) <= 1.5f
            }
            .map { lines[it - 1].y - lines[it].y }
            .filter { it > pageBodyFontSize * 0.75f && it < pageBodyFontSize * 2.15f }
            .sorted()
        val normalLineSpacing = if (bodyLineGaps.isNotEmpty()) {
            bodyLineGaps[bodyLineGaps.size / 3]
        } else {
            pageBodyFontSize * 1.35f
        }

        val bodyLeftMargins = lines.filter { abs(it.fontSize - pageBodyFontSize) <= 1.5f }.map { it.minX }.sorted()
        val typicalLeftMargin = if (bodyLeftMargins.isNotEmpty()) bodyLeftMargins[bodyLeftMargins.size / 4] else 0f

        // Precompute heading flags with neighbor awareness so bold/large/structural headings
        // never bleed into surrounding body sentences while avoiding false positives on long bold paragraphs.
        val isHeadingFlags = BooleanArray(lines.size)
        for (i in lines.indices) {
            val line = lines[i]
            val text = line.text
            val isBullet = bulletStartRegex.containsMatchIn(text)
            val endsWithCommaOrSemi = text.endsWith(",") || text.endsWith(";")

            val isLargerFont = line.fontSize >= pageBodyFontSize * 1.14f && text.length <= 120 && !isBullet
            val isBoldLarger = line.isBold && line.fontSize >= pageBodyFontSize * 1.06f && text.length <= 120 && !isBullet

            val isBoldStandalone = if (line.isBold && line.boldFraction >= 0.88f && text.length in 2..95 && !endsWithCommaOrSemi && !isBullet) {
                // Count consecutive bold lines around i; 1-2 bold lines adjacent to body text = heading,
                // while 3+ consecutive bold lines of body length is likely a full bold callout/blockquote.
                var runStart = i
                while (runStart > 0 && lines[runStart - 1].isBold && abs(lines[runStart - 1].fontSize - line.fontSize) <= 1.2f) {
                    runStart--
                }
                var runEnd = i
                while (runEnd + 1 < lines.size && lines[runEnd + 1].isBold && abs(lines[runEnd + 1].fontSize - line.fontSize) <= 1.2f) {
                    runEnd++
                }
                val boldRunLen = runEnd - runStart + 1
                val multiSentenceInside = Regex("""[.!?]\s+[A-Z]""").findAll(text).count() >= 2
                boldRunLen <= 2 && !multiSentenceInside
            } else {
                false
            }

            val isAllCapsHeading = if (!isLargerFont && !isBoldLarger && !isBoldStandalone &&
                text.length in 3..70 && !endsWithCommaOrSemi && !isBullet
            ) {
                val letterCount = text.count { it.isLetter() }
                val hasLower = text.any { it.isLowerCase() }
                if (letterCount >= 3 && !hasLower) {
                    val gapAbove = if (i > 0) lines[i - 1].y - line.y else Float.POSITIVE_INFINITY
                    val gapBelow = if (i + 1 < lines.size) line.y - lines[i + 1].y else Float.POSITIVE_INFINITY
                    val hasVisualSeparation = gapAbove > normalLineSpacing * 1.28f && gapBelow > normalLineSpacing * 1.28f
                    hasVisualSeparation || structuralCapsHeadingRegex.containsMatchIn(text)
                } else {
                    false
                }
            } else {
                false
            }

            isHeadingFlags[i] = isLargerFont || isBoldLarger || isBoldStandalone || isAllCapsHeading
        }

        val blocks = ArrayList<CachedPdfTextBlock>()
        val paraBuf = StringBuilder()
        val paraBold = ArrayList<Int>()
        var currentIsHeading = false

        fun appendLineWithBold(line: VisualLine, offset: Int) {
            paraBuf.append(line.text)
            if (!currentIsHeading && line.boldRanges.size >= 2) {
                var bi = 0
                while (bi + 1 < line.boldRanges.size) {
                    val s = offset + line.boldRanges[bi]
                    val e = offset + line.boldRanges[bi + 1]
                    if (e > s) {
                        // Merge adjacent bold spans separated by 0..1 chars (e.g., wrapped bold phrase)
                        if (paraBold.size >= 2 && s <= paraBold[paraBold.lastIndex] + 1) {
                            paraBold[paraBold.lastIndex] = max(paraBold[paraBold.lastIndex], e)
                        } else {
                            paraBold.add(s)
                            paraBold.add(e)
                        }
                    }
                    bi += 2
                }
            }
        }

        fun flushParagraph() {
            val raw = paraBuf.toString().trim()
            if (raw.isNotEmpty()) {
                val trimLead = paraBuf.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                val validBold = if (currentIsHeading || paraBold.size < 2) {
                    emptyList()
                } else {
                    buildList {
                        var bi = 0
                        while (bi + 1 < paraBold.size) {
                            val s = (paraBold[bi] - trimLead).coerceIn(0, raw.length)
                            val e = (paraBold[bi + 1] - trimLead).coerceIn(s, raw.length)
                            if (e > s) {
                                add(s)
                                add(e)
                            }
                            bi += 2
                        }
                    }
                }
                blocks.add(
                    CachedPdfTextBlock(
                        text = raw,
                        isHeading = currentIsHeading,
                        boldRanges = validBold,
                    )
                )
            }
            paraBuf.clear()
            paraBold.clear()
            currentIsHeading = false
        }

        fun isBoldLeadIn(line: VisualLine): Boolean {
            if (line.isBold || line.boldRanges.size < 2) return false
            val firstStart = line.boldRanges[0]
            val firstEnd = line.boldRanges[1]
            if (firstStart > 2 || firstEnd !in 2..52 || firstEnd >= line.text.length - 4) return false
            val prefix = line.text.substring(firstStart, firstEnd).trim()
            val afterChar = line.text.getOrNull(firstEnd)
            return prefix.endsWith(":") || prefix.endsWith(".") || prefix.endsWith("—") ||
                afterChar == ':' || afterChar == '.' || afterChar == '—' || afterChar == '-'
        }

        for ((idx, line) in lines.withIndex()) {
            val isHeadingLine = isHeadingFlags[idx]
            if (idx == 0) {
                currentIsHeading = isHeadingLine
                appendLineWithBold(line, 0)
                continue
            }

            val prev = lines[idx - 1]
            val dy = prev.y - line.y
            val largeVerticalGap = checkVerticalGaps && (dy > normalLineSpacing * 1.48f || dy < -pageBodyFontSize * 0.6f)
            val prevEndedSentence = prev.text.endsWith(".") || prev.text.endsWith("?") || prev.text.endsWith("!") ||
                prev.text.endsWith("\"") || prev.text.endsWith("”") || prev.text.endsWith("’")
            val isIndentedNewPara = !isHeadingLine &&
                line.minX > typicalLeftMargin + pageBodyFontSize * 0.9f &&
                prevEndedSentence
            val isBoldLeadInStart = !isHeadingLine && !currentIsHeading &&
                isBoldLeadIn(line) &&
                (prevEndedSentence || dy > normalLineSpacing * 1.15f)
            val styleChanged = isHeadingLine != currentIsHeading
            val distinctHeadingTier = isHeadingLine && currentIsHeading && (
                abs(prev.fontSize - line.fontSize) > max(prev.fontSize, line.fontSize) * 0.18f ||
                    prev.isBold != line.isBold
                )
            val bulletStart = bulletStartRegex.containsMatchIn(line.text)

            if (largeVerticalGap || isIndentedNewPara || isBoldLeadInStart || styleChanged || distinctHeadingTier || bulletStart) {
                flushParagraph()
                currentIsHeading = isHeadingLine
                appendLineWithBold(line, 0)
            } else {
                // Smoothly join wrapped lines (and de-hyphenate broken words like "exam-" + "ple")
                val curStr = paraBuf.toString()
                if (curStr.length >= 2 &&
                    curStr.endsWith("-") &&
                    curStr[curStr.length - 2].isLetter() &&
                    line.text.firstOrNull()?.isLowerCase() == true
                ) {
                    paraBuf.deleteCharAt(paraBuf.length - 1)
                    if (paraBold.size >= 2 && paraBold[paraBold.lastIndex] > paraBuf.length) {
                        paraBold[paraBold.lastIndex] = paraBuf.length
                    }
                    appendLineWithBold(line, paraBuf.length)
                } else {
                    if (paraBuf.isNotEmpty() && !paraBuf.last().isWhitespace()) {
                        paraBuf.append(' ')
                    }
                    appendLineWithBold(line, paraBuf.length)
                }
            }
        }
        flushParagraph()

        return blocks
    }

    private fun normalizeLigatures(s: String): String {
        if (s.none { it in '\uFB00'..'\uFB06' || it == '\u00AD' }) return s
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '\uFB00' -> sb.append("ff")
                '\uFB01' -> sb.append("fi")
                '\uFB02' -> sb.append("fl")
                '\uFB03' -> sb.append("ffi")
                '\uFB04' -> sb.append("ffl")
                '\uFB05', '\uFB06' -> sb.append("st")
                '\u00AD' -> Unit // strip soft hyphen
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // -------------------------------------------------------------------------
    // Standard PDF Character Encoding Tables & Adobe Glyph List Essentials
    // -------------------------------------------------------------------------

    private val WIN_ANSI_TABLE: Array<String> = Array(256) { i ->
        when (i) {
            0x80 -> "\u20AC" // Euro
            0x82 -> "\u201A"
            0x83 -> "\u0192"
            0x84 -> "\u201E"
            0x85 -> "\u2026" // ellipsis
            0x86 -> "\u2020"
            0x87 -> "\u2021"
            0x88 -> "\u02C6"
            0x89 -> "\u2030"
            0x8A -> "\u0160"
            0x8B -> "\u2039"
            0x8C -> "\u0152"
            0x8E -> "\u017D"
            0x91 -> "\u2018" // left single quote
            0x92 -> "\u2019" // right single quote
            0x93 -> "\u201C" // left double quote
            0x94 -> "\u201D" // right double quote
            0x95 -> "\u2022" // bullet
            0x96 -> "\u2013" // en-dash
            0x97 -> "\u2014" // em-dash
            0x98 -> "\u02DC"
            0x99 -> "\u2122"
            0x9A -> "\u0161"
            0x9B -> "\u203A"
            0x9C -> "\u0153"
            0x9E -> "\u017E"
            0x9F -> "\u0178"
            in 0x20..0x7E, in 0xA0..0xFF -> i.toChar().toString()
            0x09, 0x0A, 0x0D -> " "
            else -> ""
        }
    }

    private val MAC_ROMAN_TABLE: Array<String> = Array(256) { i ->
        when (i) {
            0x80 -> "Ä"; 0x81 -> "Å"; 0x82 -> "Ç"; 0x83 -> "É"; 0x84 -> "Ñ"; 0x85 -> "Ö"; 0x86 -> "Ü"
            0x87 -> "á"; 0x88 -> "à"; 0x89 -> "â"; 0x8A -> "ä"; 0x8B -> "ã"; 0x8C -> "å"; 0x8D -> "ç"
            0x8E -> "é"; 0x8F -> "è"; 0x90 -> "ê"; 0x91 -> "ë"; 0x92 -> "í"; 0x93 -> "ì"; 0x94 -> "î"
            0x95 -> "ï"; 0x96 -> "ñ"; 0x97 -> "ó"; 0x98 -> "ò"; 0x99 -> "ô"; 0x9A -> "ö"; 0x9B -> "õ"
            0x9C -> "ú"; 0x9D -> "ù"; 0x9E -> "û"; 0x9F -> "ü"
            0xA5 -> "•"; 0xC9 -> "…"
            0xD0 -> "–"; 0xD1 -> "—"; 0xD2 -> "“"; 0xD3 -> "”"; 0xD4 -> "‘"; 0xD5 -> "’"
            in 0x20..0x7E -> i.toChar().toString()
            0x09, 0x0A, 0x0D -> " "
            else -> WIN_ANSI_TABLE[i]
        }
    }

    private fun glyphNameToUnicode(name: String): String? {
        if (name.length == 1) return name
        if (name.startsWith("uni") && name.length >= 7) {
            val hex = name.substring(3)
            if (hex.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) {
                return decodeUtf16BeHex(hex).ifEmpty { null }
            }
        }
        return GLYPH_MAP[name]
    }

    private val GLYPH_MAP: Map<String, String> = mapOf(
        "space" to " ", "nbspace" to " ", "exclam" to "!", "quotedbl" to "\"", "numbersign" to "#",
        "dollar" to "$", "percent" to "%", "ampersand" to "&", "quotesingle" to "'",
        "parenleft" to "(", "parenright" to ")", "asterisk" to "*", "plus" to "+", "comma" to ",",
        "hyphen" to "-", "minus" to "-", "period" to ".", "slash" to "/",
        "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9",
        "colon" to ":", "semicolon" to ";", "less" to "<", "equal" to "=", "greater" to ">",
        "question" to "?", "at" to "@", "bracketleft" to "[", "backslash" to "\\",
        "bracketright" to "]", "asciicircum" to "^", "underscore" to "_", "grave" to "`",
        "braceleft" to "{", "bar" to "|", "braceright" to "}", "asciitilde" to "~",
        "fi" to "fi", "fl" to "fl", "ff" to "ff", "ffi" to "ffi", "ffl" to "ffl",
        "endash" to "–", "emdash" to "—", "figuredash" to "–",
        "quoteleft" to "‘", "quoteright" to "’", "quotedblleft" to "“", "quotedblright" to "”",
        "quotesinglbase" to "‚", "quotedblbase" to "„", "guillemotleft" to "«", "guillemotright" to "»",
        "bullet" to "•", "ellipsis" to "…", "dagger" to "†", "daggerdbl" to "‡",
        "trademark" to "™", "copyright" to "©", "registered" to "®", "section" to "§",
        "paragraph" to "¶", "degree" to "°", "multiply" to "×", "divide" to "÷",
        "plusminus" to "±", "Euro" to "€", "sterling" to "£", "yen" to "¥", "cent" to "¢",
        "Agrave" to "À", "Aacute" to "Á", "Acircumflex" to "Â", "Atilde" to "Ã", "Adieresis" to "Ä",
        "Aring" to "Å", "AE" to "Æ", "Ccedilla" to "Ç", "Egrave" to "È", "Eacute" to "É",
        "Ecircumflex" to "Ê", "Edieresis" to "Ë", "Igrave" to "Ì", "Iacute" to "Í",
        "Icircumflex" to "Î", "Idieresis" to "Ï", "Ntilde" to "Ñ", "Ograve" to "Ò",
        "Oacute" to "Ó", "Ocircumflex" to "Ô", "Otilde" to "Õ", "Odieresis" to "Ö",
        "Ugrave" to "Ù", "Uacute" to "Ú", "Ucircumflex" to "Û", "Udieresis" to "Ü",
        "agrave" to "à", "aacute" to "á", "acircumflex" to "â", "atilde" to "ã", "adieresis" to "ä",
        "aring" to "å", "ae" to "æ", "ccedilla" to "ç", "egrave" to "è", "eacute" to "é",
        "ecircumflex" to "ê", "edieresis" to "ë", "igrave" to "ì", "iacute" to "í",
        "icircumflex" to "î", "idieresis" to "ï", "ntilde" to "ñ", "ograve" to "ò",
        "oacute" to "ó", "ocircumflex" to "ô", "otilde" to "õ", "odieresis" to "ö",
        "ugrave" to "ù", "uacute" to "ú", "ucircumflex" to "û", "udieresis" to "ü",
        "ydieresis" to "ÿ", "germandbls" to "ß", "OE" to "Œ", "oe" to "œ",
    )
}
