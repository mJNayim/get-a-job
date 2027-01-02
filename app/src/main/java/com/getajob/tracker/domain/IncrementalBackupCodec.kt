package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Locale

@Serializable
data class IncrementalSegmentRef(
    val seq: Int,
    val fileName: String,
    val driveFileId: String,
    val sizeBytes: Long,
    val sha256: String,
    val createdAtEpochMillis: Long
)

@Serializable
data class IncrementalBackupManifest(
    val magic: String = IncrementalBackupCodec.MANIFEST_MAGIC,
    val formatId: String = IncrementalBackupCodec.FORMAT_ID,
    val formatVersion: Int = IncrementalBackupCodec.FORMAT_VERSION,
    val ownerAccountHashHex: String = "",
    val roomSchemaVersion: Int = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
    val migrationVersion: Int = CompleteBackupCodec.MIGRATION_VERSION,
    val createdAtEpochMillis: Long = 0L,
    val appVersionName: String = "",
    val appVersionCode: Long = 0L,
    val manifestSha256: String = "",
    val contentSha256: String = "",
    val baseSnapshot: IncrementalSegmentRef,
    val deltaSegments: List<IncrementalSegmentRef> = emptyList(),
    val recordHashes: Map<String, String> = emptyMap(),
    val jobsCount: Int = 0,
    val credentialsCount: Int = 0,
    val documentsCount: Int = 0,
    val inboxDocumentsCount: Int = 0,
    val hasProfile: Boolean = false,
    val hasSettings: Boolean = false
)

@Serializable
data class IncrementalDeletedKeys(
    val jobIds: List<String> = emptyList(),
    val credentialIds: List<String> = emptyList(),
    val documentKeys: List<String> = emptyList(),
    val inboxKeys: List<String> = emptyList(),
    val pendingDeletionIds: List<String> = emptyList(),
    val tombstoneIds: List<String> = emptyList(),
    val ruleKeys: List<String> = emptyList()
)

@Serializable
data class IncrementalDeltaSegment(
    val magic: String = IncrementalBackupCodec.DELTA_MAGIC,
    val formatVersion: Int = IncrementalBackupCodec.FORMAT_VERSION,
    val seq: Int,
    val previousManifestSha256: String,
    val createdAtEpochMillis: Long,
    val segmentSha256: String = "",
    val addedOrModifiedJobs: List<BackupJobPostRecord> = emptyList(),
    val addedOrModifiedCredentials: List<BackupCredentialRecord> = emptyList(),
    val addedOrModifiedDocuments: List<BackupDocumentMetadata> = emptyList(),
    val addedOrModifiedInboxDocuments: List<BackupInboxDocumentRecord> = emptyList(),
    val addedOrModifiedPendingDeletions: List<BackupPendingDeletionRecord> = emptyList(),
    val addedTombstones: List<String> = emptyList(),
    val addedOrModifiedRuleReports: Map<String, CircularRuleDetectionReport> = emptyMap(),
    val updatedProfileJson: String? = null,
    val profileChanged: Boolean = false,
    val updatedSettings: CompleteSettingsBackupPayload? = null,
    val settingsChanged: Boolean = false,
    val deleted: IncrementalDeletedKeys = IncrementalDeletedKeys()
)

sealed class IncrementalPlan {
    data object NoChange : IncrementalPlan()
    data class FullSnapshot(
        val fileName: String,
        val bytes: ByteArray,
        val sha256: String,
        val recordHashes: Map<String, String>,
        val finalizedPayload: CompleteBackupPayload
    ) : IncrementalPlan()
    data class Delta(
        val seq: Int,
        val fileName: String,
        val bytes: ByteArray,
        val sha256: String,
        val recordHashes: Map<String, String>,
        val finalizedPayload: CompleteBackupPayload,
        val deltaSummary: IncrementalDeltaSummary = IncrementalDeltaSummary()
    ) : IncrementalPlan()
}

/**
 * Truthful summary of records actually included in an incremental `GAJD5` delta upload,
 * ensuring notifications never claim untouched records were uploaded.
 */
data class IncrementalDeltaSummary(
    val jobsChanged: Int = 0,
    val loginsChanged: Int = 0,
    val docsChanged: Int = 0,
    val profileChanged: Boolean = false,
    val settingsChanged: Boolean = false,
    val deletionsCount: Int = 0,
    val otherChangesCount: Int = 0
) {
    fun formatIncrementalUploadMessage(prefix: String = "Incremental backup uploaded"): String {
        val parts = buildList {
            if (jobsChanged > 0) add(BackupTextFormatter.jobs(jobsChanged))
            if (loginsChanged > 0) add(BackupTextFormatter.logins(loginsChanged))
            if (docsChanged > 0) add(BackupTextFormatter.docs(docsChanged))
            if (profileChanged) add("profile")
            if (settingsChanged) add("settings")
            if (deletionsCount > 0) add(BackupTextFormatter.pluralize(deletionsCount, "deletion"))
            if (otherChangesCount > 0) add(BackupTextFormatter.pluralize(otherChangesCount, "update"))
        }
        return if (parts.isEmpty()) {
            "$prefix."
        } else {
            "$prefix (${parts.joinToString(", ")})."
        }
    }

    companion object {
        fun fromSegment(delta: IncrementalDeltaSegment): IncrementalDeltaSummary =
            IncrementalDeltaSummary(
                jobsChanged = delta.addedOrModifiedJobs.size,
                loginsChanged = delta.addedOrModifiedCredentials.size,
                docsChanged = delta.addedOrModifiedDocuments.size + delta.addedOrModifiedInboxDocuments.size,
                profileChanged = delta.profileChanged,
                settingsChanged = delta.settingsChanged,
                deletionsCount = delta.deleted.jobIds.size +
                    delta.deleted.credentialIds.size +
                    delta.deleted.documentKeys.size +
                    delta.deleted.inboxKeys.size +
                    delta.deleted.pendingDeletionIds.size +
                    delta.deleted.tombstoneIds.size +
                    delta.deleted.ruleKeys.size,
                otherChangesCount = delta.addedOrModifiedPendingDeletions.size +
                    delta.addedTombstones.size +
                    delta.addedOrModifiedRuleReports.size
            )
    }
}

/**
 * Pure-JVM incremental Google Drive backup codec (`GAJD5`).
 *
 * Stores a full baseline snapshot + ordered compact delta segments inside the private
 * `Get a Job Backups` folder (`drive.file` scope ONLY; NOT app-layer encrypted — relies
 * on Google account access controls and TLS/at-rest encryption).
 *
 * Key guarantees:
 * - Covers all 9 user-owned data categories identically to `GAJP4`.
 * - Uploads only new/modified records on subsequent backups (0 bytes if unchanged).
 * - Represents deletions explicitly so deleted records never resurrect on restore.
 * - Compacts to a fresh full snapshot after [MAX_DELTAS_BEFORE_FULL] deltas or schema changes.
 * - SHA-256 checks every snapshot & segment during cross-device restore; missing or corrupt
 *   segments fail cleanly rather than restoring partial data.
 * - Portable File Backup (`GAJF5`) remains strictly separate and standalone.
 */
object IncrementalBackupCodec {

    const val MANIFEST_MAGIC = "GAJD5M"
    const val DELTA_MAGIC = "GAJD5D"
    const val FORMAT_ID = "getajob_incremental_drive_backup"
    const val FORMAT_VERSION = 5
    const val MAX_DELTAS_BEFORE_FULL = 10

    const val MANIFEST_FILE = "gajd5_manifest.json"
    const val MANIFEST_TMP_FILE = "gajd5_manifest.tmp"
    const val MANIFEST_PREV_FILE = "gajd5_manifest.prev.json"

    private const val PREFIX_JOB = "job:"
    private const val PREFIX_CRED = "cred:"
    private const val PREFIX_DOC = "doc:"
    private const val PREFIX_INBOX = "inbox:"
    private const val PREFIX_PDEL = "pdel:"
    private const val PREFIX_TOMB = "tomb:"
    private const val PREFIX_RULE = "rule:"
    private const val KEY_PROFILE = "profile"
    private const val KEY_SETTINGS = "settings"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun docKey(d: BackupDocumentMetadata): String =
        "${d.postPrimaryId}|${d.stage}|${d.sequenceNumber}|${d.fileName}"

    fun inboxKey(d: BackupInboxDocumentRecord): String =
        "${d.fileName}|${d.createdAt}"

    fun fullSnapshotFileName(createdAtEpochMillis: Long): String =
        "gajd5_full_${createdAtEpochMillis}.json"

    fun deltaFileName(seq: Int, createdAtEpochMillis: Long): String =
        "gajd5_delta_${seq}_${createdAtEpochMillis}.json"

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun computeRecordHashes(payload: CompleteBackupPayload): Map<String, String> {
        val map = sortedMapOf<String, String>()
        for (j in payload.jobPosts.distinctBy { it.postPrimaryId }) {
            map["$PREFIX_JOB${j.postPrimaryId}"] = sha256Hex(
                json.encodeToString(BackupJobPostRecord.serializer(), j).toByteArray(Charsets.UTF_8)
            )
        }
        for (c in payload.credentials.distinctBy { it.postPrimaryId }) {
            map["$PREFIX_CRED${c.postPrimaryId}"] = sha256Hex(
                json.encodeToString(BackupCredentialRecord.serializer(), c).toByteArray(Charsets.UTF_8)
            )
        }
        for (d in payload.documents) {
            map["$PREFIX_DOC${docKey(d)}"] = sha256Hex(
                json.encodeToString(BackupDocumentMetadata.serializer(), d).toByteArray(Charsets.UTF_8)
            )
        }
        for (i in payload.inboxDocuments) {
            map["$PREFIX_INBOX${inboxKey(i)}"] = sha256Hex(
                json.encodeToString(BackupInboxDocumentRecord.serializer(), i).toByteArray(Charsets.UTF_8)
            )
        }
        for (pd in payload.pendingDeletions.distinctBy { it.postPrimaryId }) {
            map["$PREFIX_PDEL${pd.postPrimaryId}"] = sha256Hex(
                json.encodeToString(BackupPendingDeletionRecord.serializer(), pd).toByteArray(Charsets.UTF_8)
            )
        }
        for (t in payload.pendingDeletionTombstones.distinct()) {
            map["$PREFIX_TOMB$t"] = sha256Hex(t.toByteArray(Charsets.UTF_8))
        }
        for ((k, r) in payload.ruleReports) {
            map["$PREFIX_RULE$k"] = sha256Hex(
                json.encodeToString(CircularRuleDetectionReport.serializer(), r).toByteArray(Charsets.UTF_8)
            )
        }
        if (payload.profileJson != null) {
            map[KEY_PROFILE] = sha256Hex(payload.profileJson.toByteArray(Charsets.UTF_8))
        }
        if (payload.settings != null) {
            map[KEY_SETTINGS] = sha256Hex(
                json.encodeToString(CompleteSettingsBackupPayload.serializer(), payload.settings).toByteArray(Charsets.UTF_8)
            )
        }
        return map
    }

    fun planUpload(
        previousManifest: IncrementalBackupManifest?,
        newPayload: CompleteBackupPayload,
        accountEmail: String,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        createdAtEpochMillis: Long = System.currentTimeMillis(),
        forceFull: Boolean = false
    ): IncrementalPlan {
        val finalized = CompleteBackupCodec.withComputedManifest(
            payload = newPayload,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            createdAtEpochMillis = createdAtEpochMillis
        )
        val newHashes = computeRecordHashes(finalized)
        val expectedAccountHash = CompleteBackupCodec.computeAccountHashHex(accountEmail)

        val canUseIncremental = !forceFull &&
            previousManifest != null &&
            previousManifest.magic == MANIFEST_MAGIC &&
            previousManifest.formatId == FORMAT_ID &&
            previousManifest.formatVersion == FORMAT_VERSION &&
            constantTimeEqualsHex(previousManifest.ownerAccountHashHex, expectedAccountHash) &&
            previousManifest.roomSchemaVersion == CompleteBackupCodec.ROOM_SCHEMA_VERSION &&
            previousManifest.deltaSegments.size < MAX_DELTAS_BEFORE_FULL

        if (!canUseIncremental) {
            val bytes = CompleteBackupCodec.encodePrivateV4(
                payload = finalized,
                accountEmail = accountEmail,
                appVersionName = appVersionName,
                appVersionCode = appVersionCode,
                roomSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
                migrationVersion = CompleteBackupCodec.MIGRATION_VERSION,
                createdAtEpochMillis = createdAtEpochMillis
            )
            return IncrementalPlan.FullSnapshot(
                fileName = fullSnapshotFileName(createdAtEpochMillis),
                bytes = bytes,
                sha256 = sha256Hex(bytes),
                recordHashes = newHashes,
                finalizedPayload = finalized
            )
        }

        val prevHashes = previousManifest!!.recordHashes
        if (prevHashes == newHashes) {
            return IncrementalPlan.NoChange
        }

        val nextSeq = (previousManifest.deltaSegments.maxOfOrNull { it.seq } ?: 0) + 1
        val changedJobs = finalized.jobPosts.distinctBy { it.postPrimaryId }
            .filter { prevHashes["$PREFIX_JOB${it.postPrimaryId}"] != newHashes["$PREFIX_JOB${it.postPrimaryId}"] }
        val changedCreds = finalized.credentials.distinctBy { it.postPrimaryId }
            .filter { prevHashes["$PREFIX_CRED${it.postPrimaryId}"] != newHashes["$PREFIX_CRED${it.postPrimaryId}"] }
        val changedDocs = finalized.documents
            .filter { prevHashes["$PREFIX_DOC${docKey(it)}"] != newHashes["$PREFIX_DOC${docKey(it)}"] }
        val changedInbox = finalized.inboxDocuments
            .filter { prevHashes["$PREFIX_INBOX${inboxKey(it)}"] != newHashes["$PREFIX_INBOX${inboxKey(it)}"] }
        val changedPdel = finalized.pendingDeletions.distinctBy { it.postPrimaryId }
            .filter { prevHashes["$PREFIX_PDEL${it.postPrimaryId}"] != newHashes["$PREFIX_PDEL${it.postPrimaryId}"] }
        val addedTombs = finalized.pendingDeletionTombstones.distinct()
            .filter { "$PREFIX_TOMB$it" !in prevHashes }
        val changedRules = finalized.ruleReports.filter { (k, _) ->
            prevHashes["$PREFIX_RULE$k"] != newHashes["$PREFIX_RULE$k"]
        }
        val profileChanged = prevHashes[KEY_PROFILE] != newHashes[KEY_PROFILE]
        val settingsChanged = prevHashes[KEY_SETTINGS] != newHashes[KEY_SETTINGS]

        val deletedKeys = IncrementalDeletedKeys(
            jobIds = prevHashes.keys.filter { it.startsWith(PREFIX_JOB) && it !in newHashes }.map { it.removePrefix(PREFIX_JOB) },
            credentialIds = prevHashes.keys.filter { it.startsWith(PREFIX_CRED) && it !in newHashes }.map { it.removePrefix(PREFIX_CRED) },
            documentKeys = prevHashes.keys.filter { it.startsWith(PREFIX_DOC) && it !in newHashes }.map { it.removePrefix(PREFIX_DOC) },
            inboxKeys = prevHashes.keys.filter { it.startsWith(PREFIX_INBOX) && it !in newHashes }.map { it.removePrefix(PREFIX_INBOX) },
            pendingDeletionIds = prevHashes.keys.filter { it.startsWith(PREFIX_PDEL) && it !in newHashes }.map { it.removePrefix(PREFIX_PDEL) },
            tombstoneIds = prevHashes.keys.filter { it.startsWith(PREFIX_TOMB) && it !in newHashes }.map { it.removePrefix(PREFIX_TOMB) },
            ruleKeys = prevHashes.keys.filter { it.startsWith(PREFIX_RULE) && it !in newHashes }.map { it.removePrefix(PREFIX_RULE) }
        )

        val prelimDelta = IncrementalDeltaSegment(
            seq = nextSeq,
            previousManifestSha256 = previousManifest.manifestSha256,
            createdAtEpochMillis = createdAtEpochMillis,
            segmentSha256 = "",
            addedOrModifiedJobs = changedJobs,
            addedOrModifiedCredentials = changedCreds,
            addedOrModifiedDocuments = changedDocs,
            addedOrModifiedInboxDocuments = changedInbox,
            addedOrModifiedPendingDeletions = changedPdel,
            addedTombstones = addedTombs,
            addedOrModifiedRuleReports = changedRules,
            updatedProfileJson = if (profileChanged) finalized.profileJson else null,
            profileChanged = profileChanged,
            updatedSettings = if (settingsChanged) finalized.settings else null,
            settingsChanged = settingsChanged,
            deleted = deletedKeys
        )
        val deltaDigest = sha256Hex(json.encodeToString(IncrementalDeltaSegment.serializer(), prelimDelta).toByteArray(Charsets.UTF_8))
        val signedDelta = prelimDelta.copy(segmentSha256 = deltaDigest)
        val bytes = json.encodeToString(IncrementalDeltaSegment.serializer(), signedDelta).toByteArray(Charsets.UTF_8)

        return IncrementalPlan.Delta(
            seq = nextSeq,
            fileName = deltaFileName(nextSeq, createdAtEpochMillis),
            bytes = bytes,
            sha256 = sha256Hex(bytes),
            recordHashes = newHashes,
            finalizedPayload = finalized,
            deltaSummary = IncrementalDeltaSummary.fromSegment(signedDelta)
        )
    }

    fun buildManifest(
        accountEmail: String,
        baseSnapshot: IncrementalSegmentRef,
        deltaSegments: List<IncrementalSegmentRef>,
        recordHashes: Map<String, String>,
        finalizedPayload: CompleteBackupPayload,
        appVersionName: String = "",
        appVersionCode: Long = 0L,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): IncrementalBackupManifest {
        val summary = CompleteBackupCodec.summarizePayload(finalizedPayload)
        val prelim = IncrementalBackupManifest(
            ownerAccountHashHex = CompleteBackupCodec.computeAccountHashHex(accountEmail),
            roomSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
            migrationVersion = CompleteBackupCodec.MIGRATION_VERSION,
            createdAtEpochMillis = createdAtEpochMillis,
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            manifestSha256 = "",
            contentSha256 = finalizedPayload.manifest.contentSha256,
            baseSnapshot = baseSnapshot,
            deltaSegments = deltaSegments.sortedBy { it.seq },
            recordHashes = recordHashes,
            jobsCount = summary.uniqueJobsCount,
            credentialsCount = summary.credentialsCount,
            documentsCount = summary.totalDocumentsCount,
            inboxDocumentsCount = summary.inboxDocumentsCount,
            hasProfile = summary.hasProfile,
            hasSettings = summary.hasSettings
        )
        val digest = sha256Hex(json.encodeToString(IncrementalBackupManifest.serializer(), prelim).toByteArray(Charsets.UTF_8))
        return prelim.copy(manifestSha256 = digest)
    }

    fun encodeManifest(manifest: IncrementalBackupManifest): ByteArray =
        json.encodeToString(IncrementalBackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)

    fun decodeManifest(
        bytes: ByteArray,
        expectedAccountEmail: String
    ): IncrementalBackupManifest? {
        if (bytes.isEmpty() || bytes.size.toLong() > CompleteBackupCodec.MAX_ARCHIVE_BYTES) return null
        return runCatching {
            val m = json.decodeFromString(IncrementalBackupManifest.serializer(), String(bytes, Charsets.UTF_8))
            if (m.magic != MANIFEST_MAGIC || m.formatId != FORMAT_ID || m.formatVersion != FORMAT_VERSION) return null
            if (m.roomSchemaVersion !in 1..CompleteBackupCodec.ROOM_SCHEMA_VERSION) return null
            if (m.manifestSha256.length != 64 || m.baseSnapshot.sha256.length != 64) return null
            val expectedHash = CompleteBackupCodec.computeAccountHashHex(expectedAccountEmail)
            if (!constantTimeEqualsHex(m.ownerAccountHashHex, expectedHash)) return null
            val recomputed = sha256Hex(
                json.encodeToString(IncrementalBackupManifest.serializer(), m.copy(manifestSha256 = ""))
                    .toByteArray(Charsets.UTF_8)
            )
            if (!constantTimeEqualsHex(m.manifestSha256, recomputed)) return null
            m
        }.getOrNull()
    }

    fun reconstructPayload(
        manifest: IncrementalBackupManifest,
        expectedAccountEmail: String,
        baseSnapshotBytes: ByteArray,
        deltaBytesBySeq: Map<Int, ByteArray>
    ): CompleteBackupDecodeResult {
        if (!constantTimeEqualsHex(sha256Hex(baseSnapshotBytes), manifest.baseSnapshot.sha256)) {
            return CompleteBackupDecodeResult.Failure("Base backup snapshot checksum mismatch.")
        }
        val baseRes = CompleteBackupCodec.decodePrivateV4(
            archiveBytes = baseSnapshotBytes,
            expectedAccountEmail = expectedAccountEmail,
            maxSupportedSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION
        )
        if (baseRes !is CompleteBackupDecodeResult.Success) return baseRes

        val base = baseRes.payload
        val jobs = base.jobPosts.associateBy { it.postPrimaryId }.toMutableMap()
        val creds = base.credentials.associateBy { it.postPrimaryId }.toMutableMap()
        val docs = base.documents.associateBy { docKey(it) }.toMutableMap()
        val inbox = base.inboxDocuments.associateBy { inboxKey(it) }.toMutableMap()
        val pdels = base.pendingDeletions.associateBy { it.postPrimaryId }.toMutableMap()
        val tombs = base.pendingDeletionTombstones.toMutableSet()
        val rules = base.ruleReports.toMutableMap()
        var profileJson = base.profileJson
        var settings = base.settings

        for (segRef in manifest.deltaSegments.sortedBy { it.seq }) {
            val segBytes = deltaBytesBySeq[segRef.seq]
                ?: return CompleteBackupDecodeResult.Failure("Missing incremental backup segment #${segRef.seq}.")
            if (!constantTimeEqualsHex(sha256Hex(segBytes), segRef.sha256)) {
                return CompleteBackupDecodeResult.Failure("Incremental backup segment #${segRef.seq} is corrupted.")
            }
            val seg = runCatching {
                json.decodeFromString(IncrementalDeltaSegment.serializer(), String(segBytes, Charsets.UTF_8))
            }.getOrElse {
                return CompleteBackupDecodeResult.Failure("Incremental backup segment #${segRef.seq} is unreadable.")
            }
            if (seg.magic != DELTA_MAGIC || seg.formatVersion != FORMAT_VERSION || seg.seq != segRef.seq) {
                return CompleteBackupDecodeResult.Failure("Incremental backup segment #${segRef.seq} metadata mismatch.")
            }
            val segDigest = sha256Hex(
                json.encodeToString(IncrementalDeltaSegment.serializer(), seg.copy(segmentSha256 = ""))
                    .toByteArray(Charsets.UTF_8)
            )
            if (!constantTimeEqualsHex(seg.segmentSha256, segDigest)) {
                return CompleteBackupDecodeResult.Failure("Incremental backup segment #${segRef.seq} integrity check failed.")
            }

            // Apply deletions first, then additions/modifications.
            seg.deleted.jobIds.forEach { jobs.remove(it) }
            seg.deleted.credentialIds.forEach { creds.remove(it) }
            seg.deleted.documentKeys.forEach { docs.remove(it) }
            seg.deleted.inboxKeys.forEach { inbox.remove(it) }
            seg.deleted.pendingDeletionIds.forEach { pdels.remove(it) }
            seg.deleted.tombstoneIds.forEach { tombs.remove(it) }
            seg.deleted.ruleKeys.forEach { rules.remove(it) }

            seg.addedOrModifiedJobs.forEach { jobs[it.postPrimaryId] = it }
            seg.addedOrModifiedCredentials.forEach { creds[it.postPrimaryId] = it }
            seg.addedOrModifiedDocuments.forEach { docs[docKey(it)] = it }
            seg.addedOrModifiedInboxDocuments.forEach { inbox[inboxKey(it)] = it }
            seg.addedOrModifiedPendingDeletions.forEach { pdels[it.postPrimaryId] = it }
            tombs.addAll(seg.addedTombstones)
            seg.addedOrModifiedRuleReports.forEach { (k, v) -> rules[k] = v }
            if (seg.profileChanged) profileJson = seg.updatedProfileJson
            if (seg.settingsChanged) settings = seg.updatedSettings
        }

        val reconstructed = CompleteBackupCodec.withComputedManifest(
            payload = CompleteBackupPayload(
                jobPosts = jobs.values.toList(),
                credentials = creds.values.toList(),
                documents = docs.values.toList(),
                inboxDocuments = inbox.values.toList(),
                pendingDeletionTombstones = tombs.toList(),
                pendingDeletions = pdels.values.toList(),
                profileJson = profileJson,
                settings = settings,
                ruleReports = rules
            ),
            appVersionName = manifest.appVersionName,
            appVersionCode = manifest.appVersionCode,
            createdAtEpochMillis = manifest.createdAtEpochMillis
        )
        return CompleteBackupDecodeResult.Success(reconstructed)
    }

    private fun constantTimeEqualsHex(a: String, b: String): Boolean {
        val ab = a.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        val bb = b.trim().lowercase(Locale.ENGLISH).toByteArray(Charsets.UTF_8)
        if (ab.size != bb.size) return false
        var diff = 0
        for (i in ab.indices) diff = diff or (ab[i].toInt() xor bb[i].toInt())
        return diff == 0
    }
}
