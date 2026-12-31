package com.getajob.tracker.data.doc

import android.content.Context
import com.getajob.tracker.domain.CircularRuleDetectionReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persistent local cache of Bengali circular rule detection results keyed by `postPrimaryId`
 * and invalidated whenever the circular PDF URL or byte size changes (Pass I Section 3.1).
 *
 * Lives in `filesDir/circular_rules/<postId>.json` (no DB migration required, zero secrets).
 */
class CircularRuleCache(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "circular_rules")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _reportsByPostId = MutableStateFlow<Map<String, CircularRuleDetectionReport>>(emptyMap())
    val reportsByPostId: StateFlow<Map<String, CircularRuleDetectionReport>> = _reportsByPostId.asStateFlow()

    init {
        loadAllFromDisk()
    }

    fun get(postPrimaryId: String): CircularRuleDetectionReport? = _reportsByPostId.value[postPrimaryId]

    fun snapshotAll(): Map<String, CircularRuleDetectionReport> = _reportsByPostId.value

    suspend fun restoreAll(reports: Map<String, CircularRuleDetectionReport>, replaceExisting: Boolean = false): Int =
        withContext(Dispatchers.IO) {
            if (replaceExisting && dir.exists()) {
                dir.listFiles()?.forEach { if (it.isFile && it.name.endsWith(".json")) runCatching { it.delete() } }
                _reportsByPostId.value = emptyMap()
            }
            var count = 0
            for ((postId, report) in reports) {
                val existing = if (replaceExisting) null else _reportsByPostId.value[postId]
                val keepExisting = existing != null &&
                    existing.isSuccessState &&
                    (existing.analysisVersion > report.analysisVersion ||
                        (existing.analysisVersion == report.analysisVersion && existing.analyzedAtEpochMillis > report.analyzedAtEpochMillis))
                if (!keepExisting) {
                    save(postId, report)
                    count++
                }
            }
            count
        }

    fun isFreshFor(postPrimaryId: String, circularPdfUrl: String?, fileSizeBytes: Long): Boolean {
        val existing = _reportsByPostId.value[postPrimaryId] ?: return false
        if (existing.analysisVersion < CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION) return false
        if (circularPdfUrl != null && existing.sourceUrlOrHash != null && existing.sourceUrlOrHash != circularPdfUrl) {
            return false
        }
        if (fileSizeBytes > 0L && existing.sourceSizeBytes > 0L && existing.sourceSizeBytes != fileSizeBytes) {
            return false
        }
        return true
    }

    suspend fun save(postPrimaryId: String, report: CircularRuleDetectionReport) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val safe = postPrimaryId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "post" }
        val file = File(dir, "$safe.json")
        runCatching {
            file.writeText(json.encodeToString(CircularRuleDetectionReport.serializer(), report))
        }
        _reportsByPostId.value = _reportsByPostId.value + (postPrimaryId to report)
    }

    suspend fun remove(postPrimaryId: String) = withContext(Dispatchers.IO) {
        val safe = postPrimaryId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "post" }
        val file = File(dir, "$safe.json")
        if (file.exists()) {
            runCatching { file.delete() }
        }
        _reportsByPostId.value = _reportsByPostId.value - postPrimaryId
    }

    private fun loadAllFromDisk() {
        if (!dir.exists()) return
        val loaded = LinkedHashMap<String, CircularRuleDetectionReport>()
        dir.listFiles()?.forEach { f ->
            if (!f.isFile || !f.name.endsWith(".json")) return@forEach
            val key = f.name.removeSuffix(".json")
            runCatching {
                json.decodeFromString(CircularRuleDetectionReport.serializer(), f.readText())
            }.getOrNull()?.let { report ->
                loaded[key] = report
            }
        }
        _reportsByPostId.value = loaded
    }
}
