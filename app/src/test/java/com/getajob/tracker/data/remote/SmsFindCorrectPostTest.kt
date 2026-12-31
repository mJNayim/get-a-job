package com.getajob.tracker.data.remote

import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.SmsPasswordParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive 100% synthetic regression test suite for the "Find correct post" action.
 * Covers all 12 required scenarios without any real SMS, clipboard, User ID, password,
 * applicant name, or private Drive ID.
 */
class SmsFindCorrectPostTest {

    private val alphaOrg = "Alpha Development Authority (ALPHA)"
    private val betaOrg = "Beta Forestry Department (BETA)"
    private val gammaOrg = "Gamma Office Cum District (GAMMA)"

    private val alphaTypistSms =
        "Congrats! SYNTHETIC PERSON, payment completed for Office Assistant cum Computer Typist of ALPHA through . " +
            "User: SYN_A101 and Pass: SynPass#101. For more jobs, visit http://alljobs.teletalk.com.bd"

    private fun jobEntity(
        id: String,
        orgName: String = alphaOrg,
        shortName: String = "ALPHA",
        postTitle: String = "Office Assistant cum Computer Typist",
        postTitleBn: String? = null,
        status: ApplicationStatus = ApplicationStatus.DISCOVERED,
        driveFolderId: String? = null
    ) = JobPostEntity(
        postPrimaryId = id,
        orgName = orgName,
        shortName = shortName,
        postTitle = postTitle,
        postTitleBn = postTitleBn,
        rawVacancyText = "15",
        parsedVacancy = 15,
        applicationUrl = "https://${shortName.lowercase()}.teletalk.com.bd/",
        firstSeenAt = 1_000L,
        status = status,
        driveFolderId = driveFolderId
    )

    private fun incoming(
        id: String,
        orgName: String = alphaOrg,
        shortName: String = "ALPHA",
        title: String = "Office Assistant cum Computer Typist"
    ) = IncomingJobPost(
        postPrimaryId = id,
        circularId = null,
        orgName = orgName,
        shortName = shortName,
        postTitle = title,
        postTitleBn = null,
        rawVacancyText = "15",
        parsedVacancy = 15,
        applicationUrl = "https://${shortName.lowercase()}.teletalk.com.bd/",
        circularPdfUrl = null,
        publishedAt = 1_798_084_800_000L,
        deadlineAt = 1_799_924_400_000L
    )

    private class FakeStore(
        val posts: LinkedHashMap<String, JobPostEntity> = LinkedHashMap(),
        val creds: LinkedHashMap<String, JobCredentialEntity> = LinkedHashMap(),
        val pending: LinkedHashMap<String, PendingDeletionEntity> = LinkedHashMap(),
        val knownUserIds: Map<String, String> = emptyMap(),
        val docsByPost: LinkedHashMap<String, List<String>> = LinkedHashMap(),
        private val searchHandler: suspend (String) -> List<IncomingJobPost> = { emptyList() }
    ) : SmsFindCorrectPostCoordinator.Ops, SmsRecruitmentRecoveryService.Ops {
        val searchCalls = AtomicInteger(0)

        override suspend fun getVisibleJobsSnapshot(): List<JobPostEntity> = posts.values.toList()
        override suspend fun getKnownUserIdsByPost(): Map<String, String> = knownUserIds
        override suspend fun getActivePendingDeletionsSnapshot(): List<PendingDeletionEntity> =
            pending.values.filter { it.status != PendingDeletionEntity.STATUS_COMPLETED }
        override suspend fun getVisibleCredentialByPostId(postPrimaryId: String): JobCredentialEntity? =
            creds[postPrimaryId]

        override suspend fun searchPublishedJobs(keyword: String): List<IncomingJobPost> {
            searchCalls.incrementAndGet()
            return searchHandler(keyword)
        }

        override suspend fun persistRecoveredPublicPosts(
            candidates: List<IncomingJobPost>
        ): JobRepository.RecoveryPersistResult {
            val inserted = mutableListOf<String>()
            val existing = mutableListOf<String>()
            val blocked = mutableListOf<String>()
            for (c in candidates.distinctBy { it.postPrimaryId }) {
                val p = pending[c.postPrimaryId]
                if (p != null && p.status != PendingDeletionEntity.STATUS_COMPLETED) {
                    blocked.add(c.postPrimaryId)
                    continue
                }
                if (c.postPrimaryId in posts) {
                    existing.add(c.postPrimaryId)
                    continue
                }
                posts[c.postPrimaryId] = JobPostEntity(
                    postPrimaryId = c.postPrimaryId,
                    orgName = c.orgName,
                    shortName = c.shortName ?: "",
                    postTitle = c.postTitle,
                    postTitleBn = c.postTitleBn,
                    rawVacancyText = c.rawVacancyText,
                    parsedVacancy = c.parsedVacancy,
                    applicationUrl = c.applicationUrl,
                    firstSeenAt = 1_000L,
                    status = ApplicationStatus.DISCOVERED,
                    driveFolderId = null
                )
                inserted.add(c.postPrimaryId)
            }
            return JobRepository.RecoveryPersistResult(inserted, existing, blocked)
        }
    }

    private fun coordinator(store: FakeStore): SmsFindCorrectPostCoordinator =
        SmsFindCorrectPostCoordinator(store, SmsRecruitmentRecoveryService(store))

    // 1. Correct local recruitment found without calling network.
    @Test
    fun findsCorrectLocalRecruitment_withoutNetworkCall() = runTest {
        val store = FakeStore()
        store.posts["101"] = jobEntity("101", betaOrg, "BETA", "Data Entry Operator")
        store.posts["202"] = jobEntity("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms, currentPostId = "101")

        assertTrue(res is FindCorrectPostResult.ExactMatch)
        val match = res as FindCorrectPostResult.ExactMatch
        assertEquals("202", match.candidate.post.postPrimaryId)
        assertFalse(match.recoveredFromAlljobs)
        assertEquals(0, store.searchCalls.get())
    }

    // 2. Exact recruitment missing locally -> recovered from Alljobs cleanly.
    @Test
    fun recoversMissingExactRecruitmentFromAlljobs() = runTest {
        val store = FakeStore(
            searchHandler = {
                listOf(
                    incoming("303", betaOrg, "BETA", "Office Assistant cum Computer Typist"),
                    incoming("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")
                )
            }
        )
        store.posts["303"] = jobEntity("303", betaOrg, "BETA", "Office Assistant cum Computer Typist")

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms, currentPostId = "303")

        assertTrue(res is FindCorrectPostResult.ExactMatch)
        val match = res as FindCorrectPostResult.ExactMatch
        assertEquals("202", match.candidate.post.postPrimaryId)
        assertTrue(match.recoveredFromAlljobs)
        assertEquals(1, store.searchCalls.get())
        assertFalse("Conflicting BETA post must not be recovered", res.allCandidates.any { it.post.postPrimaryId == "303" })
    }

    // 3. Same organization with different post titles -> picks exact post, never sibling post.
    @Test
    fun sameOrgDifferentPosts_returnsExactTitleOnly() = runTest {
        val store = FakeStore()
        store.posts["201"] = jobEntity("201", alphaOrg, "ALPHA", "Office Support Staff")
        store.posts["202"] = jobEntity("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")
        store.posts["203"] = jobEntity("203", alphaOrg, "ALPHA", "Computer Operator")

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms, currentPostId = "201")

        assertTrue(res is FindCorrectPostResult.ExactMatch)
        assertEquals("202", (res as FindCorrectPostResult.ExactMatch).candidate.post.postPrimaryId)
    }

    // 4. Same post title across different organizations -> resolves exact org only.
    @Test
    fun samePostTitleAcrossOrgs_selectsMatchingOrgOnly() = runTest {
        val store = FakeStore()
        store.posts["301"] = jobEntity("301", betaOrg, "BETA", "Office Assistant cum Computer Typist")
        store.posts["302"] = jobEntity("302", gammaOrg, "GAMMA", "Office Assistant cum Computer Typist")
        store.posts["202"] = jobEntity("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms, currentPostId = "301")

        assertTrue(res is FindCorrectPostResult.ExactMatch)
        assertEquals("202", (res as FindCorrectPostResult.ExactMatch).candidate.post.postPrimaryId)
    }

    // 5. Explicit organization conflict -> body-text similarity cannot override mismatch.
    @Test
    fun explicitOrgConflict_bodyTextCannotOverride() = runTest {
        val trickySms =
            "Congrats! SYNTHETIC PERSON, payment completed for Office Assistant cum Computer Typist of ALPHA through . " +
                "Note: department forestry office. User: SYN_X1 and Pass: SynPass#X1."
        val store = FakeStore(
            searchHandler = {
                listOf(incoming("303", betaOrg, "BETA", "Office Assistant cum Computer Typist"))
            }
        )
        store.posts["303"] = jobEntity("303", betaOrg, "BETA", "Office Assistant cum Computer Typist")

        val parsed = SmsPasswordParser.parse(trickySms)!!
        val res = coordinator(store).findCorrectPost(parsed, trickySms, currentPostId = "303")

        assertTrue(res is FindCorrectPostResult.NoValidMatch)
        assertTrue((res as FindCorrectPostResult.NoValidMatch).reason.contains("different organization", ignoreCase = true))
    }

    // 6. Multiple plausible exact matches -> returns MultipleMatches for explicit user selection.
    @Test
    fun multiplePlausibleMatches_returnedForExplicitSelection() = runTest {
        val store = FakeStore()
        store.posts["202"] = jobEntity("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")
        store.posts["209"] = jobEntity("209", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms)

        assertTrue(res is FindCorrectPostResult.MultipleMatches)
        val multi = res as FindCorrectPostResult.MultipleMatches
        assertEquals(setOf("202", "209"), multi.candidates.map { it.post.postPrimaryId }.toSet())
    }

    // 7. No valid match (and offline failure) -> honest result, retains nothing saved.
    @Test
    fun noValidMatch_andOfflineFailure_saveNothing() = runTest {
        val emptyStore = FakeStore(searchHandler = { emptyList() })
        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val notFound = coordinator(emptyStore).findCorrectPost(parsed, alphaTypistSms)
        assertTrue(notFound is FindCorrectPostResult.NoValidMatch)
        assertTrue(emptyStore.posts.isEmpty())
        assertTrue(emptyStore.creds.isEmpty())

        val offlineStore = FakeStore(searchHandler = { throw IOException("No network") })
        val failed = coordinator(offlineStore).findCorrectPost(parsed, alphaTypistSms)
        assertTrue(failed is FindCorrectPostResult.Failed)
        assertTrue((failed as FindCorrectPostResult.Failed).isNetworkError)
    }

    // 8. Duplicate taps / concurrent recovery requests deduplicated.
    @Test
    fun concurrentRecoveryRequests_areDeduplicated() = runTest {
        val store = FakeStore(
            searchHandler = {
                delay(60L)
                listOf(incoming("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist"))
            }
        )
        val coord = coordinator(store)
        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!

        val d1 = async { coord.findCorrectPost(parsed, alphaTypistSms) }
        val d2 = async { coord.findCorrectPost(parsed, alphaTypistSms) }
        val r1 = d1.await()
        val r2 = d2.await()

        assertTrue(r1 is FindCorrectPostResult.ExactMatch)
        assertTrue(r2 is FindCorrectPostResult.ExactMatch)
        assertEquals(1, store.searchCalls.get())
    }

    // 9. Cancellation during recovery propagates cleanly and leaves store untouched.
    @Test
    fun cancellationDuringRecovery_propagatesCleanly() = runTest {
        val store = FakeStore(
            searchHandler = {
                delay(500L)
                listOf(incoming("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist"))
            }
        )
        val coord = coordinator(store)
        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!

        val job = async { coord.findCorrectPost(parsed, alphaTypistSms) }
        delay(20L)
        job.cancel(CancellationException("User dismissed dialog"))
        assertTrue(job.isCancelled)
        assertTrue(store.posts.isEmpty())
    }

    // 10. Existing DIFFERENT credentials are flagged for explicit overwrite confirmation.
    @Test
    fun existingDifferentCredentials_flaggedAsConflict() = runTest {
        val store = FakeStore()
        store.posts["202"] = jobEntity("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist", status = ApplicationStatus.APPLIED)
        store.creds["202"] = JobCredentialEntity(
            postPrimaryId = "202",
            teletalkSubdomain = "alpha.teletalk.com.bd",
            userId = "SYN_OLD9",
            password = "OldPass#999",
            paymentRef = null,
            updatedAt = 1_000L
        )

        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val res = coordinator(store).findCorrectPost(parsed, alphaTypistSms)

        assertTrue(res is FindCorrectPostResult.ExactMatch)
        val match = res as FindCorrectPostResult.ExactMatch
        assertNotNull(match.existingCredential)
        assertTrue(SmsFindCorrectPostCoordinator.hasCredentialConflict(match.existingCredential, parsed))

        // Identical credentials do NOT trigger overwrite conflict warning.
        val sameCred = match.existingCredential!!.copy(userId = "SYN_A101", password = "SynPass#101")
        assertFalse(SmsFindCorrectPostCoordinator.hasCredentialConflict(sameCred, parsed))
    }

    // 11. Recovered public recruitment stays clean (no resurrected private data) and pending cleanup blocks recovery.
    @Test
    fun recoveredPublicRecruitment_hasNoPrivateData_andPendingCleanupBlocks() = runTest {
        val blockedStore = FakeStore(
            searchHandler = { listOf(incoming("202", alphaOrg, "ALPHA", "Office Assistant cum Computer Typist")) }
        )
        blockedStore.pending["202"] = PendingDeletionEntity(
            postPrimaryId = "202",
            orgName = "ALPHA",
            postTitle = "Office Assistant cum Computer Typist",
            driveFolderId = "old_synthetic_folder",
            status = PendingDeletionEntity.STATUS_PENDING
        )
        val parsed = SmsPasswordParser.parse(alphaTypistSms)!!
        val blockedRes = coordinator(blockedStore).findCorrectPost(parsed, alphaTypistSms)
        assertTrue(blockedRes is FindCorrectPostResult.BlockedByPendingDeletion)
        assertEquals(0, blockedStore.searchCalls.get())
        assertTrue(blockedStore.posts.isEmpty())

        // After pending deletion COMPLETED, recovery restores clean DISCOVERED public metadata only.
        blockedStore.pending["202"] = blockedStore.pending["202"]!!.copy(
            driveFolderId = null,
            status = PendingDeletionEntity.STATUS_COMPLETED
        )
        val recoveredRes = coordinator(blockedStore).findCorrectPost(parsed, alphaTypistSms)
        assertTrue(recoveredRes is FindCorrectPostResult.ExactMatch)
        val restored = blockedStore.posts["202"]!!
        assertEquals(ApplicationStatus.DISCOVERED, restored.status)
        assertNull(restored.driveFolderId)
        assertNull(blockedStore.creds["202"])
        assertNull(blockedStore.docsByPost["202"])
    }

    // 12. Confirmed match receives extracted credentials; conflicting post does not (plus Bengali postTitleBn support).
    @Test
    fun confirmedMatch_matchesBengaliTitle_andDoesNotConflictWithOwnPost() = runTest {
        val bnSms =
            "SYNTHETIC PERSON, এর মাধ্যমে ALPHA এর অফিস সহকারী কাম কম্পিউটার মুদ্রাক্ষরিক এর জন্য পেমেন্ট সম্পন্ন হয়েছে। " +
                "ইউজার: SYN_BN01 এবং পাসওয়ার্ড: SynBn#202. Powered by Teletalk."
        val store = FakeStore()
        store.posts["505"] = jobEntity(
            id = "505",
            orgName = alphaOrg,
            shortName = "ALPHA",
            postTitle = "Office Assistant cum Computer Typist",
            postTitleBn = "অফিস সহকারী কাম কম্পিউটার মুদ্রাক্ষরিক"
        )
        store.posts["101"] = jobEntity("101", betaOrg, "BETA", "Driver")

        val parsed = SmsPasswordParser.parse(bnSms)!!
        assertTrue("Current BETA post must conflict", parsed.conflictsWithJob(store.posts["101"]!!))
        assertFalse("Matching ALPHA Bengali title must NOT conflict", parsed.conflictsWithJob(store.posts["505"]!!))

        val res = coordinator(store).findCorrectPost(parsed, bnSms, currentPostId = "101")
        assertTrue(res is FindCorrectPostResult.ExactMatch)
        val match = res as FindCorrectPostResult.ExactMatch
        assertEquals("505", match.candidate.post.postPrimaryId)
        assertEquals("SYN_BN01", parsed.userId)
        assertEquals("SynBn#202", parsed.password)
    }
}
