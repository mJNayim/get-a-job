package com.getajob.tracker.domain

enum class FieldConfidenceTier {
    HIGH,
    LOW,
    AMBIGUOUS,
    MISSING,
    FAILED
}

data class PrioritizedField(
    val label: String,
    val value: String,
    val confidence: Float,
    val tier: FieldConfidenceTier,
    val isSensitive: Boolean = false,
    val validationNote: String? = null
)

data class PrioritizedExtractionSummary(
    val primaryResult: PrioritizedField?,
    val otherDetectedResults: List<PrioritizedField>,
    val overallTier: FieldConfidenceTier,
    val hasAmbiguousCredential: Boolean,
    val needsManualReview: Boolean = false
)

/**
 * Ranks extracted document fields using contextual validation AND real OCR quality signals
 * (never conflating keyword classification % with OCR quality or match %).
 *
 * Explicit invariant: mobile numbers are NEVER included or surfaced here.
 */
object ExtractionPrioritizer {

    fun prioritize(
        info: ExtractedDocumentInfo,
        extractionSucceeded: Boolean = true,
        ocrEngineConfidence: Int? = null,
        readableSignalScore: Float = 1f
    ): PrioritizedExtractionSummary {
        if (!extractionSucceeded) {
            return PrioritizedExtractionSummary(
                primaryResult = null,
                otherDetectedResults = emptyList(),
                overallTier = FieldConfidenceTier.FAILED,
                hasAmbiguousCredential = false,
                needsManualReview = true
            )
        }

        val lowOcrQuality = (ocrEngineConfidence != null && ocrEngineConfidence < 55) ||
            readableSignalScore < 0.72f
        val ocrPenalty = when {
            ocrEngineConfidence != null && ocrEngineConfidence < 45 -> 0.30f
            ocrEngineConfidence != null && ocrEngineConfidence < 60 -> 0.15f
            readableSignalScore < 0.70f -> 0.20f
            else -> 0f
        }

        val all = buildList {
            info.userId?.takeIf { it.isNotBlank() }?.let { uid ->
                val validFormat = uid.matches(Regex("""^[A-Za-z0-9_]{6,18}$""")) &&
                    uid.any { it.isDigit() || it.isLetter() }
                val score = ((if (validFormat) 0.92f else 0.45f) - ocrPenalty).coerceIn(0.15f, 0.98f)
                val tier = if (validFormat && !lowOcrQuality && info.confidence >= 0.45f) {
                    FieldConfidenceTier.HIGH
                } else FieldConfidenceTier.AMBIGUOUS
                val note = when {
                    !validFormat -> "Short/unusual User ID format — verify"
                    lowOcrQuality -> "Low OCR quality — verify characters"
                    else -> null
                }
                add(PrioritizedField("User ID", uid, score, tier, validationNote = note))
            }
            info.rollNumber?.takeIf { it.isNotBlank() }?.let { roll ->
                val validFormat = roll.matches(Regex("""^[0-9]{5,12}$"""))
                val score = ((if (validFormat) 0.90f else 0.50f) - ocrPenalty).coerceIn(0.15f, 0.98f)
                val tier = if (validFormat && !lowOcrQuality) FieldConfidenceTier.HIGH else FieldConfidenceTier.AMBIGUOUS
                val note = when {
                    !validFormat -> "Unusual roll length — verify"
                    lowOcrQuality -> "Low OCR quality — verify digits"
                    else -> null
                }
                add(PrioritizedField("Roll No.", roll, score, tier, validationNote = note))
            }
            info.examDateText?.takeIf { it.isNotBlank() }?.let { dateText ->
                val parsed = info.examDateEpochMillis != null
                val score = ((if (parsed) 0.88f else 0.52f) - ocrPenalty).coerceIn(0.15f, 0.95f)
                val tier = if (parsed && !lowOcrQuality) FieldConfidenceTier.HIGH else FieldConfidenceTier.LOW
                val note = if (!parsed) "Exam time missing/unparsed — verify before scheduling" else null
                add(PrioritizedField("Exam Date", dateText, score, tier, validationNote = note))
            }
            info.applicationRef?.takeIf { it.isNotBlank() }?.let {
                val score = (0.82f - ocrPenalty).coerceIn(0.15f, 0.92f)
                add(PrioritizedField("Reference", it, score, if (lowOcrQuality) FieldConfidenceTier.LOW else FieldConfidenceTier.HIGH))
            }
            info.applicantName?.takeIf { it.isNotBlank() }?.let {
                val score = (0.78f - ocrPenalty).coerceIn(0.15f, 0.90f)
                add(PrioritizedField("Applicant", it, score, if (lowOcrQuality) FieldConfidenceTier.LOW else FieldConfidenceTier.HIGH))
            }
            info.examVenue?.takeIf { it.isNotBlank() }?.let {
                add(PrioritizedField("Venue", it, (0.70f - ocrPenalty).coerceIn(0.15f, 0.85f), FieldConfidenceTier.LOW))
            }
            info.reportingTimeText?.takeIf { it.isNotBlank() }?.let {
                add(PrioritizedField("Reporting Time", it, (0.68f - ocrPenalty).coerceIn(0.15f, 0.85f), FieldConfidenceTier.LOW))
            }
            info.examTimeText?.takeIf { it.isNotBlank() }?.let {
                add(PrioritizedField("Exam Time", it, (0.70f - ocrPenalty).coerceIn(0.15f, 0.85f), FieldConfidenceTier.LOW))
            }
            info.nid?.takeIf { it.isNotBlank() }?.let {
                add(PrioritizedField("NID", it, (0.66f - ocrPenalty).coerceIn(0.15f, 0.82f), FieldConfidenceTier.LOW, isSensitive = true))
            }
            info.educationRequirement?.sourceEvidence?.takeIf { it.isNotBlank() }?.let {
                add(PrioritizedField("Education", it.take(100), (0.60f - ocrPenalty).coerceIn(0.15f, 0.78f), FieldConfidenceTier.LOW))
            }
            // Intentionally NO mobile number field per Pass H Part 5.3 / 5.4!
        }.sortedByDescending { it.confidence }

        if (all.isEmpty()) {
            return PrioritizedExtractionSummary(
                primaryResult = null,
                otherDetectedResults = emptyList(),
                overallTier = FieldConfidenceTier.MISSING,
                hasAmbiguousCredential = false,
                needsManualReview = true
            )
        }

        val primary = all.first()
        val others = all.drop(1)
        val hasAmbiguousCred = all.any { it.label == "User ID" && it.tier == FieldConfidenceTier.AMBIGUOUS }
        val overallTier = when {
            hasAmbiguousCred -> FieldConfidenceTier.AMBIGUOUS
            primary.tier == FieldConfidenceTier.HIGH -> FieldConfidenceTier.HIGH
            else -> FieldConfidenceTier.LOW
        }
        val needsReview = lowOcrQuality || hasAmbiguousCred || all.any { it.validationNote != null }
        return PrioritizedExtractionSummary(
            primaryResult = primary,
            otherDetectedResults = others,
            overallTier = overallTier,
            hasAmbiguousCredential = hasAmbiguousCred,
            needsManualReview = needsReview
        )
    }
}
