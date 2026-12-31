package com.getajob.tracker.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.UploadState

@Entity(
    tableName = "job_posts",
    indices = [
        Index(value = ["status"]),
        Index(value = ["deadlineAt"]),
        Index(value = ["parsedVacancy"])
    ]
)
data class JobPostEntity(
    @PrimaryKey
    val postPrimaryId: String,
    val circularId: String? = null,
    val orgName: String,
    val shortName: String? = null,
    val postTitle: String,
    val postTitleBn: String? = null,
    val rawVacancyText: String,
    val parsedVacancy: Int? = null,
    val applicationUrl: String? = null,
    val circularPdfUrl: String? = null,
    val admitCardUrl: String? = null,
    val noticeUrl: String? = null,
    val resultUrl: String? = null,
    val publishedAt: Long? = null,
    val deadlineAt: Long? = null,
    val firstSeenAt: Long,
    val status: ApplicationStatus = ApplicationStatus.DISCOVERED,
    val formSubmittedAt: Long? = null,
    val feeDeadlineAt: Long? = null,
    val examDateAt: Long? = null,
    val driveFolderId: String? = null,
    val isDismissed: Boolean = false,
    val seenAt: Long? = null,
    val rollNumber: String? = null,
    val examVenue: String? = null,
    val notes: String? = null,
    // Pass D additive fields (v4 -> v5)
    val educationReqJson: String? = null,
    val reportingTimeText: String? = null,
    val examInstructions: String? = null,
    val openingAt: Long? = null,
    val discoveredDateDhaka: String? = null
)

@Entity(
    tableName = "job_credentials",
    foreignKeys = [
        ForeignKey(
            entity = JobPostEntity::class,
            parentColumns = ["postPrimaryId"],
            childColumns = ["postPrimaryId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class JobCredentialEntity(
    @PrimaryKey
    val postPrimaryId: String,
    val teletalkSubdomain: String? = null,
    val userId: String,
    val password: String,
    val paymentRef: String? = null,
    val updatedAt: Long
)

@Entity(
    tableName = "drive_documents",
    foreignKeys = [
        ForeignKey(
            entity = JobPostEntity::class,
            parentColumns = ["postPrimaryId"],
            childColumns = ["postPrimaryId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["postPrimaryId"])]
)
data class DriveDocumentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val postPrimaryId: String,
    val stage: DocumentStage,
    val sequenceNumber: Int,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val driveFileId: String? = null,
    val webViewLink: String? = null,
    val uploadState: UploadState = UploadState.QUEUED,
    val localTempPath: String? = null,
    val uploadedAt: Long? = null,
    val sourceUri: String? = null
)

@Entity(tableName = "inbox_documents")
data class InboxDocumentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val stage: DocumentStage = DocumentStage.OTHER,
    val driveFileId: String? = null,
    val webViewLink: String? = null,
    val uploadState: UploadState = UploadState.QUEUED,
    val localTempPath: String? = null,
    val sourceUri: String? = null,
    val detectedOrg: String? = null,
    val detectedPost: String? = null,
    val extractedSummary: String? = null,
    val uploadedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    // Pass D persistent processing fields (v4 -> v5)
    val processingState: String = "NEEDS_REVIEW",
    val extractedJson: String? = null,
    val confidence: Float = 0f
)

@Entity(tableName = "scan_logs")
data class ScanLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val ranAt: Long,
    val totalPostsFetched: Int,
    val qualifyingNewPosts: Int,
    val status: String,
    val errorMessage: String? = null,
    // Pass D daily accounting fields (v4 -> v5)
    val newPostsCount: Int = 0,
    val digestDateDhaka: String? = null
)

@Entity(tableName = "daily_digest")
data class DailyDigestEntity(
    @PrimaryKey
    val dateKey: String,
    val newPostIdsJson: String,
    val lastNotifiedHash: String? = null,
    val lastScanStatus: String,
    val updatedAt: Long
)

/**
 * Durable cloud-deletion queue + permanent tombstone preventing offline/partial cloud deletions
 * or stale backup restores from resurrecting a deleted recruitment (Room v5 -> v6).
 */
@Entity(tableName = "pending_deletions")
data class PendingDeletionEntity(
    @PrimaryKey
    val postPrimaryId: String,
    val orgName: String,
    val postTitle: String,
    val driveFolderId: String? = null,
    val driveRootFolderId: String? = null,
    val remainingDriveFileIdsJson: String = "[]",
    val status: String = STATUS_PENDING,
    val lastError: String? = null,
    val retryCount: Int = 0,
    val requestedAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_PARTIAL = "PARTIAL"
        const val STATUS_RESTORED_REVIEW = "RESTORED_REVIEW"
        const val STATUS_COMPLETED = "COMPLETED"

        fun isAutoExecutablePending(status: String): Boolean =
            status == STATUS_PENDING || status == STATUS_PARTIAL
    }
}
