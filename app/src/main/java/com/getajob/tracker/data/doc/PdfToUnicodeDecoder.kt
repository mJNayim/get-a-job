package com.getajob.tracker.data.doc

/**
 * Pure-Kotlin bounded `/ToUnicode` CMap decoder for modern digital Bengali & mixed-script PDFs.
 *
 * Bangladesh government circulars and Teletalk-generated PDFs frequently store Unicode Bengali
 * inside Type0/CID font streams using `<XXXX>` glyph IDs mapped via `/ToUnicode` CMaps.
 * Without decoding those CMaps, naive PDF text extraction produces garbled Latin-1 bytes or
 * empty output and falls back to slower OCR.
 *
 * Supports:
 * - `beginbfchar` / `endbfchar` mappings (`<src> <dst>`)
 * - `beginbfrange` / `endbfrange` linear ranges (`<start> <end> <dstStart>`)
 * - `beginbfrange` / `endbfrange` array ranges (`<start> <end> [<dst1> <dst2> ...]`)
 * - Multi-codeunit UTF-16BE destinations (essential for Bengali conjuncts/matras!)
 * - Strict safety caps (max entries, max codepoint span) against malformed PDFs.
 */
object PdfToUnicodeDecoder {

    private const val MAX_CMAP_ENTRIES = 16_384
    private const val MAX_RANGE_SPAN = 512

    private val BFCHAR_BLOCK = Regex("""beginbfchar\s+(.*?)\s*endbfchar""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val BFRANGE_BLOCK = Regex("""beginbfrange\s+(.*?)\s*endbfrange""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val BFCHAR_PAIR = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
    private val BFRANGE_ARRAY = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*\[(.*?)]""", setOf(RegexOption.DOT_MATCHES_ALL))
    private val BFRANGE_LINEAR = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
    private val HEX_TOKEN = Regex("""<([0-9A-Fa-f]+)>""")

    data class CMapTable(
        private val mapping: Map<Int, String>,
        val codeByteLength: Int
    ) {
        val size: Int get() = mapping.size

        fun decodeHexString(hex: String): String? {
            if (mapping.isEmpty() || hex.isEmpty()) return null
            val clean = hex.replace(Regex("""\s+"""), "")
            if (clean.isEmpty() || clean.length % 2 != 0) return null
            val unitHexLen = codeByteLength * 2
            if (unitHexLen <= 0 || clean.length % unitHexLen != 0) return null

            val out = StringBuilder()
            var hits = 0
            var total = 0
            var pos = 0
            while (pos + unitHexLen <= clean.length) {
                val code = clean.substring(pos, pos + unitHexLen).toIntOrNull(16) ?: return null
                total++
                val mapped = mapping[code]
                if (mapped != null) {
                    out.append(mapped)
                    hits++
                }
                pos += unitHexLen
            }
            if (total == 0 || hits == 0) return null
            // Require at least half of glyphs decoded cleanly to avoid random false hits.
            return if (hits * 2 >= total) out.toString() else null
        }
    }

    /** Checks whether a decompressed PDF stream looks like a `/ToUnicode` CMap stream. */
    fun looksLikeCMap(text: String): Boolean {
        return text.contains("beginbfchar") || text.contains("beginbfrange")
    }

    /** Parses one or more CMap stream texts into a merged glyph-code -> Unicode lookup table. */
    fun parseCMaps(streamTexts: List<String>): CMapTable {
        val merged = HashMap<Int, String>()
        var oneByteCount = 0
        var twoByteCount = 0

        for (raw in streamTexts) {
            if (!looksLikeCMap(raw) || merged.size >= MAX_CMAP_ENTRIES) continue

            for (block in BFCHAR_BLOCK.findAll(raw)) {
                val body = block.groupValues[1]
                for (m in BFCHAR_PAIR.findAll(body)) {
                    if (merged.size >= MAX_CMAP_ENTRIES) break
                    val srcHex = m.groupValues[1]
                    val dstHex = m.groupValues[2]
                    val srcCode = srcHex.toIntOrNull(16) ?: continue
                    val dstStr = decodeUtf16BeHex(dstHex) ?: continue
                    if (srcHex.length == 2) oneByteCount++
                    else if (srcHex.length >= 4) twoByteCount++
                    merged[srcCode] = dstStr
                }
            }

            for (block in BFRANGE_BLOCK.findAll(raw)) {
                val body = block.groupValues[1]
                // Parse array ranges first so they aren't partially consumed.
                val consumedSpans = mutableListOf<IntRange>()
                for (m in BFRANGE_ARRAY.findAll(body)) {
                    consumedSpans.add(m.range)
                    val startHex = m.groupValues[1]
                    val endHex = m.groupValues[2]
                    val start = startHex.toIntOrNull(16) ?: continue
                    val end = endHex.toIntOrNull(16) ?: continue
                    if (end < start || end - start > MAX_RANGE_SPAN) continue
                    if (startHex.length == 2) oneByteCount++
                    else if (startHex.length >= 4) twoByteCount++

                    val items = HEX_TOKEN.findAll(m.groupValues[3]).map { it.groupValues[1] }.toList()
                    for (offset in 0..(end - start)) {
                        if (merged.size >= MAX_CMAP_ENTRIES || offset >= items.size) break
                        decodeUtf16BeHex(items[offset])?.let { merged[start + offset] = it }
                    }
                }

                for (m in BFRANGE_LINEAR.findAll(body)) {
                    if (consumedSpans.any { m.range.first in it || m.range.last in it }) continue
                    val startHex = m.groupValues[1]
                    val endHex = m.groupValues[2]
                    val dstHex = m.groupValues[3]
                    val start = startHex.toIntOrNull(16) ?: continue
                    val end = endHex.toIntOrNull(16) ?: continue
                    val dstStart = dstHex.toIntOrNull(16) ?: continue
                    if (end < start || end - start > MAX_RANGE_SPAN) continue
                    if (startHex.length == 2) oneByteCount++
                    else if (startHex.length >= 4) twoByteCount++

                    for (offset in 0..(end - start)) {
                        if (merged.size >= MAX_CMAP_ENTRIES) break
                        val cp = dstStart + offset
                        if (Character.isValidCodePoint(cp)) {
                            merged[start + offset] = String(Character.toChars(cp))
                        }
                    }
                }
            }
        }
        val inferredByteLen = if (twoByteCount > 0 && twoByteCount >= oneByteCount) 2 else if (oneByteCount > 0) 1 else 2
        return CMapTable(mapping = merged, codeByteLength = inferredByteLen)
    }

    internal fun decodeUtf16BeHex(hex: String): String? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val bytes = ByteArray(hex.length / 2) { idx ->
            val b = hex.substring(idx * 2, idx * 2 + 2).toIntOrNull(16) ?: return null
            b.toByte()
        }
        if (bytes.size == 1) {
            return String(bytes, Charsets.ISO_8859_1)
        }
        if (bytes.size % 2 != 0) return null
        return String(bytes, Charsets.UTF_16BE)
    }
}
