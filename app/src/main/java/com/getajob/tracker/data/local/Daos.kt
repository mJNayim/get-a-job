package com.getajob.tracker.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.DocumentStage
import kotlinx.coroutines.flow.Flow

@Dao
interface JobPostDao {

    @Query(
        "SELECT * FROM job_posts WHERE isDismissed = 0 " +
            "AND postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') " +
            "ORDER BY CASE WHEN publishedAt IS NULL THEN 1 ELSE 0 END, " +
            "publishedAt DESC, firstSeenAt DESC, postPrimaryId DESC"
    )
    fun observeActiveFeedPosts(): Flow<List<JobPostEntity>>

    @Query("SELECT * FROM job_posts WHERE postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED')")
    fun observeAllStoredPosts(): Flow<List<JobPostEntity>>

    @Query(
        "SELECT * FROM job_posts WHERE status != 'DISCOVERED' " +
            "AND postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') " +
            "ORDER BY CASE status WHEN 'SAVED' THEN 0 " +
            "WHEN 'FEE_PENDING' THEN 1 WHEN 'APPLIED' THEN 1 " +
            "WHEN 'ADMIT_CARD' THEN 2 WHEN 'WRITTEN' THEN 3 " +
            "WHEN 'VIVA' THEN 4 WHEN 'RESULT' THEN 5 ELSE 6 END, " +
            "CASE WHEN deadlineAt IS NULL THEN 1 ELSE 0 END, deadlineAt ASC"
    )
    fun observePipelinePosts(): Flow<List<JobPostEntity>>

    @Query("SELECT * FROM job_posts WHERE postPrimaryId = :id LIMIT 1")
    fun observeById(id: String): Flow<JobPostEntity?>

    @Query("SELECT * FROM job_posts WHERE postPrimaryId = :id LIMIT 1")
    suspend fun getById(id: String): JobPostEntity?

    @Query("SELECT * FROM job_posts")
    suspend fun getAllSnapshot(): List<JobPostEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(posts: List<JobPostEntity>)

    @Query(
        "UPDATE job_posts SET " +
            "orgName = :orgName, shortName = :shortName, postTitle = :postTitle, " +
            "postTitleBn = :postTitleBn, rawVacancyText = :rawVacancyText, " +
            "parsedVacancy = :parsedVacancy, applicationUrl = :applicationUrl, " +
            "publishedAt = :publishedAt, deadlineAt = :deadlineAt " +
            "WHERE postPrimaryId = :postPrimaryId"
    )
    suspend fun refreshRemoteFields(
        postPrimaryId: String,
        orgName: String,
        shortName: String?,
        postTitle: String,
        postTitleBn: String?,
        rawVacancyText: String,
        parsedVacancy: Int?,
        applicationUrl: String?,
        publishedAt: Long?,
        deadlineAt: Long?
    )

    @Query(
        "UPDATE job_posts SET " +
            "circularId = :circularId, circularPdfUrl = :circularPdfUrl, " +
            "admitCardUrl = :admitCardUrl, noticeUrl = :noticeUrl, resultUrl = :resultUrl, " +
            "applicationUrl = COALESCE(:applicationUrl, applicationUrl), " +
            "deadlineAt = COALESCE(:deadlineAt, deadlineAt) " +
            "WHERE postPrimaryId = :postPrimaryId"
    )
    suspend fun updateEnrichedDetails(
        postPrimaryId: String,
        circularId: String?,
        circularPdfUrl: String?,
        admitCardUrl: String?,
        noticeUrl: String?,
        resultUrl: String?,
        applicationUrl: String?,
        deadlineAt: Long?
    )

    @Query(
        "UPDATE job_posts SET status = :status, " +
            "formSubmittedAt = :formSubmittedAt, feeDeadlineAt = :feeDeadlineAt " +
            "WHERE postPrimaryId = :postPrimaryId"
    )
    suspend fun updateStatusAndFeeWindow(
        postPrimaryId: String,
        status: ApplicationStatus,
        formSubmittedAt: Long?,
        feeDeadlineAt: Long?
    )

    @Query("UPDATE job_posts SET examDateAt = :examDateAt WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateExamDate(postPrimaryId: String, examDateAt: Long?)

    @Query("UPDATE job_posts SET status = :status WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateStatus(postPrimaryId: String, status: ApplicationStatus)

    @Query("UPDATE job_posts SET isDismissed = :dismissed WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateDismissed(postPrimaryId: String, dismissed: Boolean)

    @Query("UPDATE job_posts SET isDismissed = 0 WHERE isDismissed != 0")
    suspend fun clearAllDismissed(): Int

    @Query("SELECT COUNT(*) FROM job_posts")
    suspend fun count(): Int

    @Query("UPDATE job_posts SET driveFolderId = :driveFolderId WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateDriveFolderId(postPrimaryId: String, driveFolderId: String?)

    @Query("SELECT COUNT(*) FROM job_posts WHERE driveFolderId = :driveFolderId")
    suspend fun countPostsUsingDriveFolder(driveFolderId: String): Int

    @Query("UPDATE job_posts SET seenAt = :seenAt WHERE postPrimaryId = :postPrimaryId AND seenAt IS NULL")
    suspend fun markSeen(postPrimaryId: String, seenAt: Long)

    @Query("UPDATE job_posts SET seenAt = :seenAt WHERE seenAt IS NULL AND isDismissed = 0")
    suspend fun markAllSeen(seenAt: Long)

    @Query("UPDATE job_posts SET notes = :notes WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateNotes(postPrimaryId: String, notes: String?)

    @Query("UPDATE job_posts SET rollNumber = :rollNumber, examVenue = :examVenue WHERE postPrimaryId = :postPrimaryId")
    suspend fun updateExamDetails(postPrimaryId: String, rollNumber: String?, examVenue: String?)

    @Query(
        "UPDATE job_posts SET " +
            "examDateAt = COALESCE(:examDateAt, examDateAt), " +
            "rollNumber = COALESCE(:rollNumber, rollNumber), " +
            "examVenue = COALESCE(:examVenue, examVenue), " +
            "reportingTimeText = COALESCE(:reportingTimeText, reportingTimeText), " +
            "examInstructions = COALESCE(:examInstructions, examInstructions) " +
            "WHERE postPrimaryId = :postPrimaryId"
    )
    suspend fun updateAdmitCardDetails(
        postPrimaryId: String,
        examDateAt: Long?,
        rollNumber: String?,
        examVenue: String?,
        reportingTimeText: String?,
        examInstructions: String?
    )

    @Query(
        "UPDATE job_posts SET educationReqJson = :educationReqJson, " +
            "openingAt = COALESCE(:openingAt, openingAt) " +
            "WHERE postPrimaryId = :postPrimaryId"
    )
    suspend fun updateEducationRequirement(
        postPrimaryId: String,
        educationReqJson: String?,
        openingAt: Long?
    )

    @Query("UPDATE job_posts SET discoveredDateDhaka = :dateKey WHERE postPrimaryId = :postPrimaryId AND discoveredDateDhaka IS NULL")
    suspend fun setDiscoveredDateIfMissing(postPrimaryId: String, dateKey: String)

    @Query("DELETE FROM job_posts WHERE postPrimaryId = :postPrimaryId")
    suspend fun deleteById(postPrimaryId: String)

    @Query("DELETE FROM job_posts")
    suspend fun deleteAll()
}

@Dao
interface JobCredentialDao {

    @Query(
        "SELECT * FROM job_credentials WHERE postPrimaryId = :postPrimaryId " +
            "AND postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') LIMIT 1"
    )
    fun observeByPostId(postPrimaryId: String): Flow<JobCredentialEntity?>

    @Query("SELECT * FROM job_credentials WHERE postPrimaryId = :postPrimaryId LIMIT 1")
    suspend fun getByPostId(postPrimaryId: String): JobCredentialEntity?

    @Query("SELECT * FROM job_credentials")
    suspend fun getAllSnapshot(): List<JobCredentialEntity>

    @Query("SELECT * FROM job_credentials WHERE postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<JobCredentialEntity>>

    @Query("SELECT postPrimaryId FROM job_credentials WHERE postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED')")
    fun observeAllSavedPostIds(): Flow<List<String>>

    @Upsert
    suspend fun upsert(credential: JobCredentialEntity)

    @Query("DELETE FROM job_credentials WHERE postPrimaryId = :postPrimaryId")
    suspend fun deleteByPostId(postPrimaryId: String)

    @Query("DELETE FROM job_credentials")
    suspend fun deleteAll()
}

@Dao
interface DriveDocumentDao {

    @Query("SELECT * FROM drive_documents WHERE postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') ORDER BY uploadedAt DESC, id DESC")
    fun observeAllDocuments(): Flow<List<DriveDocumentEntity>>

    @Query("SELECT * FROM drive_documents ORDER BY uploadedAt DESC, id DESC")
    suspend fun getAllSnapshot(): List<DriveDocumentEntity>

    @Query(
        "SELECT * FROM drive_documents WHERE postPrimaryId = :postPrimaryId " +
            "AND postPrimaryId NOT IN (SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED') " +
            "ORDER BY sequenceNumber ASC, id ASC"
    )
    fun observeByPostId(postPrimaryId: String): Flow<List<DriveDocumentEntity>>

    @Query("SELECT * FROM drive_documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DriveDocumentEntity?

    @Query("SELECT * FROM drive_documents WHERE postPrimaryId = :postPrimaryId AND stage = :stage LIMIT 1")
    suspend fun getByPostAndStage(postPrimaryId: String, stage: DocumentStage): DriveDocumentEntity?

    @Query("SELECT fileName FROM drive_documents WHERE postPrimaryId = :postPrimaryId AND stage = 'OTHER'")
    suspend fun getOtherFileNames(postPrimaryId: String): List<String>

    @Query("SELECT localTempPath FROM drive_documents WHERE uploadState IN ('QUEUED', 'UPLOADING') AND localTempPath IS NOT NULL")
    suspend fun getActiveTempPaths(): List<String>

    @Query("SELECT * FROM drive_documents WHERE postPrimaryId = :postPrimaryId AND stage = :stage AND sizeBytes = :sizeBytes LIMIT 1")
    suspend fun findPotentialDuplicate(postPrimaryId: String, stage: DocumentStage, sizeBytes: Long): DriveDocumentEntity?

    @Upsert
    suspend fun upsert(document: DriveDocumentEntity): Long

    @Query("DELETE FROM drive_documents WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM drive_documents WHERE postPrimaryId = :postPrimaryId")
    suspend fun deleteByPostId(postPrimaryId: String)

    @Query("SELECT * FROM drive_documents WHERE stage = 'CIRCULAR' AND driveFileId IS NOT NULL")
    suspend fun getAllUploadedCirculars(): List<DriveDocumentEntity>

    @Query("SELECT COUNT(*) FROM drive_documents WHERE driveFileId = :driveFileId")
    suspend fun countReferencesToDriveFile(driveFileId: String): Int

    @Query("SELECT COUNT(*) FROM drive_documents WHERE postPrimaryId = :postPrimaryId")
    suspend fun countByPostId(postPrimaryId: String): Int

    @Query("DELETE FROM drive_documents")
    suspend fun deleteAll()
}

@Dao
interface InboxDocumentDao {

    @Query("SELECT * FROM inbox_documents ORDER BY createdAt DESC, id DESC")
    fun observeAll(): Flow<List<InboxDocumentEntity>>

    @Query("SELECT * FROM inbox_documents ORDER BY createdAt DESC, id DESC")
    suspend fun getAllSnapshot(): List<InboxDocumentEntity>

    @Query("SELECT * FROM inbox_documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): InboxDocumentEntity?

    @Query("SELECT localTempPath FROM inbox_documents WHERE uploadState IN ('QUEUED', 'UPLOADING') AND localTempPath IS NOT NULL")
    suspend fun getActiveTempPaths(): List<String>

    @Upsert
    suspend fun upsert(document: InboxDocumentEntity): Long

    @Query("DELETE FROM inbox_documents WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM inbox_documents")
    suspend fun deleteAll()
}

@Dao
interface ScanLogDao {

    @Query("SELECT * FROM scan_logs ORDER BY ranAt DESC LIMIT 1")
    fun observeLatest(): Flow<ScanLogEntity?>

    @Query("SELECT * FROM scan_logs ORDER BY ranAt DESC LIMIT 30")
    fun observeRecent(): Flow<List<ScanLogEntity>>

    @Insert
    suspend fun insert(log: ScanLogEntity): Long
}

@Dao
interface DailyDigestDao {

    @Query("SELECT * FROM daily_digest WHERE dateKey = :dateKey LIMIT 1")
    fun observeByDate(dateKey: String): Flow<DailyDigestEntity?>

    @Query("SELECT * FROM daily_digest WHERE dateKey = :dateKey LIMIT 1")
    suspend fun getByDate(dateKey: String): DailyDigestEntity?

    @Query("SELECT * FROM daily_digest")
    suspend fun getAllSnapshot(): List<DailyDigestEntity>

    @Upsert
    suspend fun upsert(digest: DailyDigestEntity)

    @Query("DELETE FROM daily_digest")
    suspend fun deleteAll()
}

@Dao
interface PendingDeletionDao {

    @Query("SELECT * FROM pending_deletions WHERE status != 'COMPLETED' ORDER BY requestedAt DESC")
    fun observeActivePending(): Flow<List<PendingDeletionEntity>>

    @Query("SELECT * FROM pending_deletions WHERE status != 'COMPLETED' ORDER BY requestedAt DESC")
    suspend fun getActivePendingSnapshot(): List<PendingDeletionEntity>

    @Query("SELECT * FROM pending_deletions")
    suspend fun getAllSnapshot(): List<PendingDeletionEntity>

    @Query("SELECT postPrimaryId FROM pending_deletions WHERE status != 'COMPLETED'")
    suspend fun getActivePendingIds(): List<String>

    @Query("SELECT postPrimaryId FROM pending_deletions")
    suspend fun getAllTombstoneIds(): List<String>

    @Query("SELECT * FROM pending_deletions WHERE postPrimaryId = :postPrimaryId LIMIT 1")
    suspend fun getByPostId(postPrimaryId: String): PendingDeletionEntity?

    @Upsert
    suspend fun upsert(entity: PendingDeletionEntity)

    @Query("DELETE FROM pending_deletions")
    suspend fun deleteAll()
}
