package com.getajob.tracker.data.remote

import android.content.Context
import com.getajob.tracker.data.doc.UploadErrorClassifier
import com.getajob.tracker.data.doc.UploadFailureStore
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.prefs.ScanSettings
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.worker.DriveUploadWorker
import java.io.File

sealed class DocumentSaveOutcome {
    data class Queued(
        val docId: Long,
        val fileName: String,
        val stage: DocumentStage,
        val replacedExisting: Boolean
    ) : DocumentSaveOutcome()

    data class SavedLocallyOffline(
        val docId: Long,
        val fileName: String,
        val stage: DocumentStage,
        val reason: String
    ) : DocumentSaveOutcome()

    data class ReusedOrgCircular(
        val docId: Long,
        val fileName: String,
        val driveFileId: String
    ) : DocumentSaveOutcome()

    data class SkippedDuplicate(
        val existingFileName: String
    ) : DocumentSaveOutcome()

    data class Rejected(
        val reason: String
    ) : DocumentSaveOutcome()
}

/**
 * Single shared persistence & Google Drive upload orchestration path for ALL document import
 * entry points (`DocumentsViewModel` Smart Import, `JobDetailViewModel` SAF upload, and
 * `JobDetailViewModel.archiveCircularPdfToDrive`).
 *
 * Guarantees:
 * - One canonical `driveReady` check (`driveConnected && !driveNeedsReconnect`).
 * - Refuses saving onto missing or active pending-deletion recruitments.
 * - Reuses existing org-level uploaded Circulars to avoid duplicate uploads across sibling posts.
 * - Never marks a document `UPLOADED` before Drive confirms upload.
 * - Uses one unified `DriveUploadWorker.enqueueJobDocument(...)` path everywhere.
 */
class DocumentUploadService(
    private val jobRepository: JobRepository,
    private val enqueueUpload: (context: Context, docId: Long) -> Unit = { ctx, docId ->
        DriveUploadWorker.enqueueJobDocument(ctx, docId, allowMobileData = false)
    },
    private val enqueueUploadWithPolicy: ((context: Context, docId: Long, allowMobileData: Boolean) -> Unit)? = null,
    private val uploadFailureStore: UploadFailureStore? = null,
    private val deleteTempFile: (String?) -> Boolean = { path ->
        if (path.isNullOrBlank()) false else File(path).delete()
    }
) {
    suspend fun saveAndQueueDocument(
        context: Context,
        postPrimaryId: String,
        stage: DocumentStage,
        stagedFile: File,
        displayName: String?,
        mimeType: String,
        sizeBytes: Long,
        sourceUri: String? = null,
        settings: ScanSettings,
        forceReplace: Boolean = false
    ): DocumentSaveOutcome {
        val activeStage = stage.activeNormalized()
        val post = jobRepository.getVisibleJobById(postPrimaryId)
            ?: run {
                deleteTempFile(stagedFile.absolutePath)
                return DocumentSaveOutcome.Rejected("Recruitment not found or pending deletion.")
            }

        val driveReady = isDriveReady(settings)

        // Prevent duplicate uploads for identical OTHER documents already uploaded.
        if (activeStage == DocumentStage.OTHER && !forceReplace) {
            val dup = jobRepository.findPotentialDuplicate(postPrimaryId, activeStage, sizeBytes)
            if (dup != null && dup.uploadState == UploadState.UPLOADED) {
                deleteTempFile(stagedFile.absolutePath)
                return DocumentSaveOutcome.SkippedDuplicate(dup.fileName)
            }
        }

        // Reuse an already-uploaded org-level Circular ONLY when identity genuinely matches.
        if (activeStage == DocumentStage.CIRCULAR && !forceReplace) {
            val reusable = jobRepository.findReusableOrgCircular(post)
            val reusableId = reusable?.driveFileId?.takeIf { it.isNotBlank() }
            if (reusable != null && reusableId != null && reusable.uploadState == UploadState.UPLOADED) {
                val ownExisting = jobRepository.getDriveDocumentByPostAndStage(postPrimaryId, DocumentStage.CIRCULAR)
                val docId = jobRepository.upsertDriveDocument(
                    DriveDocumentEntity(
                        id = ownExisting?.id ?: 0L,
                        postPrimaryId = postPrimaryId,
                        stage = DocumentStage.CIRCULAR,
                        sequenceNumber = DocumentStage.CIRCULAR.sequencePrefix,
                        fileName = reusable.fileName,
                        mimeType = reusable.mimeType,
                        sizeBytes = reusable.sizeBytes,
                        driveFileId = reusableId,
                        webViewLink = reusable.webViewLink,
                        uploadState = UploadState.UPLOADED,
                        localTempPath = null,
                        uploadedAt = reusable.uploadedAt,
                        sourceUri = sourceUri ?: ownExisting?.sourceUri
                    )
                )
                deleteTempFile(stagedFile.absolutePath)
                return DocumentSaveOutcome.ReusedOrgCircular(
                    docId = docId,
                    fileName = reusable.fileName,
                    driveFileId = reusableId
                )
            }
        }

        val ext = DriveFilenameSequencer.resolveExtension(displayName, mimeType)
        val existingDoc = if (activeStage != DocumentStage.OTHER) {
            jobRepository.getDriveDocumentByPostAndStage(postPrimaryId, activeStage)
        } else null
        val otherNames = if (activeStage == DocumentStage.OTHER) {
            jobRepository.getOtherDriveFileNames(postPrimaryId)
        } else emptyList()

        // Skip redundant re-queue ONLY when exact same stage + size is already UPLOADED with a non-empty Drive ID
        // (never skip FAILED or incomplete uploads without a Drive ID!).
        if (!forceReplace &&
            activeStage == DocumentStage.CIRCULAR &&
            existingDoc != null &&
            existingDoc.sizeBytes == sizeBytes &&
            existingDoc.uploadState == UploadState.UPLOADED &&
            !existingDoc.driveFileId.isNullOrBlank()
        ) {
            deleteTempFile(stagedFile.absolutePath)
            return DocumentSaveOutcome.SkippedDuplicate(existingDoc.fileName)
        }

        val fileName = DriveFilenameSequencer.buildDocumentFileName(activeStage, ext, otherNames)
        val seq = if (activeStage == DocumentStage.OTHER) {
            DriveFilenameSequencer.nextOtherSequenceNumber(otherNames)
        } else activeStage.sequencePrefix

        val previousTemp = existingDoc?.localTempPath
        val docId = jobRepository.upsertDriveDocument(
            DriveDocumentEntity(
                id = existingDoc?.id ?: 0L,
                postPrimaryId = postPrimaryId,
                stage = activeStage,
                sequenceNumber = seq,
                fileName = fileName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                driveFileId = existingDoc?.driveFileId,
                webViewLink = existingDoc?.webViewLink,
                uploadState = if (driveReady) UploadState.QUEUED else UploadState.FAILED,
                localTempPath = stagedFile.absolutePath,
                uploadedAt = existingDoc?.uploadedAt,
                sourceUri = sourceUri ?: existingDoc?.sourceUri
            )
        )

        if (!previousTemp.isNullOrBlank() && previousTemp != stagedFile.absolutePath) {
            deleteTempFile(previousTemp)
        }

        return if (driveReady) {
            uploadFailureStore?.clear(UploadFailureStore.jobKey(docId))
            if (enqueueUploadWithPolicy != null) {
                enqueueUploadWithPolicy(context, docId, settings.allowUploadsOverMobileData)
            } else {
                enqueueUpload(context, docId)
            }
            DocumentSaveOutcome.Queued(
                docId = docId,
                fileName = fileName,
                stage = activeStage,
                replacedExisting = existingDoc != null
            )
        } else {
            val failureInfo = UploadErrorClassifier.forDisconnected(needsReconnect = settings.driveNeedsReconnect)
            uploadFailureStore?.record(UploadFailureStore.jobKey(docId), failureInfo)
            val reason = if (settings.driveNeedsReconnect) {
                "Reconnect Google Drive to upload"
            } else {
                "Connect Google Drive to upload"
            }
            DocumentSaveOutcome.SavedLocallyOffline(
                docId = docId,
                fileName = fileName,
                stage = activeStage,
                reason = reason
            )
        }
    }

    companion object {
        fun isDriveReady(settings: ScanSettings): Boolean =
            settings.driveConnected && !settings.driveNeedsReconnect
    }
}
