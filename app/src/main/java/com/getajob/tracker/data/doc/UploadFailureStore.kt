package com.getajob.tracker.data.doc

import com.getajob.tracker.data.remote.GoogleDriveException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

enum class UploadFailureCategory {
    DRIVE_DISCONNECTED,
    AUTH_EXPIRED,
    NETWORK,
    PERMISSION_DENIED,
    QUOTA_EXCEEDED,
    FILE_MISSING,
    PERMANENT;

    val isAuthOrDisconnected: Boolean
        get() = this == DRIVE_DISCONNECTED || this == AUTH_EXPIRED

    val isRetryableWhenConnected: Boolean
        get() = this == DRIVE_DISCONNECTED ||
            this == AUTH_EXPIRED ||
            this == NETWORK ||
            this == QUOTA_EXCEEDED
}

@Serializable
data class UploadFailureInfo(
    val category: UploadFailureCategory,
    val message: String,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Pure-JVM classifier distinguishing disconnected/auth failures from network, permission,
 * quota, missing-file, and permanent upload errors.
 * Never logs or stores OAuth tokens, Drive file IDs, passwords, or SMS text.
 */
object UploadErrorClassifier {

    const val MSG_DRIVE_DISCONNECTED = "Google Drive is disconnected. Connect your Google account to upload."
    const val MSG_AUTH_EXPIRED = "Google Drive authorization expired. Reconnect your Google account to upload."
    const val MSG_NETWORK = "Network error while uploading. Check your internet connection and retry."
    const val MSG_PERMISSION = "Google Drive denied permission to upload this file."
    const val MSG_QUOTA = "Google Drive storage or rate limit reached. Try again later."
    const val MSG_FILE_MISSING = "Local file is no longer available. Re-import the document to upload."
    const val MSG_PERMANENT = "Upload failed. Check the file and try again."

    fun forDisconnected(needsReconnect: Boolean): UploadFailureInfo =
        if (needsReconnect) {
            UploadFailureInfo(UploadFailureCategory.AUTH_EXPIRED, MSG_AUTH_EXPIRED)
        } else {
            UploadFailureInfo(UploadFailureCategory.DRIVE_DISCONNECTED, MSG_DRIVE_DISCONNECTED)
        }

    fun forMissingFile(): UploadFailureInfo =
        UploadFailureInfo(UploadFailureCategory.FILE_MISSING, MSG_FILE_MISSING)

    fun classify(error: Throwable): UploadFailureInfo = when (error) {
        is GoogleDriveException.AuthExpired ->
            UploadFailureInfo(UploadFailureCategory.AUTH_EXPIRED, MSG_AUTH_EXPIRED)
        is GoogleDriveException.HttpError -> when (error.code) {
            401 -> UploadFailureInfo(UploadFailureCategory.AUTH_EXPIRED, MSG_AUTH_EXPIRED)
            403 -> {
                val msg = error.message.orEmpty()
                if (msg.contains("quota", ignoreCase = true) ||
                    msg.contains("rateLimit", ignoreCase = true) ||
                    msg.contains("storageQuotaExceeded", ignoreCase = true)
                ) {
                    UploadFailureInfo(UploadFailureCategory.QUOTA_EXCEEDED, MSG_QUOTA)
                } else {
                    UploadFailureInfo(UploadFailureCategory.PERMISSION_DENIED, MSG_PERMISSION)
                }
            }
            429 -> UploadFailureInfo(UploadFailureCategory.QUOTA_EXCEEDED, MSG_QUOTA)
            in 500..599 -> UploadFailureInfo(UploadFailureCategory.NETWORK, MSG_NETWORK)
            400, 404, 413, 415 -> UploadFailureInfo(UploadFailureCategory.PERMANENT, MSG_PERMANENT)
            else -> UploadFailureInfo(UploadFailureCategory.PERMANENT, MSG_PERMANENT)
        }
        is SocketTimeoutException,
        is UnknownHostException,
        is ConnectException,
        is IOException -> UploadFailureInfo(UploadFailureCategory.NETWORK, MSG_NETWORK)
        else -> UploadFailureInfo(UploadFailureCategory.PERMANENT, MSG_PERMANENT)
    }

    /**
     * Determines whether an upload failure should display the disconnected-account state.
     * Never returns true for unrelated failures (network, permission, quota, missing file, permanent).
     */
    fun shouldShowReconnectAction(
        failure: UploadFailureInfo?,
        driveConnected: Boolean
    ): Boolean = when {
        failure != null -> failure.category.isAuthOrDisconnected
        else -> !driveConnected
    }
}

/**
 * Lightweight persistent failure-reason sidecar (`upload_failures.json`) avoiding any Room
 * schema migration while surviving process death and app restarts.
 * Stores strictly non-sensitive error categories and short generic messages keyed by doc ID.
 */
class UploadFailureStore(
    private val file: File
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val _failures = MutableStateFlow<Map<String, UploadFailureInfo>>(readFromDisk())
    val failuresFlow: StateFlow<Map<String, UploadFailureInfo>> = _failures.asStateFlow()

    fun snapshot(): Map<String, UploadFailureInfo> = _failures.value

    fun get(key: String): UploadFailureInfo? = _failures.value[key]

    fun record(key: String, info: UploadFailureInfo) {
        synchronized(lock) {
            val next = LinkedHashMap(_failures.value)
            next[key] = info
            writeToDisk(next)
            _failures.value = next
        }
    }

    fun clear(key: String) {
        synchronized(lock) {
            if (key !in _failures.value) return
            val next = LinkedHashMap(_failures.value)
            next.remove(key)
            writeToDisk(next)
            _failures.value = next
        }
    }

    fun eligibleReconnectKeys(prefix: String): List<Long> =
        _failures.value.entries
            .filter { (key, info) ->
                key.startsWith(prefix) && info.category.isAuthOrDisconnected
            }
            .mapNotNull { (key, _) -> key.removePrefix(prefix).toLongOrNull() }

    private fun readFromDisk(): Map<String, UploadFailureInfo> = runCatching {
        if (!file.exists()) return emptyMap()
        val raw = file.readText(Charsets.UTF_8)
        if (raw.isBlank()) return emptyMap()
        json.decodeFromString<Map<String, UploadFailureInfo>>(raw)
    }.getOrDefault(emptyMap())

    private fun writeToDisk(map: Map<String, UploadFailureInfo>) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(map), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.encodeToString(map), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val JOB_PREFIX = "job_"
        const val INBOX_PREFIX = "inbox_"
        const val FILE_NAME = "upload_failures.json"

        fun jobKey(docId: Long): String = "$JOB_PREFIX$docId"
        fun inboxKey(inboxId: Long): String = "$INBOX_PREFIX$inboxId"
    }
}
