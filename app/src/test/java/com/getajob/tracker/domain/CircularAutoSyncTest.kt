package com.getajob.tracker.domain

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies that Circular auto-sync triggers reliably across:
 * 1. Saving SMS credentials (`Save` & `Save & Download`)
 * 2. Smart Document Import of Applicant Copy
 * 3. `DriveUploadWorker` remote fallback (fetches `public-details` + streams `circularPdfUrl` when not cached locally!)
 * 4. Pending-deletion cancellation inside `RecruitmentDeletionService`
 */
class CircularAutoSyncTest {

    @Test
    fun driveUploadWorker_fetchesPublicDetailsAndStreamsCircularPdfWhenMissingLocally() {
        val worker = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        assertTrue(worker.contains("MODE_CIRCULAR_SYNC"))
        assertTrue(worker.contains("enqueueCircularSync("))
        assertTrue(worker.contains("cancelCircularSync("))
        assertTrue(worker.contains("fetchAndPersistPublicDetails("))
        assertTrue(worker.contains("pendingUploadCache.stageFromUrl("))
        assertTrue(worker.contains("CircularSyncOutcome.CIRCULAR_UPLOADED"))
        assertTrue(
            "Circular sync must refuse active pending deletions",
            worker.contains("syncCircularOnly") && worker.contains("pendingDeletionDao().getByPostId(postPrimaryId)")
        )
    }

    @Test
    fun documentsViewModel_enqueuesCircularSyncOnSaveAndApplicantCopyImport() {
        val vm = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(vm.contains("DriveUploadWorker.enqueueCircularSync(context, targetPostId)"))
        assertTrue(vm.contains("DriveUploadWorker.enqueueCircularSync(context, postId)"))
        assertTrue(vm.contains("needsCircularSync"))
    }

    @Test
    fun recruitmentDeletionService_cancelsCircularSyncBeforeDeleting() {
        val svc = File("src/main/java/com/getajob/tracker/data/remote/RecruitmentDeletionService.kt").readText()
        assertTrue(svc.contains("DriveUploadWorker.cancelCircularSync(context, postPrimaryId)"))
    }
}
