package com.getajob.tracker.data.remote

import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.MatchTier
import com.getajob.tracker.domain.SmsAutoMatchPolicy
import com.getajob.tracker.domain.SmsPasswordParser
import com.getajob.tracker.worker.RecruitmentDeletionExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive synthetic regression suite for automatic SMS recruitment recovery.
 * ZERO real SMS text, applicant names, User IDs, passwords, or private Drive IDs are used.
 */
class SmsRecruitmentRecoveryTest {

    private val ccffdOrg = "Office of the Chief Conservator of Forests(CCFFD)"
    private val dcChandpurOrg = "DC Office Chandpur ( DCCHANDPUR )"

    private val ccffdSms =
        "Congrats! SYNTHETIC APPLICANT, payment completed for Office Assistant cum Computer Typist of CCFFD through . " +
            "User: SYN_REC1 and Pass: SynPass#901. For more jobs, visit http://alljobs.teletalk.com.bd"

    private fun incoming(
        id: String,
        orgName: String = ccffdOrg,
        shortName: String = "CCFFD",
        title: String = "Office Assistant cum Computer Typist",
        vacancy: Int = 94
    ) = IncomingJobPost(
        postPrimaryId = id,
        circularId = null,
        orgName = orgName,
        shortName = shortName,
        postTitle = title,
        postTitleBn = null,
        rawVacancyText = "$vacancy",
        parsedVacancy = vacancy,
        applicationUrl = "https://${shortName.lowercase()}.teletalk.com.bd/",
        circularPdfUrl = null,
        publishedAt = 1_798_084_800_000L,
        deadlineAt = 1_799_924_400_000L
    )

    private class FakeRecoveryStore(
        val posts: LinkedHashMap<String, JobPostEntity> = LinkedHashMap(),
        val pendingDeletions: LinkedHashMap<String, PendingDeletionEntity> = LinkedHashMap(),
        val credentials: LinkedHashMap<String, JobCredentialEntity> = LinkedHashMap(),
        val docIdsByPost: LinkedHashMap<String, List<String>> = LinkedHashMap(),
        private val searchHandler: suspend (String) -> List<IncomingJobPost>
    ) : SmsRecruitmentRecoveryService.Ops {
        val searchQueries = mutableListOf<String>()
        val searchCallCount = AtomicInteger(0)

        override suspend fun searchPublishedJobs(keyword: String): List<IncomingJobPost> {
            searchCallCount.incrementAndGet()
            searchQueries.add(keyword)
            return searchHandler(keyword)
        }

        override suspend fun persistRecoveredPublicPosts(
            candidates: List<IncomingJobPost>
        ): JobRepository.RecoveryPersistResult {
            val inserted = mutableListOf<String>()
            val existing = mutableListOf<String>()
            val blocked = mutableListOf<String>()

            for (post in candidates.distinctBy { it.postPrimaryId }) {
                val idLong = post.postPrimaryId.toLongOrNull()
                if (idLong == null || idLong <= 0L || post.orgName.isBlank() || post.postTitle.isBlank()) {
                    continue
                }
                val pending = pendingDeletions[post.postPrimaryId]
                if (pending != null && pending.status != PendingDeletionEntity.STATUS_COMPLETED) {
                    blocked.add(post.postPrimaryId)
                    continue
                }
                if (post.postPrimaryId in posts) {
                    existing.add(post.postPrimaryId)
                    continue
                }
                posts[post.postPrimaryId] = JobPostEntity(
                    postPrimaryId = post.postPrimaryId,
                    orgName = post.orgName,
                    shortName = post.shortName,
                    postTitle = post.postTitle,
                    postTitleBn = post.postTitleBn,
                    rawVacancyText = post.rawVacancyText,
                    parsedVacancy = post.parsedVacancy,
                    applicationUrl = post.applicationUrl,
                    publishedAt = post.publishedAt,
                    deadlineAt = post.deadlineAt,
                    firstSeenAt = 2_000_000L,
                    status = ApplicationStatus.DISCOVERED,
                    driveFolderId = null,
                    rollNumber = null,
                    examVenue = null,
                    notes = null,
                    isDismissed = false
                )
                inserted.add(post.postPrimaryId)
            }
            return JobRepository.RecoveryPersistResult(inserted, existing, blocked)
        }
    }

    @Test
    fun localExactMatch_neverCallsNetwork_andMissingCcffd_autoRecoversCleanly() = runTest {
        // 1. Present locally -> zero network calls.
        val parsed = SmsPasswordParser.parse(ccffdSms)!!
        val storePresent = FakeRecoveryStore(
            searchHandler = { error("Network must not be called when exact match exists locally") }
        )
        storePresent.posts["15872"] = JobPostEntity(
            postPrimaryId = "15872",
            orgName = ccffdOrg,
            shortName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            rawVacancyText = "94",
            parsedVacancy = 94,
            firstSeenAt = 1000L
        )
        val localMatches = SmsPasswordParser.matchApplications(parsed, ccffdSms, storePresent.posts.values.toList(), emptyMap())
        assertTrue(localMatches.first().isExactMatch)
        assertEquals(0, storePresent.searchCallCount.get())

        // 2. Missing locally (only conflicting DCCHANDPUR remains), exists in Alljobs -> auto-recovers clean public row.
        val storeMissing = FakeRecoveryStore(
            searchHandler = {
                listOf(
                    incoming("15702", dcChandpurOrg, "DCCHANDPUR", "Office Assistant Cum Computer Typist", 12),
                    incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94),
                    incoming("15873", ccffdOrg, "CCFFD", "Office Support Staff", 220)
                )
            }
        )
        storeMissing.posts["15702"] = JobPostEntity(
            postPrimaryId = "15702",
            orgName = dcChandpurOrg,
            shortName = "DCCHANDPUR",
            postTitle = "Office Assistant Cum Computer Typist",
            rawVacancyText = "12",
            parsedVacancy = 12,
            firstSeenAt = 1000L
        )
        // Old completed tombstone exists; deleted creds/docs must stay absent.
        storeMissing.pendingDeletions["15872"] = PendingDeletionEntity(
            postPrimaryId = "15872",
            orgName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            driveFolderId = null,
            remainingDriveFileIdsJson = "[]",
            status = PendingDeletionEntity.STATUS_COMPLETED
        )

        val svc = SmsRecruitmentRecoveryService(storeMissing)
        val res = svc.recover(parsed, ccffdSms)
        assertTrue(res is SmsRecoveryLookupResult.Recovered)
        assertEquals(listOf("15872"), (res as SmsRecoveryLookupResult.Recovered).recoveredPostIds)
        assertEquals(listOf("CCFFD"), storeMissing.searchQueries)

        // Data integrity: clean DISCOVERED state, NO restored credentials, docs, or Drive folder IDs!
        val restored = storeMissing.posts["15872"]!!
        assertEquals(ApplicationStatus.DISCOVERED, restored.status)
        assertNull(restored.driveFolderId)
        assertNull(storeMissing.credentials["15872"])
        assertNull(storeMissing.docIdsByPost["15872"])
        assertFalse("DCCHANDPUR must never be persisted by recovery", "15702" in res.recoveredPostIds)

        // Re-running matcher after recovery (and simulating restart with same store) gives EXACT match.
        val refreshedMatches = SmsPasswordParser.matchApplications(parsed, ccffdSms, storeMissing.posts.values.toList(), emptyMap())
        assertEquals("15872", refreshedMatches.first().post.postPrimaryId)
        assertTrue(refreshedMatches.first().isExactMatch)
        assertEquals(MatchTier.EXACT_ORG_AND_POST, refreshedMatches.first().matchTier)
        assertEquals("15872", SmsAutoMatchPolicy.resolve(parsed, refreshedMatches).selectedPostId)
        assertTrue(refreshedMatches.first { it.post.postPrimaryId == "15702" }.hasOrgConflict)

        // Repeated identical recovery does NOT create duplicate rows.
        val secondRes = svc.recover(parsed, ccffdSms)
        assertTrue(secondRes is SmsRecoveryLookupResult.Recovered)
        assertTrue((secondRes as SmsRecoveryLookupResult.Recovered).recoveredPostIds.isEmpty())
        assertEquals(listOf("15872"), secondRes.alreadyExistingIds)
        assertEquals(2, storeMissing.posts.size)
    }

    @Test
    fun rejectsDcChandpurOnly_handlesEmptyAlljobs_multipleValidPosts_andActivePendingDeletion() = runTest {
        val parsed = SmsPasswordParser.parse(ccffdSms)!!

        // 3. Alljobs returns empty -> honest NotFound.
        val emptyStore = FakeRecoveryStore(searchHandler = { emptyList() })
        val emptyRes = SmsRecruitmentRecoveryService(emptyStore).recover(parsed, ccffdSms)
        assertTrue(emptyRes is SmsRecoveryLookupResult.NotFound)
        assertTrue(emptyStore.posts.isEmpty())

        // 4. Alljobs returns DCCHANDPUR with identical post title (on both org & fallback searches) -> REJECTED!
        val dccOnlyStore = FakeRecoveryStore(
            searchHandler = { listOf(incoming("15702", dcChandpurOrg, "DCCHANDPUR", "Office Assistant Cum Computer Typist", 12)) }
        )
        val dccRes = SmsRecruitmentRecoveryService(dccOnlyStore).recover(parsed, ccffdSms)
        assertTrue(dccRes is SmsRecoveryLookupResult.NotFound)
        assertTrue("DCCHANDPUR must NEVER be recovered for CCFFD", dccOnlyStore.posts.isEmpty())

        // 5. Multiple valid CCFFD exact-title candidates -> both restored, never auto-guessed arbitrarily.
        val multiStore = FakeRecoveryStore(
            searchHandler = {
                listOf(
                    incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94),
                    incoming("15890", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 20)
                )
            }
        )
        val multiRes = SmsRecruitmentRecoveryService(multiStore).recover(parsed, ccffdSms)
        assertTrue(multiRes is SmsRecoveryLookupResult.Recovered)
        assertEquals(2, multiStore.posts.size)

        // 10. Active PENDING deletion blocks recovery (does not race with Drive cleanup!).
        val activePendingStore = FakeRecoveryStore(
            searchHandler = { listOf(incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94)) }
        )
        activePendingStore.pendingDeletions["15872"] = PendingDeletionEntity(
            postPrimaryId = "15872",
            orgName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            driveFolderId = "old_folder",
            status = PendingDeletionEntity.STATUS_PENDING
        )
        val blockedRes = SmsRecruitmentRecoveryService(activePendingStore).recover(parsed, ccffdSms)
        assertTrue(blockedRes is SmsRecoveryLookupResult.BlockedByPendingDeletion)
        assertTrue(activePendingStore.posts.isEmpty())

        // 11. Old COMPLETED tombstone executed by cleanup worker is a safe NO-OP (cannot delete recovered files!).
        val completedTombstone = PendingDeletionEntity(
            postPrimaryId = "15872",
            orgName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            driveFolderId = "old_folder",
            remainingDriveFileIdsJson = """["old_doc"]""",
            status = PendingDeletionEntity.STATUS_COMPLETED
        )
        var purgeCalled = false
        val workerRes = RecruitmentDeletionExecutor.execute(
            entry = completedTombstone,
            validatedRootId = "root",
            protectedBaseIds = setOf("root"),
            ops = object : RecruitmentDeletionExecutor.Ops {
                override suspend fun checkRootOwnership(targetId: String, expectedRootId: String) =
                    error("Must not check Drive for COMPLETED tombstone")
                override suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>) =
                    error("Must not delete Drive folder for COMPLETED tombstone")
                override suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>) =
                    error("Must not delete Drive files for COMPLETED tombstone")
                override suspend fun countPostsUsingFolder(folderId: String) = 0
                override suspend fun countDocsUsingDriveFile(fileId: String) = 0
                override suspend fun persistPending(entry: PendingDeletionEntity) = Unit
                override suspend fun completeLocalPurge(entry: PendingDeletionEntity) { purgeCalled = true }
            }
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, workerRes.outcome)
        assertFalse(purgeCalled)
    }

    @Test
    fun deduplicatesConcurrentLookups_handlesOfflineTimeoutRateLimit_andRejectsMalformedData() = runTest {
        val parsed = SmsPasswordParser.parse(ccffdSms)!!

        // 13. Concurrent identical recovery requests share a single network lookup.
        val dedupStore = FakeRecoveryStore(
            searchHandler = {
                delay(60L)
                listOf(incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94))
            }
        )
        val dedupSvc = SmsRecruitmentRecoveryService(dedupStore)
        val d1 = async { dedupSvc.recover(parsed, ccffdSms) }
        val d2 = async { dedupSvc.recover(parsed, ccffdSms) }
        val r1 = d1.await()
        val r2 = d2.await()
        assertTrue(r1 is SmsRecoveryLookupResult.Recovered)
        assertTrue(r2 is SmsRecoveryLookupResult.Recovered)
        assertEquals(1, dedupStore.searchCallCount.get())
        assertEquals(1, dedupStore.posts.size)

        // 15. Offline IOException fails gracefully, retry recovers cleanly.
        var failMode = 1
        val retryStore = FakeRecoveryStore(
            searchHandler = {
                when (failMode) {
                    1 -> throw IOException("No internet")
                    2 -> throw SocketTimeoutException("Timeout")
                    3 -> throw AlljobsApiException.HttpError(429, "Rate limited")
                    else -> listOf(incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94))
                }
            }
        )
        val retrySvc = SmsRecruitmentRecoveryService(retryStore)
        val offlineRes = retrySvc.recover(parsed, ccffdSms)
        assertTrue(offlineRes is SmsRecoveryLookupResult.Failed && offlineRes.isNetworkError)
        assertFalse(offlineRes.toString().contains("SYN_REC1"))
        assertFalse(offlineRes.toString().contains("SynPass#901"))

        failMode = 2
        val timeoutRes = retrySvc.recover(parsed, ccffdSms)
        assertTrue(timeoutRes is SmsRecoveryLookupResult.Failed && timeoutRes.isNetworkError)

        failMode = 3
        val rateRes = retrySvc.recover(parsed, ccffdSms)
        assertTrue(rateRes is SmsRecoveryLookupResult.Failed && rateRes.isRateLimited)

        failMode = 4
        val okRes = retrySvc.recover(parsed, ccffdSms)
        assertTrue(okRes is SmsRecoveryLookupResult.Recovered)
        assertEquals(listOf("15872"), (okRes as SmsRecoveryLookupResult.Recovered).recoveredPostIds)

        // 17. Malformed records (non-numeric ID, blank org/title) cannot be persisted.
        val malformedStore = FakeRecoveryStore(
            searchHandler = {
                listOf(
                    incoming("not_a_number", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 10),
                    incoming("-5", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 10),
                    incoming("15901", "", "CCFFD", "Office Assistant cum Computer Typist", 10),
                    incoming("15902", ccffdOrg, "CCFFD", "", 10)
                )
            }
        )
        val malRes = SmsRecruitmentRecoveryService(malformedStore).recover(parsed, ccffdSms)
        assertTrue(malRes is SmsRecoveryLookupResult.NotFound)
        assertTrue(malformedStore.posts.isEmpty())
    }

    @Test
    fun alljobsApiClient_targetedSearchParsesValidJson_andRejectsMalformedPayload() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/api/v1").toString()
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = okhttp3.Headers.headersOf("Content-Type", "application/json"),
                    body = """{"status":"success","statusCode":200,"count":1,"govtJobs":[{"job_primary_id":15872,"job_title":"Office Assistant cum Computer Typist","org_name":"Office of the Chief Conservator of Forests(CCFFD)","short_name":"CCFFD","short_code":"CCFFD","vacancy":"94","application_site_url":"https://ccffd.teletalk.com.bd/"}]}"""
                )
            )
            val client = AlljobsApiClient(httpClient = OkHttpClient(), baseApiUrl = base)
            val items = client.searchPublishedGovtJobs("CCFFD", maxPages = 2)
            assertEquals(1, items.size)
            assertEquals("15872", items.first().postPrimaryId)
            assertEquals("CCFFD", items.first().shortName)

            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = okhttp3.Headers.headersOf("Content-Type", "application/json"),
                    body = """{"not":"valid_schema"}"""
                )
            )
            var threwInvalid = false
            try {
                client.searchPublishedGovtJobs("CCFFD", maxPages = 1)
            } catch (_: AlljobsApiException.InvalidResponse) {
                threwInvalid = true
            }
            assertTrue(threwInvalid)
        } finally {
            server.close()
        }
    }

    @Test
    fun backgroundScan_excludesDeletedTombstones_andViewModelGuardsStaleAsyncResponses() {
        // 19. Ordinary background scan must NOT resurrect deleted tombstoned recruitments.
        val incomingPosts = listOf(
            incoming("15872", ccffdOrg, "CCFFD", "Office Assistant cum Computer Typist", 94),
            incoming("15873", ccffdOrg, "CCFFD", "Office Support Staff", 220)
        )
        val filtered = JobRepository.excludeTombstonedNewPosts(incomingPosts, setOf("15872"))
        assertEquals(listOf("15873"), filtered.map { it.postPrimaryId })

        val repoSrc = File("src/main/java/com/getajob/tracker/data/repository/JobRepository.kt").readText()
        assertTrue(repoSrc.contains("excludeTombstonedNewPosts(evaluation.newPosts, tombstoneIds)"))
        assertTrue(repoSrc.contains("recoverPublicRecruitmentForSms("))
        assertTrue(repoSrc.contains("postDao.insertAllIgnore(toInsert)"))

        // 14. DocumentsViewModel cancels in-flight recovery and checks generation counter against stale results.
        val vmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(vmSrc.contains("smsImportGeneration.incrementAndGet()"))
        assertTrue(vmSrc.contains("activeSmsRecoveryJob?.cancel()"))
        assertTrue(vmSrc.contains("if (smsImportGeneration.get() != gen) return@launch"))
        assertTrue(vmSrc.contains("fun retrySmsRecovery()"))

        val screenSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue(screenSrc.contains("Finding correct post"))
        assertTrue(screenSrc.contains("onRetryRecovery"))
    }
}
