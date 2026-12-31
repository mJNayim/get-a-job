package com.getajob.tracker.data.remote

import android.content.Context
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.CredentialDocumentLookup
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.ui.util.HtmlToPdfRenderer
import com.getajob.tracker.worker.DriveUploadWorker
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.Instant
import java.time.ZoneId

/**
 * Unified outcome returned by [PortalDocumentDownloadService] so Documents and Job Detail
 * share one consistent download, PDF rendering, Drive-enqueue, cleanup, and error contract.
 */
sealed class PortalDocumentOutcome {
    data class Saved(
        val docId: Long,
        val localPath: String,
        val sizeBytes: Long,
        val queuedForDrive: Boolean,
        val replacedExisting: Boolean,
        val message: String
    ) : PortalDocumentOutcome()

    data class OpenBrowser(
        val url: String,
        val message: String
    ) : PortalDocumentOutcome()

    data class Failed(
        val message: String
    ) : PortalDocumentOutcome()
}

/**
 * Single authoritative orchestrator for authenticated Teletalk portal document downloads
 * (`APPLICANT_COPY` and `ADMIT_CARD`). Eliminates duplicated credential lookup, 3-stage HTTP/HTML
 * rendering, Room persistence, temp-file cleanup, and 12-branch error handling across ViewModels.
 */
class PortalDocumentDownloadService(
    private val jobRepository: JobRepository,
    private val applicantCopyClient: TeletalkApplicantCopyClient,
    private val pendingUploadCache: PendingUploadCache,
    private val pdfRenderer: suspend (
        context: Context,
        baseUrl: String,
        htmlContent: String,
        sessionCookies: List<String>,
        destFile: File
    ) -> Boolean = { ctx, url, html, cookies, dest ->
        HtmlToPdfRenderer.renderToPdf(
            context = ctx,
            baseUrl = url,
            htmlContent = html,
            sessionCookies = cookies,
            destFile = dest
        )
    },
    private val enqueueUpload: (context: Context, docId: Long) -> Unit = { ctx, docId ->
        DriveUploadWorker.enqueueJobDocument(ctx, docId)
    }
) {

    suspend fun downloadAndPersist(
        context: Context,
        post: JobPostEntity,
        stage: DocumentStage,
        driveConnected: Boolean,
        skipIfUploaded: Boolean = false,
        existingDocOverride: DriveDocumentEntity? = null
    ): PortalDocumentOutcome {
        require(stage == DocumentStage.APPLICANT_COPY || stage == DocumentStage.ADMIT_CARD) {
            "Unsupported portal download stage: $stage"
        }
        val label = if (stage == DocumentStage.ADMIT_CARD) "Admit Card" else "Applicant Copy"

        val cred = when (val lookup = jobRepository.getCredentialDocumentForPost(post.postPrimaryId)) {
            is CredentialDocumentLookup.Found -> lookup
            CredentialDocumentLookup.Missing -> {
                return PortalDocumentOutcome.Failed(
                    "User ID and Password document missing — paste SMS or add it first to download $label."
                )
            }
            is CredentialDocumentLookup.Ambiguous -> {
                return PortalDocumentOutcome.Failed(lookup.reason)
            }
        }

        val existingDoc = existingDocOverride
            ?: jobRepository.getDriveDocumentByPostAndStage(post.postPrimaryId, stage)

        if (skipIfUploaded && existingDoc != null && existingDoc.uploadState == UploadState.UPLOADED) {
            return PortalDocumentOutcome.Failed("$label already saved (${existingDoc.fileName}).")
        }

        val portalUrl = applicantCopyClient.resolvePortalUrlForJob(
            credentialSubdomain = cred.teletalkSubdomain,
            postApplicationUrl = post.applicationUrl
        ) ?: return PortalDocumentOutcome.Failed(
            "No valid Teletalk application portal found for ${post.postTitle}."
        )

        val previousLocalPath = existingDoc?.localTempPath
        val candidateFile = pendingUploadCache.newTempFile()
        val orgHint = post.shortName ?: post.orgName
        val preferredYearMonth = extractDhakaYearMonth(post.publishedAt ?: post.deadlineAt)

        return try {
            val res = if (stage == DocumentStage.ADMIT_CARD) {
                applicantCopyClient.downloadAdmitCard(
                    applicationUrl = portalUrl,
                    userId = cred.userId,
                    password = cred.password,
                    destFile = candidateFile,
                    preferredOrgHint = orgHint,
                    preferredYearMonth = preferredYearMonth
                )
            } else {
                applicantCopyClient.downloadApplicantCopy(
                    applicationUrl = portalUrl,
                    userId = cred.userId,
                    password = cred.password,
                    destFile = candidateFile,
                    preferredOrgHint = orgHint,
                    preferredYearMonth = preferredYearMonth
                )
            }

            handleDownloadResult(
                context = context,
                postPrimaryId = post.postPrimaryId,
                stage = stage,
                label = label,
                result = res,
                candidateFile = candidateFile,
                existingDoc = existingDoc,
                previousLocalPath = previousLocalPath,
                portalUrl = portalUrl,
                driveConnected = driveConnected
            )
        } catch (ce: CancellationException) {
            pendingUploadCache.deleteFile(candidateFile.absolutePath)
            throw ce
        } catch (e: Exception) {
            pendingUploadCache.deleteFile(candidateFile.absolutePath)
            PortalDocumentOutcome.Failed("Could not download $label (${e.javaClass.simpleName}).")
        }
    }

    private suspend fun handleDownloadResult(
        context: Context,
        postPrimaryId: String,
        stage: DocumentStage,
        label: String,
        result: ApplicantCopyDownloadState,
        candidateFile: File,
        existingDoc: DriveDocumentEntity?,
        previousLocalPath: String?,
        portalUrl: String,
        driveConnected: Boolean
    ): PortalDocumentOutcome {
        return when (result) {
            is ApplicantCopyDownloadState.Downloaded -> {
                persistAndCleanup(
                    context = context,
                    postPrimaryId = postPrimaryId,
                    stage = stage,
                    label = label,
                    file = result.file,
                    sizeBytes = result.sizeBytes,
                    existingDoc = existingDoc,
                    previousLocalPath = previousLocalPath,
                    driveConnected = driveConnected
                )
            }
            is ApplicantCopyDownloadState.ViewerHtmlReady -> {
                val rendered = pdfRenderer(
                    context,
                    result.viewerUrl,
                    result.htmlContent,
                    result.sessionCookies,
                    candidateFile
                )
                if (!rendered || !candidateFile.exists() || candidateFile.length() < MIN_RENDERED_PDF_BYTES) {
                    pendingUploadCache.deleteFile(candidateFile.absolutePath)
                    PortalDocumentOutcome.OpenBrowser(
                        url = portalUrl,
                        message = "Could not generate PDF locally. Opening portal in browser."
                    )
                } else {
                    persistAndCleanup(
                        context = context,
                        postPrimaryId = postPrimaryId,
                        stage = stage,
                        label = label,
                        file = candidateFile,
                        sizeBytes = candidateFile.length(),
                        existingDoc = existingDoc,
                        previousLocalPath = previousLocalPath,
                        driveConnected = driveConnected
                    )
                }
            }
            is ApplicantCopyDownloadState.UserActionRequired -> {
                pendingUploadCache.deleteFile(candidateFile.absolutePath)
                PortalDocumentOutcome.OpenBrowser(
                    url = result.browserUrl,
                    message = result.reason
                )
            }
            is ApplicantCopyDownloadState.UnsupportedPortal -> {
                pendingUploadCache.deleteFile(candidateFile.absolutePath)
                val browserUrl = result.browserUrl
                if (!browserUrl.isNullOrBlank()) {
                    PortalDocumentOutcome.OpenBrowser(url = browserUrl, message = result.message)
                } else {
                    PortalDocumentOutcome.Failed(result.message)
                }
            }
            ApplicantCopyDownloadState.CredentialsMissing,
            is ApplicantCopyDownloadState.AmbiguousCredentials,
            is ApplicantCopyDownloadState.LoginFailed,
            is ApplicantCopyDownloadState.NotAvailable,
            is ApplicantCopyDownloadState.PortalUnavailable,
            is ApplicantCopyDownloadState.NetworkError,
            is ApplicantCopyDownloadState.UnexpectedResponse,
            is ApplicantCopyDownloadState.Failed -> {
                pendingUploadCache.deleteFile(candidateFile.absolutePath)
                PortalDocumentOutcome.Failed(formatFailureMessage(result, label))
            }
        }
    }

    private suspend fun persistAndCleanup(
        context: Context,
        postPrimaryId: String,
        stage: DocumentStage,
        label: String,
        file: File,
        sizeBytes: Long,
        existingDoc: DriveDocumentEntity?,
        previousLocalPath: String?,
        driveConnected: Boolean
    ): PortalDocumentOutcome.Saved {
        val fileName = DriveFilenameSequencer.buildDocumentFileName(stage, "pdf")
        val docId = jobRepository.upsertDriveDocument(
            DriveDocumentEntity(
                id = existingDoc?.id ?: 0L,
                postPrimaryId = postPrimaryId,
                stage = stage,
                sequenceNumber = stage.sequencePrefix,
                fileName = fileName,
                mimeType = "application/pdf",
                sizeBytes = sizeBytes,
                driveFileId = existingDoc?.driveFileId,
                webViewLink = existingDoc?.webViewLink,
                uploadState = if (driveConnected) UploadState.QUEUED else UploadState.FAILED,
                localTempPath = file.absolutePath,
                uploadedAt = existingDoc?.uploadedAt
            )
        )
        // Delete previous local file strictly AFTER Room update succeeded!
        if (!previousLocalPath.isNullOrBlank() && previousLocalPath != file.absolutePath) {
            pendingUploadCache.deleteFile(previousLocalPath)
        }
        val replaced = existingDoc != null
        val msg = if (driveConnected) {
            enqueueUpload(context, docId)
            if (replaced) "$label replaced & queued for Google Drive." else "$label downloaded & queued for Google Drive."
        } else {
            if (replaced) "$label replaced locally." else "$label downloaded locally."
        }
        return PortalDocumentOutcome.Saved(
            docId = docId,
            localPath = file.absolutePath,
            sizeBytes = sizeBytes,
            queuedForDrive = driveConnected,
            replacedExisting = replaced,
            message = msg
        )
    }

    companion object {
        private const val MIN_RENDERED_PDF_BYTES = 512L
        private val DHAKA_ZONE: ZoneId = ZoneId.of("Asia/Dhaka")

        fun extractDhakaYearMonth(epochMillis: Long?): Int? {
            if (epochMillis == null || epochMillis <= 0L) return null
            val zdt = Instant.ofEpochMilli(epochMillis).atZone(DHAKA_ZONE)
            return zdt.year * 100 + zdt.monthValue
        }

        fun formatFailureMessage(state: ApplicantCopyDownloadState, label: String): String = when (state) {
            ApplicantCopyDownloadState.CredentialsMissing -> "Save User ID and Password first to download $label."
            is ApplicantCopyDownloadState.AmbiguousCredentials -> state.message
            is ApplicantCopyDownloadState.LoginFailed -> state.message
            is ApplicantCopyDownloadState.UserActionRequired -> state.reason
            is ApplicantCopyDownloadState.UnsupportedPortal -> state.message
            is ApplicantCopyDownloadState.NotAvailable -> state.message
            is ApplicantCopyDownloadState.PortalUnavailable -> state.message
            is ApplicantCopyDownloadState.NetworkError -> state.message
            is ApplicantCopyDownloadState.UnexpectedResponse -> state.message
            is ApplicantCopyDownloadState.Failed -> state.message
            is ApplicantCopyDownloadState.Downloaded,
            is ApplicantCopyDownloadState.ViewerHtmlReady -> ""
        }
    }
}
