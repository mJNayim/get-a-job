package com.getajob.tracker.data.doc

import android.os.StatFs
import com.getajob.tracker.domain.CircularRuleDetectionReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class SharedCircularEntry(
    val sha256: String,
    val fileName: String,
    val sizeBytes: Long,
    val sourceUrl: String? = null,
    val referencingPostIds: Set<String> = emptySet(),
    val ocrReport: CircularRuleDetectionReport? = null,
    val lastAccessedAt: Long = 0L,
    val etag: String? = null,
    val lastModifiedHeader: String? = null,
    val circularId: String? = null
)

data class SharedCircularDiagnosticRow(
    val anonymizedId: String,
    val diskBytes: Long,
    val registryBytes: Long,
    val validPdfHeader: Boolean,
    val referenceCount: Int,
    val orphanReferenceCount: Int,
    val isProtected: Boolean
)

/**
 * Reference-counted, bounded shared circular PDF store keyed by SHA-256 content identity.
 *
 * Guarantees:
 * - Identical circular PDFs referenced by multiple posts (e.g. CCFFD, BEPZA, NDR) are stored ONCE.
 * - Distinct PDFs from the same organization have distinct SHA-256 hashes and stay separate.
 * - One OCR analysis result is cached per SHA-256 and exposed reactively via [reportsByPostId].
 * - Removing one post removes ONLY its reference; the PDF file is deleted strictly when
 *   zero referencing posts remain.
 * - Phase 1 fix: enforces bounded LRU eviction (`maxEntries` / `maxTotalBytes` / <=20% free disk)
 *   and sweeps orphaned `.pdf` files while protecting pinned/active application circulars.
 */
class SharedCircularStore(
    private val baseDir: File,
    private val freeDiskBytesProvider: () -> Long = {
        runCatching {
            StatFs(baseDir.apply { mkdirs() }.absolutePath).availableBytes
        }.getOrDefault(MAX_TOTAL_BYTES * 5L)
    }
) {

    private val registryFile get() = File(baseDir, "registry.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private val _reportsByPostId = MutableStateFlow<Map<String, CircularRuleDetectionReport>>(emptyMap())
    val reportsByPostId: StateFlow<Map<String, CircularRuleDetectionReport>> = _reportsByPostId.asStateFlow()

    @Volatile
    private var pinnedPostIds: Set<String> = emptySet()

    // Files actively open in PdfViewerViewModel (keyed by canonical file path) — NEVER evicted while open!
    private val activeViewerFilePaths = ConcurrentHashMap.newKeySet<String>()

    fun updatePinnedPostIds(ids: Set<String>) {
        pinnedPostIds = ids
    }

    fun markFileInUse(file: File?) {
        if (file == null) return
        runCatching { file.canonicalPath }.getOrNull()?.let { activeViewerFilePaths.add(it) }
    }

    fun releaseFileInUse(file: File?) {
        if (file == null) return
        runCatching { file.canonicalPath }.getOrNull()?.let { activeViewerFilePaths.remove(it) }
    }

    init {
        synchronized(lock) {
            publishReportsLocked(loadRegistry())
        }
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun registerOrReuse(
        sourceFile: File,
        postPrimaryId: String,
        sourceUrl: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
        etag: String? = null,
        lastModifiedHeader: String? = null,
        circularId: String? = null
    ): SharedCircularEntry = synchronized(lock) {
        baseDir.mkdirs()
        val hash = sha256Hex(sourceFile)
        val entries = loadRegistry().toMutableMap()
        val existing = entries[hash]
        val targetFile = File(baseDir, "$hash.pdf")
        val normalizedUrl = normalizeSourceUrl(sourceUrl)
        val normCircId = normalizeCircularId(circularId)

        if (!targetFile.exists() || targetFile.length() == 0L || !isValidPdfHeader(targetFile)) {
            sourceFile.copyTo(targetFile, overwrite = true)
        }
        targetFile.setLastModified(nowMillis)

        val updated = if (existing != null) {
            val sizeChanged = existing.sizeBytes > 0L && targetFile.length() != existing.sizeBytes
            existing.copy(
                sizeBytes = targetFile.length(),
                referencingPostIds = existing.referencingPostIds + postPrimaryId,
                sourceUrl = normalizeSourceUrl(existing.sourceUrl) ?: normalizedUrl,
                // Invalidate stale OCR report if the stored PDF size changed!
                ocrReport = if (sizeChanged) null else existing.ocrReport,
                lastAccessedAt = nowMillis,
                etag = etag ?: existing.etag,
                lastModifiedHeader = lastModifiedHeader ?: existing.lastModifiedHeader,
                circularId = normalizeCircularId(existing.circularId) ?: normCircId
            )
        } else {
            SharedCircularEntry(
                sha256 = hash,
                fileName = "$hash.pdf",
                sizeBytes = targetFile.length(),
                sourceUrl = normalizedUrl,
                referencingPostIds = setOf(postPrimaryId),
                lastAccessedAt = nowMillis,
                etag = etag,
                lastModifiedHeader = lastModifiedHeader,
                circularId = normCircId
            )
        }
        entries[hash] = updated
        saveRegistry(entries)
        updated
    }

    /** Attaches an additional post reference to an already-cached PDF without re-copying or re-downloading. */
    fun attachPostReference(
        file: File,
        postPrimaryId: String,
        sourceUrl: String? = null,
        circularId: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): SharedCircularEntry? = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        val match = entries.values.firstOrNull { File(baseDir, it.fileName).name == file.name } ?: return null
        val updated = match.copy(
            referencingPostIds = match.referencingPostIds + postPrimaryId,
            sourceUrl = normalizeSourceUrl(match.sourceUrl) ?: normalizeSourceUrl(sourceUrl),
            circularId = normalizeCircularId(match.circularId) ?: normalizeCircularId(circularId),
            lastAccessedAt = nowMillis
        )
        entries[match.sha256] = updated
        saveRegistry(entries)
        updated
    }

    fun getFileForHash(sha256: String, nowMillis: Long = System.currentTimeMillis()): File? = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        val entry = entries[sha256] ?: return null
        val file = File(baseDir, entry.fileName)
        if (!isValidPdfHeader(file)) return null
        if (nowMillis - entry.lastAccessedAt > ACCESS_TOUCH_DEBOUNCE_MILLIS) {
            entries[sha256] = entry.copy(lastAccessedAt = nowMillis)
            saveRegistry(entries)
        }
        return file
    }

    /**
     * Cache-first lookup checking in strict priority order:
     * 1. Exact recruitment ID (`postPrimaryId in referencingPostIds`)
     * 2. Normalized `circularId` (`advertisement_no`, links sibling posts such as MBCMLP even when
     *    Alljobs assigned different `advertisement-*.pdf` filenames to the same circular!)
     * 3. Normalized `sourceUrl`
     * Validates `%PDF-` header on every hit so corrupt files are never returned.
     */
    fun getFileForPost(
        postPrimaryId: String,
        sourceUrl: String? = null,
        circularId: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): File? = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        var dirty = false

        // 1. Exact recruitment ID lookup
        val byPost = entries.values.firstOrNull { postPrimaryId in it.referencingPostIds }
        if (byPost != null) {
            val file = File(baseDir, byPost.fileName)
            if (isValidPdfHeader(file)) {
                val normCirc = normalizeCircularId(circularId)
                val needsCircBackfill = byPost.circularId == null && normCirc != null
                if (needsCircBackfill || nowMillis - byPost.lastAccessedAt > ACCESS_TOUCH_DEBOUNCE_MILLIS) {
                    entries[byPost.sha256] = byPost.copy(
                        lastAccessedAt = nowMillis,
                        circularId = byPost.circularId ?: normCirc
                    )
                    saveRegistry(entries)
                }
                return file
            } else {
                if (file.exists()) file.delete()
                entries.remove(byPost.sha256)
                dirty = true
            }
        }

        // 2. Normalized circularId (advertisement_no) lookup — handles Alljobs duplicate-upload URLs (MBCMLP!)
        val normCircTarget = normalizeCircularId(circularId)
        if (normCircTarget != null) {
            val byCirc = entries.values.firstOrNull { normalizeCircularId(it.circularId) == normCircTarget }
            if (byCirc != null) {
                val file = File(baseDir, byCirc.fileName)
                if (isValidPdfHeader(file)) {
                    entries[byCirc.sha256] = byCirc.copy(
                        referencingPostIds = byCirc.referencingPostIds + postPrimaryId,
                        lastAccessedAt = nowMillis
                    )
                    saveRegistry(entries)
                    return file
                } else {
                    if (file.exists()) file.delete()
                    entries.remove(byCirc.sha256)
                    dirty = true
                }
            }
        }

        // 3. Normalized source URL lookup
        val normalizedTargetUrl = normalizeSourceUrl(sourceUrl)
        if (normalizedTargetUrl != null) {
            val byUrl = entries.values.firstOrNull { normalizeSourceUrl(it.sourceUrl) == normalizedTargetUrl }
            if (byUrl != null) {
                val file = File(baseDir, byUrl.fileName)
                if (isValidPdfHeader(file)) {
                    entries[byUrl.sha256] = byUrl.copy(
                        referencingPostIds = byUrl.referencingPostIds + postPrimaryId,
                        circularId = byUrl.circularId ?: normCircTarget,
                        lastAccessedAt = nowMillis
                    )
                    saveRegistry(entries)
                    return file
                } else {
                    if (file.exists()) file.delete()
                    entries.remove(byUrl.sha256)
                    dirty = true
                }
            }
        }

        if (dirty) {
            saveRegistry(entries)
        }
        return null
    }

    fun getEntryForHash(sha256: String): SharedCircularEntry? = synchronized(lock) {
        loadRegistry()[sha256]
    }

    fun getEntryForPost(postPrimaryId: String): SharedCircularEntry? = synchronized(lock) {
        loadRegistry().values.firstOrNull { postPrimaryId in it.referencingPostIds }
    }

    /** Returns cached OCR reports mapped to every post ID referencing each shared circular PDF. */
    fun allOcrReportsByPostId(): Map<String, CircularRuleDetectionReport> = synchronized(lock) {
        buildReportsMap(loadRegistry())
    }

    fun saveOcrReportForHash(
        sha256: String,
        report: CircularRuleDetectionReport,
        nowMillis: Long = System.currentTimeMillis(),
        allowOverwriteNewer: Boolean = false
    ) = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        val cur = entries[sha256] ?: return@synchronized
        val existing = cur.ocrReport
        // Safety guard: never let a failed/retryable attempt overwrite an existing valid report
        // for the exact same document fingerprint and analysis version.
        val isFailureReport = report.status == com.getajob.tracker.domain.RuleDetectionStatus.OCR_FAILED ||
            report.status == com.getajob.tracker.domain.RuleDetectionStatus.OCR_UNAVAILABLE ||
            report.status == com.getajob.tracker.domain.RuleDetectionStatus.RETRY_ELIGIBLE
        if (isFailureReport &&
            existing != null &&
            existing.isSuccessState &&
            existing.analysisVersion <= report.analysisVersion &&
            existing.sourceSizeBytes == report.sourceSizeBytes
        ) {
            return@synchronized
        }
        // Staleness guard: never let an older worker run overwrite a newer completed report.
        if (!allowOverwriteNewer &&
            existing != null &&
            existing.isSuccessState &&
            report.analysisVersion < existing.analysisVersion
        ) {
            return@synchronized
        }
        if (!allowOverwriteNewer &&
            existing != null &&
            existing.isSuccessState &&
            existing.analysisVersion == report.analysisVersion &&
            existing.sourceSizeBytes == report.sourceSizeBytes &&
            report.analyzedAtEpochMillis > 0L &&
            existing.analyzedAtEpochMillis > report.analyzedAtEpochMillis
        ) {
            return@synchronized
        }
        entries[sha256] = cur.copy(ocrReport = report, lastAccessedAt = maxOf(cur.lastAccessedAt, nowMillis))
        saveRegistry(entries)
    }

    /** Marks an unanalyzed, outdated-version, or retryable entry as `PENDING` without overwriting a fresh completed report. */
    fun markOcrPendingForHash(
        sha256: String,
        nowMillis: Long = System.currentTimeMillis(),
        force: Boolean = false
    ) = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        val cur = entries[sha256] ?: return@synchronized
        val existing = cur.ocrReport
        if (!force &&
            existing?.isSuccessState == true &&
            existing.sourceSizeBytes == cur.sizeBytes &&
            existing.analysisVersion >= CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
        ) {
            return@synchronized
        }
        val pending = CircularRuleDetectionReport(
            status = com.getajob.tracker.domain.RuleDetectionStatus.PENDING,
            matches = emptyList(),
            multiAppPolicy = com.getajob.tracker.domain.MultiAppPolicy.NOT_VERIFIED,
            note = "Checking circular for one-post application rule…",
            sourceUrlOrHash = sha256,
            sourceSizeBytes = cur.sizeBytes,
            analyzedAtEpochMillis = nowMillis,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
        )
        entries[sha256] = cur.copy(ocrReport = pending)
        saveRegistry(entries)
    }

    /** Returns the entry matched by post ID, normalized circular ID, or normalized URL. */
    fun getEntryForPostOrCircular(
        postPrimaryId: String,
        sourceUrl: String? = null,
        circularId: String? = null
    ): SharedCircularEntry? = synchronized(lock) {
        val entries = loadRegistry().values
        entries.firstOrNull { postPrimaryId in it.referencingPostIds }
            ?: normalizeCircularId(circularId)?.let { norm ->
                entries.firstOrNull { normalizeCircularId(it.circularId) == norm }
            }
            ?: normalizeSourceUrl(sourceUrl)?.let { normUrl ->
                entries.firstOrNull { normalizeSourceUrl(it.sourceUrl) == normUrl }
            }
    }

    /** Finds an entry by its stored PDF file name (used when ensuring OCR on a cache HIT). */
    fun getEntryForFile(file: File): SharedCircularEntry? = synchronized(lock) {
        loadRegistry().values.firstOrNull { it.fileName == file.name }
    }

    /**
     * Returns `true` when [entry] has no completed valid OCR report matching the current
     * content fingerprint (`sha256` + `sizeBytes`), or when the prior attempt is retry-eligible.
     */
    fun needsOcrAnalysis(entry: SharedCircularEntry, file: File): Boolean {
        val report = entry.ocrReport ?: return true
        if (!report.isSuccessState) return true
        if (report.analysisVersion < CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION) return true
        if (file.exists() && report.sourceSizeBytes > 0L && report.sourceSizeBytes != file.length()) {
            return true
        }
        val hashRef = report.sourceUrlOrHash
        if (!hashRef.isNullOrBlank() && !hashRef.startsWith("http", ignoreCase = true) && hashRef != entry.sha256) {
            return true
        }
        return false
    }

    /**
     * Detaches [postPrimaryId] from its shared circular entry.
     * Returns `true` if the underlying PDF file was deleted (zero references left),
     * `false` if kept alive because other posts still reference it.
     */
    fun removeReference(postPrimaryId: String): Boolean = synchronized(lock) {
        val entries = loadRegistry().toMutableMap()
        var deletedAny = false
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (hash, entry) = iterator.next()
            if (postPrimaryId in entry.referencingPostIds) {
                val remaining = entry.referencingPostIds - postPrimaryId
                if (remaining.isEmpty()) {
                    File(baseDir, entry.fileName).delete()
                    iterator.remove()
                    deletedAny = true
                } else {
                    entries[hash] = entry.copy(referencingPostIds = remaining)
                }
            }
        }
        saveRegistry(entries)
        deletedAny
    }

    /**
     * Enforces bounded LRU limits across `shared_circulars/`, protects entries referenced by
     * [protectedPostIds], prunes missing/zero-byte entries, and deletes orphaned `.pdf` files.
     * Returns the number of PDF files removed.
     */
    fun evictIfOverLimits(
        maxEntries: Int = MAX_ENTRIES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
        protectedPostIds: Set<String> = emptySet()
    ): Int = synchronized(lock) {
        if (!baseDir.exists()) return 0
        val entries = loadRegistry().toMutableMap()
        var removedCount = 0
        var dirty = false

        // 1. Prune registry entries whose PDF file disappeared or is empty.
        val missingIter = entries.entries.iterator()
        while (missingIter.hasNext()) {
            val (_, entry) = missingIter.next()
            val f = File(baseDir, entry.fileName)
            if (!f.exists() || !f.isFile || f.length() <= 0L) {
                if (f.exists()) f.delete()
                missingIter.remove()
                dirty = true
            }
        }

        // 2. Sweep orphaned .pdf files and stale registry temp files not tracked by registry.json.
        val trackedNames = entries.values.map { it.fileName }.toSet()
        baseDir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            if (f.name == "registry.json.tmp") {
                f.delete()
            } else if (f.name.endsWith(".pdf") && f.name !in trackedNames) {
                if (f.delete()) removedCount++
            }
        }

        // 3. Enforce count & byte ceilings (respecting <= 20% free disk when caller uses default cap).
        val effectiveMaxBytes = if (maxTotalBytes < MIN_TOTAL_BYTES) {
            maxTotalBytes
        } else {
            minOf(maxTotalBytes, (freeDiskBytesProvider() / 5L).coerceAtLeast(MIN_TOTAL_BYTES))
        }
        val effectiveProtected = protectedPostIds + pinnedPostIds
        var totalBytes = entries.values.sumOf { File(baseDir, it.fileName).length() }
        val candidates = entries.values
            .filter { entry ->
                val canonical = runCatching { File(baseDir, entry.fileName).canonicalPath }.getOrNull()
                val isOpenInViewer = canonical != null && canonical in activeViewerFilePaths
                !isOpenInViewer && entry.referencingPostIds.none { it in effectiveProtected }
            }
            .sortedWith(
                compareBy<SharedCircularEntry> { entry ->
                    if (entry.lastAccessedAt > 0L) entry.lastAccessedAt
                    else File(baseDir, entry.fileName).lastModified()
                }.thenBy { it.sha256 }
            )
            .toMutableList()

        while ((entries.size > maxEntries || totalBytes > effectiveMaxBytes) && candidates.isNotEmpty()) {
            val oldest = candidates.removeAt(0)
            val file = File(baseDir, oldest.fileName)
            val size = file.length()
            if (file.delete()) {
                removedCount++
            }
            totalBytes = (totalBytes - size).coerceAtLeast(0L)
            entries.remove(oldest.sha256)
            dirty = true
        }

        if (dirty) {
            saveRegistry(entries)
        }
        return removedCount
    }

    /**
     * Read-only anonymized audit of every entry in `registry.json` (never logs full hashes,
     * URLs, or personal filenames). Verifies `%PDF-` header, disk-vs-registry byte match,
     * DB orphan references, and protection state.
     */
    fun describeRegistryAnonymized(
        existingPostIds: Set<String>,
        protectedPostIds: Set<String>
    ): List<SharedCircularDiagnosticRow> = synchronized(lock) {
        val entries = loadRegistry()
        val effectiveProtected = protectedPostIds + pinnedPostIds
        entries.values.sortedByDescending { it.sizeBytes }.map { entry ->
            val file = File(baseDir, entry.fileName)
            val diskBytes = if (file.isFile) file.length() else -1L
            val pdfOk = if (file.isFile && file.length() >= 5L) {
                runCatching {
                    val hdr = ByteArray(5)
                    file.inputStream().use { it.read(hdr) }
                    hdr[0] == '%'.code.toByte() &&
                        hdr[1] == 'P'.code.toByte() &&
                        hdr[2] == 'D'.code.toByte() &&
                        hdr[3] == 'F'.code.toByte() &&
                        hdr[4] == '-'.code.toByte()
                }.getOrDefault(false)
            } else false
            val orphanRefs = if (existingPostIds.isEmpty()) 0 else entry.referencingPostIds.count { it !in existingPostIds }
            SharedCircularDiagnosticRow(
                anonymizedId = entry.sha256.take(8),
                diskBytes = diskBytes,
                registryBytes = entry.sizeBytes,
                validPdfHeader = pdfOk,
                referenceCount = entry.referencingPostIds.size,
                orphanReferenceCount = orphanRefs,
                isProtected = entry.referencingPostIds.any { it in effectiveProtected }
            )
        }
    }

    fun entryCount(): Int = synchronized(lock) { loadRegistry().size }
    fun pdfFileCount(): Int = baseDir.listFiles()?.count { it.isFile && it.name.endsWith(".pdf") } ?: 0
    fun totalPdfBytes(): Long = baseDir.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".pdf") }
        ?.sumOf { it.length() } ?: 0L

    /**
     * Authoritative count of registered entries backed by an existing, valid `%PDF-` file.
     * Excludes `registry.json`, `.part` files, corrupt/missing entries, and temp viewer files.
     */
    fun validPdfCount(): Int = synchronized(lock) {
        loadRegistry().values.count { entry ->
            isValidPdfHeader(File(baseDir, entry.fileName))
        }
    }

    /**
     * Authoritative total bytes of registered entries backed by an existing, valid `%PDF-` file.
     * Excludes `registry.json`, `.part` files, corrupt/missing entries, and temp viewer files.
     */
    fun validPdfBytes(): Long = synchronized(lock) {
        loadRegistry().values.sumOf { entry ->
            val file = File(baseDir, entry.fileName)
            if (isValidPdfHeader(file)) file.length() else 0L
        }
    }

    private fun buildReportsMap(map: Map<String, SharedCircularEntry>): Map<String, CircularRuleDetectionReport> {
        val out = LinkedHashMap<String, CircularRuleDetectionReport>()
        val byCircId = LinkedHashMap<String, CircularRuleDetectionReport>()
        for (entry in map.values) {
            val report = entry.ocrReport ?: continue
            for (postId in entry.referencingPostIds) {
                out[postId] = report
            }
            val normCirc = normalizeCircularId(entry.circularId)
            if (normCirc != null && (normCirc !in byCircId || report.isSuccessState)) {
                byCircId[normCirc] = report
            }
        }
        // Propagate completed circular reports to sibling entries sharing normalized circularId!
        for (entry in map.values) {
            val normCirc = normalizeCircularId(entry.circularId) ?: continue
            val shared = byCircId[normCirc] ?: continue
            for (postId in entry.referencingPostIds) {
                val existing = out[postId]
                if (existing == null || (!existing.isSuccessState && shared.isSuccessState)) {
                    out[postId] = shared
                }
            }
        }
        return out
    }

    private fun publishReportsLocked(map: Map<String, SharedCircularEntry>) {
        _reportsByPostId.value = buildReportsMap(map)
    }

    private fun loadRegistry(): Map<String, SharedCircularEntry> {
        if (!registryFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, SharedCircularEntry>>(registryFile.readText())
        }.getOrDefault(emptyMap())
    }

    private fun saveRegistry(map: Map<String, SharedCircularEntry>) {
        baseDir.mkdirs()
        val encoded = json.encodeToString<Map<String, SharedCircularEntry>>(map)
        val tmp = File(baseDir, "registry.json.tmp")
        val written = runCatching {
            tmp.writeText(encoded)
            if (registryFile.exists()) registryFile.delete()
            if (!tmp.renameTo(registryFile)) {
                tmp.copyTo(registryFile, overwrite = true)
                tmp.delete()
            }
        }.isSuccess
        if (!written) {
            tmp.delete()
        }
        publishReportsLocked(map)
    }

    companion object {
        const val MAX_ENTRIES = 5
        const val MAX_TOTAL_BYTES = 25L * 1024L * 1024L
        const val MIN_TOTAL_BYTES = 5L * 1024L * 1024L
        // Short 5s debounce ensures recently opened Circulars immediately move to the MRU end of LRU!
        private const val ACCESS_TOUCH_DEBOUNCE_MILLIS = 5_000L

        private val TRACKING_QUERY_PARAMS = setOf("utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "cachebust", "cb", "_t")

        fun isValidPdfHeader(file: File): Boolean {
            if (!file.exists() || !file.isFile || file.length() < 5L) return false
            return runCatching {
                val hdr = ByteArray(5)
                file.inputStream().use { it.read(hdr) }
                hdr[0] == '%'.code.toByte() &&
                    hdr[1] == 'P'.code.toByte() &&
                    hdr[2] == 'D'.code.toByte() &&
                    hdr[3] == 'F'.code.toByte() &&
                    hdr[4] == '-'.code.toByte()
            }.getOrDefault(false)
        }

        fun normalizeCircularId(raw: String?): String? {
            val cleaned = raw?.trim()?.replace(Regex("""\s+"""), " ")?.lowercase(Locale.ENGLISH)
            return cleaned?.takeIf { it.length >= 5 }
        }

        /** Normalizes URLs safely for sibling circular deduplication (ignores fragments & tracking query params). */
        fun normalizeSourceUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val withoutFragment = trimmed.substringBefore('#')
            val schemeIdx = withoutFragment.indexOf("://")
            if (schemeIdx <= 0) return withoutFragment.trimEnd('/')
            val scheme = withoutFragment.substring(0, schemeIdx).lowercase(Locale.ENGLISH)
            val rest = withoutFragment.substring(schemeIdx + 3)
            val pathStart = rest.indexOf('/')
            if (pathStart < 0) return "$scheme://${rest.lowercase(Locale.ENGLISH)}"
            val host = rest.substring(0, pathStart).lowercase(Locale.ENGLISH)
            val pathAndQuery = rest.substring(pathStart)
            val queryIdx = pathAndQuery.indexOf('?')
            if (queryIdx < 0) {
                return "$scheme://$host${pathAndQuery.trimEnd('/')}"
            }
            val path = pathAndQuery.substring(0, queryIdx).trimEnd('/')
            val keptParams = pathAndQuery.substring(queryIdx + 1)
                .split('&')
                .filter { it.isNotBlank() && it.substringBefore('=').lowercase(Locale.ENGLISH) !in TRACKING_QUERY_PARAMS }
                .sorted()
            return if (keptParams.isEmpty()) "$scheme://$host$path"
            else "$scheme://$host$path?${keptParams.joinToString("&")}"
        }
    }
}
