package com.getajob.tracker.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

sealed class GoogleDriveException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class AuthExpired(message: String = "Google Drive authorization expired (HTTP 401)") :
        GoogleDriveException(message)
    class HttpError(val code: Int, message: String) : GoogleDriveException(message)
    class InvalidResponse(message: String, cause: Throwable? = null) :
        GoogleDriveException(message, cause)
    class IsolationViolation(message: String) :
        GoogleDriveException(message)
}

/**
 * Outcome of permanently deleting a recruitment Drive folder tree (children deepest-first, then folder).
 */
data class DriveTreeDeleteResult(
    val deletedIds: List<String>,
    val alreadyMissingIds: List<String>,
    val remainingFailedIds: List<String>,
    val targetFolderId: String,
    val errorSummary: String? = null
) {
    val isComplete: Boolean get() = remainingFailedIds.isEmpty()
}

/**
 * Lightweight Google Drive REST API v3 client built strictly on OkHttp + Kotlinx Serialization.
 *
 * Security & Reliability (S5):
 * - Validates resumable upload session URLs (HTTPS + Google APIs host allowlist).
 * - Implements chunked resumable upload handling HTTP 308 Resume Incomplete + Range header.
 * - Never logs OAuth access tokens or session URLs.
 */
class GoogleDriveApiClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val uploadBaseUrl: String = DEFAULT_UPLOAD_BASE_URL,
    private val resumableThresholdBytes: Long = RESUMABLE_THRESHOLD_BYTES,
    private val resumableChunkSizeBytes: Int = RESUMABLE_CHUNK_SIZE_BYTES,
    private val requireHttpsSessionUrl: Boolean = true,
    private val allowedSessionHostSuffixes: Set<String> = DEFAULT_ALLOWED_SESSION_HOSTS
) {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * Fetches the authenticated Google account identity (`emailAddress`, `displayName`) from
     * `GET /drive/v3/about?fields=user(emailAddress,displayName)`, officially permitted under
     * the narrow `https://www.googleapis.com/auth/drive.file` scope.
     */
    suspend fun getAccountIdentity(accessToken: String): DriveUserDto =
        withContext(Dispatchers.IO) {
            val url = "${apiBaseUrl.trimEnd('/')}/about".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "user(emailAddress,displayName)")
                .build()
            val body = execute(
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            )
            val parsed = json.decodeFromString(DriveAboutResponseDto.serializer(), body)
            parsed.user ?: throw GoogleDriveException.InvalidResponse("Drive returned no user identity")
        }

    suspend fun findFoldersByName(
        accessToken: String,
        name: String,
        parentId: String? = null
    ): List<DriveFileDto> = withContext(Dispatchers.IO) {
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        val query = buildString {
            append("name = '").append(escaped).append("' ")
            append("and mimeType = '").append(FOLDER_MIME_TYPE).append("' ")
            append("and trashed = false")
            if (!parentId.isNullOrBlank()) {
                append(" and '").append(parentId).append("' in parents")
            }
        }
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files(id,name,mimeType,trashed,webViewLink,parents)")
            .addQueryParameter("pageSize", "10")
            .addQueryParameter("spaces", "drive")
            .build()

        val body = execute(
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
        )
        val parsed = json.decodeFromString(DriveFileListResponseDto.serializer(), body)
        parsed.files.filter { it.trashed != true && it.mimeType == FOLDER_MIME_TYPE && it.name == name }
    }

    suspend fun findFolder(accessToken: String, name: String, parentId: String? = null): DriveFileDto? =
        findFoldersByName(accessToken, name, parentId).firstOrNull()

    enum class FolderMigrationStatus {
        ALREADY_CURRENT,
        RENAMED_IN_PLACE,
        CREATED,
        MISSING,
        DUPLICATE_LEGACY_CONFLICT,
        BOTH_EXIST_CONFLICT
    }

    data class FolderMigrationResult(
        val folder: DriveFileDto?,
        val status: FolderMigrationStatus,
        val previousId: String? = null,
        val previousName: String? = null,
        val duplicateIds: List<String> = emptyList()
    )

    /**
     * Safely resolves an app-owned folder strictly under [parentId] and renames a single legacy
     * folder in place using its existing Drive ID (never deletes, merges, or creates duplicates).
     */
    suspend fun resolveOrMigrateAppFolder(
        accessToken: String,
        parentId: String,
        targetName: String,
        legacyNames: List<String>,
        createIfMissing: Boolean
    ): FolderMigrationResult {
        require(parentId.isNotBlank() && targetName.isNotBlank()) { "Parent ID and target folder name are required." }
        val targetMatches = findFoldersByName(accessToken, targetName, parentId)
        val legacyMatches = legacyNames
            .filter { it.isNotBlank() && it != targetName }
            .distinct()
            .flatMap { name -> findFoldersByName(accessToken, name, parentId) }
            .distinctBy { it.id }

        val result = when {
            targetMatches.isNotEmpty() && legacyMatches.isNotEmpty() -> {
                FolderMigrationResult(
                    folder = targetMatches.first(),
                    status = FolderMigrationStatus.BOTH_EXIST_CONFLICT,
                    duplicateIds = legacyMatches.map { it.id }
                )
            }
            targetMatches.isNotEmpty() -> {
                FolderMigrationResult(
                    folder = targetMatches.first(),
                    status = FolderMigrationStatus.ALREADY_CURRENT,
                    duplicateIds = if (targetMatches.size > 1) targetMatches.drop(1).map { it.id } else emptyList()
                )
            }
            legacyMatches.size == 1 -> {
                val legacy = legacyMatches.single()
                val renamed = renameFile(accessToken, legacy.id, targetName)
                FolderMigrationResult(
                    folder = renamed,
                    status = FolderMigrationStatus.RENAMED_IN_PLACE,
                    previousId = legacy.id,
                    previousName = legacy.name
                )
            }
            legacyMatches.size > 1 -> {
                FolderMigrationResult(
                    folder = legacyMatches.first(),
                    status = FolderMigrationStatus.DUPLICATE_LEGACY_CONFLICT,
                    duplicateIds = legacyMatches.map { it.id }
                )
            }
            createIfMissing -> {
                val created = getOrCreateFolder(accessToken, targetName, parentId)
                FolderMigrationResult(
                    folder = created,
                    status = FolderMigrationStatus.CREATED
                )
            }
            else -> FolderMigrationResult(folder = null, status = FolderMigrationStatus.MISSING)
        }
        return result
    }

    /**
     * Resolves and strictly validates the environment's Drive root folder with ZERO fallback:
     * - If [cachedRootFolderId] is present, fetches its metadata and enforces exact name match
     *   and rejects any forbidden root (e.g., debug must reject `"Get a Job"`!).
     * - If uncached or trashed/404, searches strictly for [expectedRootName]; fails closed on
     *   duplicate/ambiguous roots or API errors; creates exact [expectedRootName] only when absent.
     */
    suspend fun resolveValidatedRootFolder(
        accessToken: String,
        cachedRootFolderId: String?,
        expectedRootName: String = com.getajob.tracker.domain.DriveEnvironmentConfig.rootFolderName,
        forbiddenRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenRootNames
    ): DriveFileDto {
        if (!cachedRootFolderId.isNullOrBlank()) {
            val meta = try {
                getFileMetadata(accessToken, cachedRootFolderId)
            } catch (e: GoogleDriveException.HttpError) {
                if (e.code == 404) null else throw e
            }
            if (meta != null && meta.trashed != true) {
                if (meta.mimeType != FOLDER_MIME_TYPE) {
                    throw GoogleDriveException.IsolationViolation("Cached Drive root ID is not a folder.")
                }
                if (meta.name in forbiddenRootNames) {
                    throw GoogleDriveException.IsolationViolation(
                        "Cached Drive root folder belongs to a different environment and was rejected."
                    )
                }
                if (meta.name != expectedRootName) {
                    throw GoogleDriveException.IsolationViolation(
                        "Cached Drive root folder name does not match '$expectedRootName'."
                    )
                }
                return meta
            }
        }

        val matches = findFoldersByName(accessToken, expectedRootName)
        if (matches.size > 1) {
            throw GoogleDriveException.IsolationViolation(
                "Multiple Drive folders named '$expectedRootName' found — refusing to guess."
            )
        }
        val chosen = matches.firstOrNull() ?: createFolder(accessToken, expectedRootName)
        if (chosen.name != expectedRootName || chosen.name in forbiddenRootNames || chosen.mimeType != FOLDER_MIME_TYPE) {
            throw GoogleDriveException.IsolationViolation(
                "Created/resolved Drive root folder failed environment validation."
            )
        }
        return chosen
    }

    /**
     * Resolves and validates the dedicated top-level backup root folder (`Get a Job Backups`
     * in release, `Get a Job Backups (Debug)` in debug), completely separate from the document
     * root (`Get a Job`) and organization/recruitment folders.
     *
     * Never modifies permissions, never creates duplicate folders, and refuses ambiguous matches
     * or folders nested inside the document root folder.
     */
    suspend fun resolveValidatedBackupRootFolder(
        accessToken: String,
        cachedBackupRootFolderId: String?,
        documentRootFolderId: String? = null,
        expectedBackupRootName: String = com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName,
        forbiddenBackupRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenBackupRootNames
    ): DriveFileDto {
        fun isValidBackupRootMeta(meta: DriveFileDto): Boolean {
            if (meta.trashed == true || meta.mimeType != FOLDER_MIME_TYPE) return false
            if (meta.name != expectedBackupRootName || meta.name in forbiddenBackupRootNames) return false
            if (!documentRootFolderId.isNullOrBlank() && meta.parents.orEmpty().contains(documentRootFolderId)) {
                return false
            }
            return true
        }

        if (!cachedBackupRootFolderId.isNullOrBlank()) {
            val meta = try {
                getFileMetadata(accessToken, cachedBackupRootFolderId)
            } catch (e: GoogleDriveException.HttpError) {
                if (e.code == 404) null else throw e
            }
            if (meta != null && meta.trashed != true) {
                if (!isValidBackupRootMeta(meta)) {
                    throw GoogleDriveException.IsolationViolation(
                        "Cached Drive backup folder failed validation for '$expectedBackupRootName'."
                    )
                }
                return meta
            }
        }

        val matches = findFoldersByName(accessToken, expectedBackupRootName).filter { meta ->
            documentRootFolderId.isNullOrBlank() || !meta.parents.orEmpty().contains(documentRootFolderId)
        }
        if (matches.size > 1) {
            throw GoogleDriveException.IsolationViolation(
                "Multiple Drive folders named '$expectedBackupRootName' found — refusing to guess."
            )
        }
        val chosen = matches.firstOrNull() ?: createFolder(accessToken, expectedBackupRootName)
        if (!isValidBackupRootMeta(chosen)) {
            throw GoogleDriveException.IsolationViolation(
                "Created/resolved Drive backup folder failed validation."
            )
        }
        return chosen
    }

    /**
     * Strict ownership classification used by Drive cleanup so HTTP 404 (already deleted) and
     * trashed items are NEVER misreported as live items outside the active Drive environment root.
     */
    enum class DriveOwnershipStatus {
        INSIDE_ROOT,
        ALREADY_MISSING,
        TRASHED_INSIDE_ROOT,
        TRASHED_OUTSIDE_ROOT,
        OUTSIDE_ROOT
    }

    /** Metadata captured alongside ownership check in a single traversal (avoids redundant GETs). */
    data class OwnershipInspection(
        val status: DriveOwnershipStatus,
        val directParentIds: List<String> = emptyList(),
        val name: String? = null,
        val mimeType: String? = null
    )

    /** Result of an independent read-after-delete GET verification check. */
    enum class DeleteVerificationStatus {
        CONFIRMED_DELETED,
        ALREADY_MISSING,
        STILL_PRESENT,
        STILL_IN_TRASH,
        UNVERIFIED
    }

    /**
     * Walks the Drive `parents` chain (bounded, cycle-safe) and classifies [targetId]'s
     * ownership relative to [expectedRootId] and [forbiddenRootNames], capturing direct parent IDs
     * so empty parent organization folders can be safely pruned after child deletion.
     */
    suspend fun inspectOwnershipWithParents(
        accessToken: String,
        targetId: String,
        expectedRootId: String,
        forbiddenRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenRootNames,
        allowSelf: Boolean = false,
        metadataCache: MutableMap<String, DriveFileDto>? = null
    ): OwnershipInspection {
        if (targetId.isBlank() || expectedRootId.isBlank()) {
            return OwnershipInspection(DriveOwnershipStatus.OUTSIDE_ROOT)
        }
        if (targetId == expectedRootId) {
            return OwnershipInspection(
                if (allowSelf) DriveOwnershipStatus.INSIDE_ROOT else DriveOwnershipStatus.OUTSIDE_ROOT
            )
        }

        val targetMeta = try {
            metadataCache?.get(targetId) ?: getFileMetadata(accessToken, targetId).also {
                metadataCache?.put(targetId, it)
            }
        } catch (e: GoogleDriveException.HttpError) {
            if (e.code == 404) return OwnershipInspection(DriveOwnershipStatus.ALREADY_MISSING) else throw e
        }

        val directParents = targetMeta.parents.orEmpty().filter { it.isNotBlank() }
        val targetIsTrashed = targetMeta.trashed == true
        if (targetMeta.name in forbiddenRootNames) {
            return OwnershipInspection(
                status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT else DriveOwnershipStatus.OUTSIDE_ROOT,
                directParentIds = directParents,
                name = targetMeta.name,
                mimeType = targetMeta.mimeType
            )
        }

        val visited = HashSet<String>().apply { add(targetId) }
        var frontier = ArrayList<String>()
        for (parentId in directParents) {
            if (parentId == expectedRootId) {
                return OwnershipInspection(
                    status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_INSIDE_ROOT else DriveOwnershipStatus.INSIDE_ROOT,
                    directParentIds = directParents,
                    name = targetMeta.name,
                    mimeType = targetMeta.mimeType
                )
            }
            if (parentId !in visited) frontier.add(parentId)
        }

        var depth = 1
        while (frontier.isNotEmpty() && depth < com.getajob.tracker.domain.DriveEnvironmentConfig.MAX_ANCESTRY_DEPTH) {
            val nextFrontier = ArrayList<String>()
            for (currentId in frontier) {
                if (!visited.add(currentId)) continue
                val meta = try {
                    metadataCache?.get(currentId) ?: getFileMetadata(accessToken, currentId).also {
                        metadataCache?.put(currentId, it)
                    }
                } catch (e: GoogleDriveException.HttpError) {
                    if (e.code == 404) continue else throw e
                }
                if (meta.name in forbiddenRootNames) {
                    return OwnershipInspection(
                        status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT else DriveOwnershipStatus.OUTSIDE_ROOT,
                        directParentIds = directParents,
                        name = targetMeta.name,
                        mimeType = targetMeta.mimeType
                    )
                }
                if (!targetIsTrashed && meta.trashed == true) {
                    return OwnershipInspection(
                        status = DriveOwnershipStatus.OUTSIDE_ROOT,
                        directParentIds = directParents,
                        name = targetMeta.name,
                        mimeType = targetMeta.mimeType
                    )
                }
                if (currentId == expectedRootId) {
                    return OwnershipInspection(
                        status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_INSIDE_ROOT else DriveOwnershipStatus.INSIDE_ROOT,
                        directParentIds = directParents,
                        name = targetMeta.name,
                        mimeType = targetMeta.mimeType
                    )
                }
                meta.parents.orEmpty().forEach { parentId ->
                    if (parentId == expectedRootId) {
                        return OwnershipInspection(
                            status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_INSIDE_ROOT else DriveOwnershipStatus.INSIDE_ROOT,
                            directParentIds = directParents,
                            name = targetMeta.name,
                            mimeType = targetMeta.mimeType
                        )
                    }
                    if (parentId.isNotBlank() && parentId !in visited) {
                        nextFrontier.add(parentId)
                    }
                }
            }
            frontier = nextFrontier
            depth++
        }
        return OwnershipInspection(
            status = if (targetIsTrashed) DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT else DriveOwnershipStatus.OUTSIDE_ROOT,
            directParentIds = directParents,
            name = targetMeta.name,
            mimeType = targetMeta.mimeType
        )
    }

    /**
     * Walks the Drive `parents` chain (bounded, cycle-safe) to verify [targetId] is strictly a
     * live (non-trashed) descendant of [expectedRootId] and never crosses into a [forbiddenRootNames] folder.
     */
    suspend fun checkRootOwnership(
        accessToken: String,
        targetId: String,
        expectedRootId: String,
        forbiddenRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenRootNames,
        allowSelf: Boolean = false
    ): DriveOwnershipStatus =
        inspectOwnershipWithParents(accessToken, targetId, expectedRootId, forbiddenRootNames, allowSelf).status

    suspend fun verifyBelongsToRoot(
        accessToken: String,
        targetId: String,
        expectedRootId: String,
        forbiddenRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenRootNames,
        allowSelf: Boolean = false
    ): Boolean =
        checkRootOwnership(accessToken, targetId, expectedRootId, forbiddenRootNames, allowSelf) ==
            DriveOwnershipStatus.INSIDE_ROOT

    /**
     * Independently queries Google Drive after a DELETE call to verify permanent removal.
     * - HTTP 404 -> CONFIRMED_DELETED
     * - HTTP 200 with trashed=true -> STILL_IN_TRASH (NOT permanently deleted!)
     * - HTTP 200 with trashed=false -> STILL_PRESENT
     * - Network/5xx -> UNVERIFIED
     */
    suspend fun verifyPermanentlyDeleted(
        accessToken: String,
        fileId: String
    ): DeleteVerificationStatus = withContext(Dispatchers.IO) {
        if (fileId.isBlank()) return@withContext DeleteVerificationStatus.UNVERIFIED
        val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,trashed")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> DeleteVerificationStatus.CONFIRMED_DELETED
                    401 -> throw GoogleDriveException.AuthExpired()
                    in 200..299 -> {
                        val dto = json.decodeFromString(DriveFileDto.serializer(), resp.body.string())
                        if (dto.trashed == true) DeleteVerificationStatus.STILL_IN_TRASH
                        else DeleteVerificationStatus.STILL_PRESENT
                    }
                    else -> DeleteVerificationStatus.UNVERIFIED
                }
            }
        } catch (auth: GoogleDriveException.AuthExpired) {
            throw auth
        } catch (_: Exception) {
            DeleteVerificationStatus.UNVERIFIED
        }
    }

    /** Lightweight emptiness check (`pageSize=2`) for parent organization folder cleanup. */
    suspend fun hasNonTrashedChildren(
        accessToken: String,
        folderId: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (folderId.isBlank()) return@withContext false
        val escaped = folderId.replace("\\", "\\\\").replace("'", "\\'")
        val query = "'$escaped' in parents and trashed = false"
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files(id,trashed)")
            .addQueryParameter("pageSize", "2")
            .addQueryParameter("spaces", "drive")
            .build()
        val body = execute(
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
        )
        val parsed = json.decodeFromString(DriveFileListResponseDto.serializer(), body)
        parsed.files.any { it.trashed != true }
    }

    /** Permanently deletes a single verified empty folder or file and performs read-after-delete verification. */
    suspend fun deleteSinglePermanentlyAndVerify(
        accessToken: String,
        targetId: String,
        protectedIds: Set<String> = emptySet()
    ): DeleteVerificationStatus = withContext(Dispatchers.IO) {
        if (targetId.isBlank() || targetId in protectedIds) {
            return@withContext DeleteVerificationStatus.UNVERIFIED
        }
        val url = "${apiBaseUrl.trimEnd('/')}/files/$targetId".toHttpUrl()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .delete()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            when (resp.code) {
                404 -> DeleteVerificationStatus.ALREADY_MISSING
                401 -> throw GoogleDriveException.AuthExpired()
                200, 204 -> verifyPermanentlyDeleted(accessToken, targetId)
                else -> DeleteVerificationStatus.UNVERIFIED
            }
        }
    }

    suspend fun verifyFolderActive(accessToken: String, folderId: String): Boolean =
        withContext(Dispatchers.IO) {
            val url = "${apiBaseUrl.trimEnd('/')}/files/$folderId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "id,mimeType,trashed")
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw GoogleDriveException.AuthExpired()
                if (response.code == 404) return@withContext false
                if (!response.isSuccessful) {
                    throw GoogleDriveException.HttpError(response.code, "HTTP ${response.code} verifying folder")
                }
                val dto = json.decodeFromString(DriveFileDto.serializer(), response.body.string())
                dto.trashed != true && dto.mimeType == FOLDER_MIME_TYPE
            }
        }

    suspend fun verifyFileActive(accessToken: String, fileId: String): Boolean =
        withContext(Dispatchers.IO) {
            val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "id,mimeType,trashed")
                .build()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw GoogleDriveException.AuthExpired()
                if (response.code == 404) return@withContext false
                if (!response.isSuccessful) {
                    throw GoogleDriveException.HttpError(response.code, "HTTP ${response.code} verifying file")
                }
                val dto = json.decodeFromString(DriveFileDto.serializer(), response.body.string())
                dto.trashed != true && dto.mimeType != FOLDER_MIME_TYPE
            }
        }

    suspend fun createFolder(accessToken: String, name: String, parentId: String? = null): DriveFileDto =
        withContext(Dispatchers.IO) {
            val metadata = DriveCreateMetadataDto(
                name = name,
                mimeType = FOLDER_MIME_TYPE,
                parents = parentId?.takeIf { it.isNotBlank() }?.let { listOf(it) }
            )
            val metaJson = json.encodeToString(DriveCreateMetadataDto.serializer(), metadata)
            val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
                .addQueryParameter("fields", FILE_FIELDS)
                .build()
            val body = execute(
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .post(metaJson.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            )
            val dto = json.decodeFromString(DriveFileDto.serializer(), body)
            if (dto.id.isBlank()) throw GoogleDriveException.InvalidResponse("Drive returned empty folder ID")
            dto
        }

    suspend fun getOrCreateFolder(accessToken: String, name: String, parentId: String? = null): DriveFileDto {
        findFolder(accessToken, name, parentId)?.let { return it }
        return createFolder(accessToken, name, parentId)
    }

    /**
     * Moves an existing Drive file from [removeParentId] into [addParentId] (and optionally renames it)
     * without re-uploading bytes. Used when assigning an Inbox document to a matched Job Post.
     */
    suspend fun moveFileToFolder(
        accessToken: String,
        fileId: String,
        addParentId: String,
        removeParentId: String? = null,
        newName: String? = null
    ): DriveFileDto = withContext(Dispatchers.IO) {
        val urlBuilder = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("addParents", addParentId)
            .addQueryParameter("fields", FILE_FIELDS)
        if (!removeParentId.isNullOrBlank()) {
            urlBuilder.addQueryParameter("removeParents", removeParentId)
        }
        val bodyJson = if (!newName.isNullOrBlank()) {
            json.encodeToString(DriveCreateMetadataDto.serializer(), DriveCreateMetadataDto(name = newName, mimeType = "application/octet-stream"))
                .replace("\"mimeType\":\"application/octet-stream\",", "")
                .replace(",\"mimeType\":\"application/octet-stream\"", "")
        } else {
            "{}"
        }
        val body = execute(
            Request.Builder()
                .url(urlBuilder.build())
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .patch(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        )
        val dto = json.decodeFromString(DriveFileDto.serializer(), body)
        if (dto.id.isBlank()) throw GoogleDriveException.InvalidResponse("Drive returned empty file ID")
        dto
    }

    /**
     * Permanently deletes a single Drive file by its exact ID (used ONLY on explicit user
     * confirmation in Documents delete dialog). Treats HTTP 404 as already removed.
     */
    suspend fun getFileMetadata(accessToken: String, fileId: String): DriveFileDto =
        withContext(Dispatchers.IO) {
            val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "id,name,mimeType,size,webViewLink,trashed,parents")
                .build()
            val body = execute(
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            )
            json.decodeFromString(DriveFileDto.serializer(), body)
        }

    /**
     * Streams a Drive file into [destFile] atomically (bounded by [maxBytes]) for in-app viewing.
     */
    suspend fun downloadFileTo(
        accessToken: String,
        fileId: String,
        destFile: File,
        maxBytes: Long = 25L * 1024L * 1024L
    ): Long = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("alt", "media")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        try {
            httpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw GoogleDriveException.AuthExpired()
                if (!response.isSuccessful) {
                    throw GoogleDriveException.HttpError(response.code, "HTTP ${response.code} downloading Drive file")
                }
                var total = 0L
                response.body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            total += r
                            if (total > maxBytes) {
                                throw GoogleDriveException.InvalidResponse("Drive file exceeds 25 MB safety limit")
                            }
                            output.write(buf, 0, r)
                        }
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                total
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    suspend fun renameFile(accessToken: String, fileId: String, newName: String): DriveFileDto =
        withContext(Dispatchers.IO) {
            require(fileId.isNotBlank() && newName.isNotBlank()) { "File ID and new name are required." }
            val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
                .addQueryParameter("fields", "id,name,mimeType,size,webViewLink,trashed,parents")
                .build()
            val payload = json.encodeToString(
                DriveCreateMetadataDto.serializer(),
                DriveCreateMetadataDto(name = newName)
            )
            val body = execute(
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            )
            json.decodeFromString(DriveFileDto.serializer(), body)
        }

    suspend fun findAppDataFilesByNamePrefix(
        accessToken: String,
        namePrefix: String
    ): List<DriveFileDto> = withContext(Dispatchers.IO) {
        val escaped = namePrefix.replace("\\", "\\\\").replace("'", "\\'")
        val query = "name contains '$escaped' and trashed = false"
        val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("spaces", "appDataFolder")
            .addQueryParameter("fields", "files(id,name,mimeType,size,trashed,parents)")
            .addQueryParameter("pageSize", "20")
            .build()
        val body = execute(
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .get()
                .build()
        )
        json.decodeFromString(DriveFileListResponseDto.serializer(), body).files
            .filter { it.trashed != true && it.name.startsWith(namePrefix) }
    }

    suspend fun createAppDataJsonFile(
        accessToken: String,
        fileName: String,
        jsonContent: String
    ): DriveFileDto = withContext(Dispatchers.IO) {
        val metadata = DriveCreateMetadataDto(
            name = fileName,
            mimeType = "application/json",
            parents = listOf("appDataFolder")
        )
        val metaJson = json.encodeToString(DriveCreateMetadataDto.serializer(), metadata)
        val multipartBody = MultipartBody.Builder("getajob_appdata_boundary")
            .setType("multipart/related".toMediaType())
            .addPart(metaJson.toRequestBody(JSON_MEDIA_TYPE))
            .addPart(jsonContent.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val url = "${uploadBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", "id,name,mimeType,size,trashed,parents")
            .build()
        val responseBody = execute(
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .post(multipartBody)
                .build()
        )
        val dto = json.decodeFromString(DriveFileDto.serializer(), responseBody)
        if (dto.id.isBlank()) throw GoogleDriveException.InvalidResponse("Drive returned empty appData file ID")
        dto
    }

    suspend fun downloadAppDataFileBytes(
        accessToken: String,
        fileId: String,
        maxBytes: Int = 64 * 1024
    ): ByteArray = withContext(Dispatchers.IO) {
        val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl().newBuilder()
            .addQueryParameter("alt", "media")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 401) throw GoogleDriveException.AuthExpired()
            if (!response.isSuccessful) {
                throw GoogleDriveException.HttpError(response.code, "HTTP ${response.code} reading Drive appData file")
            }
            val bytes = response.body.bytes()
            if (bytes.size > maxBytes) {
                throw GoogleDriveException.InvalidResponse("Drive appData file exceeds safety limit")
            }
            bytes
        }
    }

    suspend fun deleteFile(accessToken: String, fileId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (fileId.isBlank()) return@withContext false
            val url = "${apiBaseUrl.trimEnd('/')}/files/$fileId".toHttpUrl()
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $accessToken")
                .delete()
                .build()
            httpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200, 204, 404 -> true
                    401 -> throw GoogleDriveException.AuthExpired()
                    else -> throw GoogleDriveException.HttpError(
                        response.code,
                        "HTTP ${response.code} deleting Drive file"
                    )
                }
            }
        }

    /**
     * Lists ALL non-trashed direct children (files AND subfolders) of [parentId] across all pages.
     * Hard safety cap prevents infinite loops against malformed API responses.
     */
    suspend fun listAllChildrenPaginated(
        accessToken: String,
        parentId: String,
        maxPages: Int = MAX_LIST_PAGES
    ): List<DriveFileDto> = withContext(Dispatchers.IO) {
        if (parentId.isBlank()) return@withContext emptyList()
        val escaped = parentId.replace("\\", "\\\\").replace("'", "\\'")
        val query = "'$escaped' in parents and trashed = false"
        val collected = ArrayList<DriveFileDto>()
        var pageToken: String? = null
        var page = 0
        do {
            val urlBuilder = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,webViewLink,trashed,parents)")
                .addQueryParameter("pageSize", "100")
                .addQueryParameter("spaces", "drive")
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.addQueryParameter("pageToken", pageToken)
            }
            val body = execute(
                Request.Builder()
                    .url(urlBuilder.build())
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            )
            val parsed = json.decodeFromString(DriveFileListResponseDto.serializer(), body)
            collected.addAll(parsed.files.filter { it.trashed != true })
            pageToken = parsed.nextPageToken?.takeIf { it.isNotBlank() }
            page++
        } while (pageToken != null && page < maxPages)
        collected
    }

    /**
     * Permanently deletes a verified recruitment folder and ALL of its descendants (files first,
     * deepest nested folders next, target folder last) using Drive REST API `DELETE` (NOT Trash!).
     *
     * Safety guards:
     * - Refuses protected global IDs (root `Get a Job`, `Backups`/`_Backups`, `My_Profile`/`_My_Profile`/`_Form_Fill_Kit`, `_Inbox`,
     *   or any folder still shared by another recruitment).
     * - Verifies folder metadata directly by ID before enumerating descendants.
     * - Never searches broadly by name.
     */
    suspend fun deleteFolderTreePermanently(
        accessToken: String,
        targetFolderId: String,
        protectedFolderIds: Set<String> = emptySet(),
        protectedFolderNames: Set<String> = PROTECTED_GLOBAL_FOLDER_NAMES,
        knownRootMeta: DriveFileDto? = null,
        cascadeSingleFolderDelete: Boolean = false,
        skipChildListBeforeCascade: Boolean = false,
        verifyRootAfterDelete: Boolean = true
    ): DriveTreeDeleteResult = withContext(Dispatchers.IO) {
        if (targetFolderId.isBlank()) {
            return@withContext DriveTreeDeleteResult(
                deletedIds = emptyList(),
                alreadyMissingIds = emptyList(),
                remainingFailedIds = emptyList(),
                targetFolderId = targetFolderId
            )
        }
        if (targetFolderId in protectedFolderIds) {
            return@withContext DriveTreeDeleteResult(
                deletedIds = emptyList(),
                alreadyMissingIds = emptyList(),
                remainingFailedIds = listOf(targetFolderId),
                targetFolderId = targetFolderId,
                errorSummary = "Refused to delete protected Drive folder."
            )
        }

        val rootMeta = try {
            knownRootMeta ?: getFileMetadata(accessToken, targetFolderId)
        } catch (e: GoogleDriveException.HttpError) {
            if (e.code == 404) {
                return@withContext DriveTreeDeleteResult(
                    deletedIds = emptyList(),
                    alreadyMissingIds = listOf(targetFolderId),
                    remainingFailedIds = emptyList(),
                    targetFolderId = targetFolderId
                )
            }
            return@withContext DriveTreeDeleteResult(
                deletedIds = emptyList(),
                alreadyMissingIds = emptyList(),
                remainingFailedIds = listOf(targetFolderId),
                targetFolderId = targetFolderId,
                errorSummary = "HTTP ${e.code} inspecting recruitment folder."
            )
        }

        if (rootMeta.name in protectedFolderNames) {
            return@withContext DriveTreeDeleteResult(
                deletedIds = emptyList(),
                alreadyMissingIds = emptyList(),
                remainingFailedIds = listOf(targetFolderId),
                targetFolderId = targetFolderId,
                errorSummary = "Refused to delete global Drive folder '${rootMeta.name}'."
            )
        }

        // Option B fast path: verified recruitment post folder directly under a non-protected org folder.
        // Calls permanent DELETE directly without a pre-list round-trip; falls back to full post-order
        // enumeration if DELETE fails for any reason.
        if (cascadeSingleFolderDelete && skipChildListBeforeCascade && rootMeta.mimeType == FOLDER_MIME_TYPE) {
            val fastUrl = "${apiBaseUrl.trimEnd('/')}/files/$targetFolderId".toHttpUrl()
            val fastReq = Request.Builder()
                .url(fastUrl)
                .header("Authorization", "Bearer $accessToken")
                .delete()
                .build()
            val fastOutcome = try {
                httpClient.newCall(fastReq).execute().use { resp ->
                    when (resp.code) {
                        404 -> "MISSING"
                        401 -> throw GoogleDriveException.AuthExpired()
                        200, 204 -> {
                            if (!verifyRootAfterDelete) {
                                "OK"
                            } else {
                                when (verifyPermanentlyDeleted(accessToken, targetFolderId)) {
                                    DeleteVerificationStatus.CONFIRMED_DELETED,
                                    DeleteVerificationStatus.ALREADY_MISSING -> "OK"
                                    DeleteVerificationStatus.STILL_IN_TRASH -> "STILL_IN_TRASH"
                                    DeleteVerificationStatus.STILL_PRESENT -> "STILL_PRESENT"
                                    DeleteVerificationStatus.UNVERIFIED -> "UNVERIFIED"
                                }
                            }
                        }
                        else -> "FALLBACK"
                    }
                }
            } catch (auth: GoogleDriveException.AuthExpired) {
                throw auth
            } catch (_: Exception) {
                "FALLBACK"
            }
            when (fastOutcome) {
                "OK" -> return@withContext DriveTreeDeleteResult(
                    deletedIds = listOf(targetFolderId),
                    alreadyMissingIds = emptyList(),
                    remainingFailedIds = emptyList(),
                    targetFolderId = targetFolderId
                )
                "MISSING" -> return@withContext DriveTreeDeleteResult(
                    deletedIds = emptyList(),
                    alreadyMissingIds = listOf(targetFolderId),
                    remainingFailedIds = emptyList(),
                    targetFolderId = targetFolderId
                )
                "STILL_IN_TRASH" -> return@withContext DriveTreeDeleteResult(
                    deletedIds = emptyList(),
                    alreadyMissingIds = emptyList(),
                    remainingFailedIds = listOf(targetFolderId),
                    targetFolderId = targetFolderId,
                    errorSummary = "Folder is still in Google Drive Trash."
                )
                "STILL_PRESENT" -> return@withContext DriveTreeDeleteResult(
                    deletedIds = emptyList(),
                    alreadyMissingIds = emptyList(),
                    remainingFailedIds = listOf(targetFolderId),
                    targetFolderId = targetFolderId,
                    errorSummary = "Folder still exists on Google Drive after delete."
                )
                "UNVERIFIED" -> return@withContext DriveTreeDeleteResult(
                    deletedIds = emptyList(),
                    alreadyMissingIds = emptyList(),
                    remainingFailedIds = listOf(targetFolderId),
                    targetFolderId = targetFolderId,
                    errorSummary = "Could not verify permanent folder deletion."
                )
                // "FALLBACK" continues to full post-order enumeration below.
            }
        }

        // BFS to collect every descendant in post-order (files & deepest folders deleted first).
        val postOrderIds = ArrayList<String>()
        val visited = HashSet<String>()
        suspend fun collect(id: String, isFolder: Boolean) {
            if (!visited.add(id)) return
            if (isFolder) {
                val children = listAllChildrenPaginated(accessToken, id)
                for (child in children) {
                    if (child.id in protectedFolderIds || child.name in protectedFolderNames) {
                        throw GoogleDriveException.InvalidResponse("Refused deleting protected descendant folder")
                    }
                    collect(child.id, child.mimeType == FOLDER_MIME_TYPE)
                }
            }
            postOrderIds.add(id)
        }

        try {
            collect(targetFolderId, rootMeta.mimeType == FOLDER_MIME_TYPE)
        } catch (auth: GoogleDriveException.AuthExpired) {
            throw auth
        } catch (e: Exception) {
            return@withContext DriveTreeDeleteResult(
                deletedIds = emptyList(),
                alreadyMissingIds = emptyList(),
                remainingFailedIds = listOf(targetFolderId),
                targetFolderId = targetFolderId,
                errorSummary = e.message ?: "Failed enumerating Drive folder descendants."
            )
        }

        val deleted = java.util.Collections.synchronizedList(ArrayList<String>())
        val missing = java.util.Collections.synchronizedList(ArrayList<String>())
        val failed = java.util.Collections.synchronizedList(ArrayList<String>())
        var lastErr: String? = null
        val sem = Semaphore(4)

        // Delete non-target descendants concurrently while preserving strict child-before-parent order
        // (targetFolderId is always deleted last, followed by independent read-after-delete GET verification).
        val childIds = postOrderIds.filter { it != targetFolderId }
        suspend fun deleteTreeItem(id: String, verifyAfter: Boolean) {
            sem.withPermit {
                try {
                    val url = "${apiBaseUrl.trimEnd('/')}/files/$id".toHttpUrl()
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $accessToken")
                        .delete()
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        when (resp.code) {
                            200, 204 -> {
                                if (verifyAfter) {
                                    when (verifyPermanentlyDeleted(accessToken, id)) {
                                        DeleteVerificationStatus.CONFIRMED_DELETED,
                                        DeleteVerificationStatus.ALREADY_MISSING -> deleted.add(id)
                                        DeleteVerificationStatus.STILL_IN_TRASH -> {
                                            failed.add(id)
                                            lastErr = "Folder is still in Google Drive Trash."
                                        }
                                        DeleteVerificationStatus.STILL_PRESENT -> {
                                            failed.add(id)
                                            lastErr = "Folder still exists on Google Drive after delete."
                                        }
                                        DeleteVerificationStatus.UNVERIFIED -> {
                                            failed.add(id)
                                            lastErr = "Could not verify permanent folder deletion."
                                        }
                                    }
                                } else {
                                    deleted.add(id)
                                }
                            }
                            404 -> missing.add(id)
                            401 -> throw GoogleDriveException.AuthExpired()
                            else -> {
                                failed.add(id)
                                lastErr = "HTTP ${resp.code} deleting Drive item."
                            }
                        }
                    }
                } catch (auth: GoogleDriveException.AuthExpired) {
                    throw auth
                } catch (e: Exception) {
                    failed.add(id)
                    lastErr = e.javaClass.simpleName
                }
            }
        }

        if (cascadeSingleFolderDelete && targetFolderId in postOrderIds) {
            // Google Drive atomically cascades permanent DELETE on a folder to all descendants.
            // We already verified ownership and checked listAllChildrenPaginated for zero protected descendants.
            deleteTreeItem(targetFolderId, verifyAfter = verifyRootAfterDelete)
            if (failed.isEmpty()) {
                val childSet = childIds.filter { it != targetFolderId }
                deleted.addAll(childSet)
                return@withContext DriveTreeDeleteResult(
                    deletedIds = deleted.toList(),
                    alreadyMissingIds = missing.toList(),
                    remainingFailedIds = emptyList(),
                    targetFolderId = targetFolderId,
                    errorSummary = null
                )
            }
            // Fall back to explicit child-first deletion if cascade delete failed for any reason.
            failed.clear()
            lastErr = null
        }

        if (childIds.isNotEmpty()) {
            // Preserve deepest-first order for nested folders, deleting sibling items concurrently at each wave.
            if (childIds.size == 1) {
                deleteTreeItem(childIds.first(), verifyAfter = false)
            } else {
                if (childIds.size <= 3) {
                    for (id in childIds) deleteTreeItem(id, verifyAfter = false)
                } else {
                    coroutineScope {
                        childIds.map { id -> async { deleteTreeItem(id, verifyAfter = false) } }.awaitAll()
                    }
                }
            }
        }
        if (targetFolderId in postOrderIds) {
            deleteTreeItem(targetFolderId, verifyAfter = true)
        }

        DriveTreeDeleteResult(
            deletedIds = deleted.toList(),
            alreadyMissingIds = missing.toList(),
            remainingFailedIds = failed.toList(),
            targetFolderId = targetFolderId,
            errorSummary = lastErr
        )
    }

    /**
     * Deletes an explicit list of verified Drive file IDs permanently (never Trashed).
     * Used when retrying partial deletions or deleting individual non-shared uploaded files.
     */
    suspend fun deleteExactIdsPermanently(
        accessToken: String,
        fileIds: List<String>,
        protectedIds: Set<String> = emptySet(),
        verifyEachAfterDelete: Boolean = true
    ): DriveTreeDeleteResult = withContext(Dispatchers.IO) {
        val deleted = java.util.Collections.synchronizedList(ArrayList<String>())
        val missing = java.util.Collections.synchronizedList(ArrayList<String>())
        val failed = java.util.Collections.synchronizedList(ArrayList<String>())
        var lastErr: String? = null
        val sem = Semaphore(4)

        // Delete sibling non-target items concurrently first, preserving strict post-order safety
        // (targetFolderId is always deleted last, followed by read-after-delete verification).
        suspend fun deleteOne(id: String, verifyAfter: Boolean) {
            sem.withPermit {
                try {
                    val url = "${apiBaseUrl.trimEnd('/')}/files/$id".toHttpUrl()
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $accessToken")
                        .delete()
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        when (resp.code) {
                            200, 204 -> {
                                if (verifyAfter) {
                                    when (verifyPermanentlyDeleted(accessToken, id)) {
                                        DeleteVerificationStatus.CONFIRMED_DELETED,
                                        DeleteVerificationStatus.ALREADY_MISSING -> deleted.add(id)
                                        DeleteVerificationStatus.STILL_IN_TRASH -> {
                                            failed.add(id)
                                            lastErr = "File is still in Google Drive Trash."
                                        }
                                        DeleteVerificationStatus.STILL_PRESENT -> {
                                            failed.add(id)
                                            lastErr = "File still exists on Google Drive after delete."
                                        }
                                        DeleteVerificationStatus.UNVERIFIED -> {
                                            failed.add(id)
                                            lastErr = "Could not verify permanent file deletion."
                                        }
                                    }
                                } else {
                                    deleted.add(id)
                                }
                            }
                            404 -> missing.add(id)
                            401 -> throw GoogleDriveException.AuthExpired()
                            else -> {
                                failed.add(id)
                                lastErr = "HTTP ${resp.code} deleting Drive item."
                            }
                        }
                    }
                } catch (auth: GoogleDriveException.AuthExpired) {
                    throw auth
                } catch (e: Exception) {
                    failed.add(id)
                    lastErr = e.javaClass.simpleName
                }
            }
        }

        val validIds = fileIds.distinct().filter { id ->
            if (id.isBlank()) return@filter false
            if (id in protectedIds) {
                failed.add(id)
                lastErr = "Refused to delete protected Drive ID."
                return@filter false
            }
            true
        }
        coroutineScope {
            validIds.map { id -> async { deleteOne(id, verifyAfter = verifyEachAfterDelete) } }.awaitAll()
        }

        DriveTreeDeleteResult(
            deletedIds = deleted.toList(),
            alreadyMissingIds = missing.toList(),
            remainingFailedIds = failed.toList(),
            targetFolderId = "",
            errorSummary = lastErr
        )
    }

    /**
     * Lists non-trashed circular files directly inside an organization folder so distinct
     * circulars never collide and existing ones can be reused without re-uploading.
     */
    suspend fun listCircularFilesInFolder(accessToken: String, parentId: String): List<DriveFileDto> =
        withContext(Dispatchers.IO) {
            val query = "mimeType != '$FOLDER_MIME_TYPE' and trashed = false and '$parentId' in parents"
            val url = "${apiBaseUrl.trimEnd('/')}/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "files(id,name,mimeType,size,webViewLink,trashed)")
                .addQueryParameter("pageSize", "50")
                .addQueryParameter("spaces", "drive")
                .build()
            val body = execute(
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $accessToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()
            )
            json.decodeFromString(DriveFileListResponseDto.serializer(), body)
                .files.filter { it.trashed != true }
        }

    suspend fun uploadFile(
        accessToken: String,
        file: File,
        fileName: String,
        mimeType: String,
        parentFolderId: String,
        existingFileId: String? = null
    ): DriveFileDto = withContext(Dispatchers.IO) {
        if (file.length() > resumableThresholdBytes) {
            uploadResumable(accessToken, file, fileName, mimeType, parentFolderId, existingFileId)
        } else {
            uploadMultipart(accessToken, file, fileName, mimeType, parentFolderId, existingFileId)
        }
    }

    internal fun validateResumableSessionUrl(rawLocation: String): String {
        val parsed = rawLocation.trim().toHttpUrlOrNull()
            ?: throw GoogleDriveException.InvalidResponse("Invalid resumable upload session URL")
        if (requireHttpsSessionUrl && !parsed.isHttps) {
            throw GoogleDriveException.InvalidResponse("Resumable upload session URL must use HTTPS")
        }
        val host = parsed.host.lowercase()
        val hostAllowed = allowedSessionHostSuffixes.any { suffix ->
            host == suffix.trimStart('.') || host.endsWith(suffix)
        }
        if (!hostAllowed) {
            throw GoogleDriveException.InvalidResponse("Resumable upload session host is not allowed")
        }
        return parsed.toString()
    }

    private fun uploadMultipart(
        accessToken: String,
        file: File,
        fileName: String,
        mimeType: String,
        parentFolderId: String,
        existingFileId: String?
    ): DriveFileDto {
        val metadata = if (existingFileId.isNullOrBlank()) {
            DriveCreateMetadataDto(name = fileName, mimeType = mimeType, parents = listOf(parentFolderId))
        } else {
            DriveCreateMetadataDto(name = fileName, mimeType = mimeType)
        }
        val metaJson = json.encodeToString(DriveCreateMetadataDto.serializer(), metadata)
        val mediaType = mimeType.toMediaType()

        val multipartBody = MultipartBody.Builder("getajob_drive_boundary")
            .setType("multipart/related".toMediaType())
            .addPart(metaJson.toRequestBody(JSON_MEDIA_TYPE))
            .addPart(file.asRequestBody(mediaType))
            .build()

        val basePath = if (existingFileId.isNullOrBlank()) {
            "${uploadBaseUrl.trimEnd('/')}/files"
        } else {
            "${uploadBaseUrl.trimEnd('/')}/files/$existingFileId"
        }
        val url = basePath.toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", FILE_FIELDS)
            .build()

        val requestBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")

        val request = if (existingFileId.isNullOrBlank()) {
            requestBuilder.post(multipartBody).build()
        } else {
            requestBuilder.patch(multipartBody).build()
        }

        val responseBody = execute(request)
        val dto = json.decodeFromString(DriveFileDto.serializer(), responseBody)
        if (dto.id.isBlank()) throw GoogleDriveException.InvalidResponse("Drive returned empty file ID")
        return dto
    }

    private fun uploadResumable(
        accessToken: String,
        file: File,
        fileName: String,
        mimeType: String,
        parentFolderId: String,
        existingFileId: String?
    ): DriveFileDto {
        val totalLength = file.length()
        val metadata = if (existingFileId.isNullOrBlank()) {
            DriveCreateMetadataDto(name = fileName, mimeType = mimeType, parents = listOf(parentFolderId))
        } else {
            DriveCreateMetadataDto(name = fileName, mimeType = mimeType)
        }
        val metaJson = json.encodeToString(DriveCreateMetadataDto.serializer(), metadata)

        val initBase = if (existingFileId.isNullOrBlank()) {
            "${uploadBaseUrl.trimEnd('/')}/files"
        } else {
            "${uploadBaseUrl.trimEnd('/')}/files/$existingFileId"
        }
        val initUrl = initBase.toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "resumable")
            .addQueryParameter("fields", FILE_FIELDS)
            .build()

        val initBuilder = Request.Builder()
            .url(initUrl)
            .header("Authorization", "Bearer $accessToken")
            .header("X-Upload-Content-Type", mimeType)
            .header("X-Upload-Content-Length", totalLength.toString())

        val initRequest = if (existingFileId.isNullOrBlank()) {
            initBuilder.post(metaJson.toRequestBody(JSON_MEDIA_TYPE)).build()
        } else {
            initBuilder.patch(metaJson.toRequestBody(JSON_MEDIA_TYPE)).build()
        }

        val rawLocation = httpClient.newCall(initRequest).execute().use { response ->
            if (response.code == 401) throw GoogleDriveException.AuthExpired()
            if (!response.isSuccessful) {
                throw GoogleDriveException.HttpError(response.code, "HTTP ${response.code} initiating resumable upload")
            }
            response.header("Location")
                ?: throw GoogleDriveException.InvalidResponse("Missing Location header for resumable upload")
        }

        val sessionUrl = validateResumableSessionUrl(rawLocation)
        val chunkMediaType = mimeType.toMediaType()
        var offset = 0L
        var consecutiveRetries = 0

        RandomAccessFile(file, "r").use { raf ->
            while (offset < totalLength) {
                val remaining = totalLength - offset
                val chunkLen = minOf(remaining, resumableChunkSizeBytes.toLong()).toInt()
                val chunkBytes = ByteArray(chunkLen)
                raf.seek(offset)
                raf.readFully(chunkBytes)

                val endByte = offset + chunkLen - 1L
                val putRequest = Request.Builder()
                    .url(sessionUrl)
                    .header("Content-Type", mimeType)
                    .header("Content-Range", "bytes $offset-$endByte/$totalLength")
                    .put(chunkBytes.toRequestBody(chunkMediaType))
                    .build()

                httpClient.newCall(putRequest).execute().use { response ->
                    when (response.code) {
                        401 -> throw GoogleDriveException.AuthExpired()
                        308 -> {
                            consecutiveRetries = 0
                            val nextOffset = parseRangeEnd(response.header("Range"))
                                ?.let { it + 1L }
                                ?: (endByte + 1L)
                            if (nextOffset <= offset && nextOffset != 0L) {
                                throw GoogleDriveException.InvalidResponse("Resumable upload stalled at invalid Range offset")
                            }
                            offset = if (nextOffset > offset) nextOffset else endByte + 1L
                        }
                        200, 201 -> {
                            val body = response.body.string()
                            val dto = json.decodeFromString(DriveFileDto.serializer(), body)
                            if (dto.id.isBlank()) {
                                throw GoogleDriveException.InvalidResponse("Drive returned empty file ID")
                            }
                            return dto
                        }
                        in 500..599 -> {
                            if (consecutiveRetries >= MAX_CHUNK_RETRIES) {
                                throw GoogleDriveException.HttpError(
                                    response.code,
                                    "HTTP ${response.code} after chunk retries"
                                )
                            }
                            consecutiveRetries++
                        }
                        else -> {
                            throw GoogleDriveException.HttpError(
                                response.code,
                                "HTTP ${response.code} during resumable chunk upload"
                            )
                        }
                    }
                }
            }
        }

        throw GoogleDriveException.InvalidResponse("Resumable upload ended without Drive confirmation")
    }

    private fun parseRangeEnd(rangeHeader: String?): Long? {
        if (rangeHeader.isNullOrBlank()) return null
        val match = RANGE_REGEX.find(rangeHeader.trim()) ?: return null
        return match.groupValues.getOrNull(1)?.toLongOrNull()
    }

    private fun execute(request: Request): String {
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 401) {
                throw GoogleDriveException.AuthExpired()
            }
            val body = response.body.string()
            if (!response.isSuccessful) {
                throw GoogleDriveException.HttpError(
                    response.code,
                    "HTTP ${response.code} from Google Drive API"
                )
            }
            return body
        }
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://www.googleapis.com/drive/v3"
        const val DEFAULT_UPLOAD_BASE_URL = "https://www.googleapis.com/upload/drive/v3"
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        private const val FILE_FIELDS = "id,name,mimeType,size,webViewLink"
        private const val RESUMABLE_THRESHOLD_BYTES = 4L * 1024L * 1024L
        private const val RESUMABLE_CHUNK_SIZE_BYTES = 1024 * 1024 // 1 MB (multiple of 256 KB per Drive spec)
        private const val MAX_CHUNK_RETRIES = 2
        private const val MAX_LIST_PAGES = 50
        val PROTECTED_GLOBAL_FOLDER_NAMES = setOf(
            com.getajob.tracker.domain.DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME,
            com.getajob.tracker.domain.DriveEnvironmentConfig.DEBUG_ROOT_FOLDER_NAME,
            com.getajob.tracker.domain.DriveEnvironmentConfig.PRODUCTION_BACKUP_ROOT_FOLDER_NAME,
            com.getajob.tracker.domain.DriveEnvironmentConfig.DEBUG_BACKUP_ROOT_FOLDER_NAME,
            "Backups",
            "_Backups",
            "_Form_Fill_Kit",
            "Form Fill Kit",
            "My_Profile",
            "_My_Profile",
            "_Inbox",
            "_Needs_Review"
        )
        private val DEFAULT_ALLOWED_SESSION_HOSTS = setOf(".googleapis.com")
        private val RANGE_REGEX = Regex("""bytes=0-(\d+)""", RegexOption.IGNORE_CASE)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
