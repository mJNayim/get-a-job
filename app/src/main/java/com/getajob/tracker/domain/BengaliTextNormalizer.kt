package com.getajob.tracker.domain

import java.text.Normalizer

/**
 * Deterministic Bengali + mixed-script Unicode normalizer used across OCR output,
 * `/ToUnicode` digital PDF text, rule detection, document intelligence, and SMS parsing.
 *
 * Handles real-world issues from Bangladesh government circulars and Tesseract OCR:
 * - Zero-width/directional artifacts (`\u200B`, `\uFEFF`, bidi marks) while preserving valid ZWJ/ZWNJ only inside words when needed
 * - Split vowel matra reordering (`\u09C7\u09BE` -> `ো`, `\u09C7\u09D7` -> `ৌ`)
 * - Precomposed vs decomposed nukta characters (`য়` -> `য়`, `ড়` -> `ড়`, `ঢ়` -> `ঢ়`)
 * - Unicode NFC normalization
 * - Bangla digit (`০-৯`) -> ASCII (`0-9`) helper for numeric/field extraction
 */
object BengaliTextNormalizer {

    private val ZERO_WIDTH_ARTIFACTS = Regex("""[\u200B\u200E\u200F\u202A-\u202E\uFEFF]""")
    private val JOINER_ARTIFACTS_FOR_MATCH = Regex("""[\u200C\u200D]""")
    private val SPLIT_O_MATRA = Regex("""\u09C7\s*\u09BE""")
    private val SPLIT_AU_MATRA = Regex("""\u09C7\s*\u09D7""")
    private val SPACE_COLLAPSE = Regex("""[ \t\u00A0]+""")
    private val MULTI_NEWLINE = Regex("""\n{3,}""")
    private val PUNCT_FOR_MATCH = Regex("""[।,;:!?\-–—()"'\[\]{}.]""")
    // Fix missing nukta on "নয" ONLY when NOT already followed by nukta (\u09BC) — prevents
    // turning canonical "নয়" (\u09A8\u09AF\u09BC) into double-nukta "নয়\u09BC"!
    private val NAY_WITHOUT_NUKTA = Regex("""নয(?!\u09BC)""")
    private val BENGALI_CHAR_RANGE = '\u0980'..'\u09FF'

    /** Normalizes raw Bengali/mixed text while preserving line breaks for structured field parsing. */
    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        return nfc
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(ZERO_WIDTH_ARTIFACTS, "")
            .replace(SPLIT_O_MATRA, "\u09CB")   // ো
            .replace(SPLIT_AU_MATRA, "\u09CC")  // ৌ
            .replace("য়", "য়")
            .replace("ড়", "ড়")
            .replace("ঢ়", "ঢ়")
            .replace("নয়", "নয়")
            .replace("হয়েছে", "হয়েছে")
            .replace("পাসওয়ার্ড", "পাসওয়ার্ড")
            .replace("পদের  নাম", "পদের নাম")
            .replace(SPACE_COLLAPSE, " ")
            .replace(MULTI_NEWLINE, "\n\n")
            .trim()
    }

    /**
     * Flattened punctuation-stripped normalization strictly for phrase/rule matching.
     * NEVER stored as user-facing evidence text (display text preserves [normalize] output).
     */
    fun normalizeForMatching(raw: String): String {
        return normalize(raw)
            .replace(JOINER_ARTIFACTS_FOR_MATCH, "")
            .replace("পারবেন।", "পারবেন")
            .replace("যাবে।", "যাবে")
            .replace('|', ' ')
            .replace(PUNCT_FOR_MATCH, " ")
            // Conservative Bengali OCR spacing repairs (never alter semantic meaning).
            .replace("একা ধিক", "একাধিক")
            .replace("আবে দন", "আবেদন")
            .replace("পা রবেন", "পারবেন")
            .replace("কেবল মাত্র", "কেবলমাত্র")
            .replace("শুধু মাত্র", "শুধুমাত্র")
            .replace("এক টি", "একটি")
            .replace("১ টি", "১টি")
            .replace("পদে ই", "পদেই")
            .replace(NAY_WITHOUT_NUKTA, "নয়")
            .replace("যাবেনা", "যাবে না")
            .replace("পারবেননা", "পারবেন না")
            .replace("করাযাবে", "করা যাবে")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    /** Counts Bengali script characters (excluding digits/punctuation if needed). */
    fun countBengaliChars(text: String): Int = text.count { it in BENGALI_CHAR_RANGE }

    /** Computes fraction of non-whitespace characters that are valid letters or digits (Latin or Bengali). */
    fun readableSignalScore(text: String): Float {
        val visible = text.filter { !it.isWhitespace() }
        if (visible.isEmpty()) return 0f
        val readable = visible.count { it.isLetterOrDigit() || it in BENGALI_CHAR_RANGE }
        return readable.toFloat() / visible.length.toFloat()
    }

    /** Normalizes Bangla digits to ASCII and strips OCR artifacts for regex extraction. */
    fun normalizeForFieldExtraction(raw: String): String {
        return VacancyParser.normalizeBanglaDigits(normalize(raw))
    }
}
