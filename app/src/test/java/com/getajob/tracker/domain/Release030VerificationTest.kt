package com.getajob.tracker.domain

import com.getajob.tracker.data.remote.GoogleDriveApiClient
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Release030VerificationTest {

    @Test
    fun driveClient_paginatesAndDeletesFolderTreeDeepestFirstPermanently() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            val deletedOrder = mutableListOf<String>()

            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    val q = request.url.queryParameter("q").orEmpty()
                    val pageToken = request.url.queryParameter("pageToken")
                    return when {
                        request.method == "GET" && path == "/drive/v3/files/rec_folder" -> {
                            if ("rec_folder" in deletedOrder) {
                                MockResponse(code = 404, body = "")
                            } else {
                                MockResponse(
                                    code = 200,
                                    body = """{"id":"rec_folder","name":"Assistant_Officer","mimeType":"application/vnd.google-apps.folder"}"""
                                )
                            }
                        }
                        request.method == "GET" && path == "/drive/v3/files" && q.contains("'rec_folder'") && pageToken == null -> {
                            MockResponse(
                                code = 200,
                                body = """{"nextPageToken":"p2","files":[{"id":"doc1","name":"02_Applicant_Copy.pdf","mimeType":"application/pdf"}]}"""
                            )
                        }
                        request.method == "GET" && path == "/drive/v3/files" && q.contains("'rec_folder'") && pageToken == "p2" -> {
                            MockResponse(
                                code = 200,
                                body = """{"files":[{"id":"sub1","name":"extra","mimeType":"application/vnd.google-apps.folder"}]}"""
                            )
                        }
                        request.method == "GET" && path == "/drive/v3/files" && q.contains("'sub1'") -> {
                            MockResponse(
                                code = 200,
                                body = """{"files":[{"id":"doc2","name":"07_Other_01.pdf","mimeType":"application/pdf"}]}"""
                            )
                        }
                        request.method == "DELETE" -> {
                            deletedOrder.add(path.substringAfterLast('/'))
                            MockResponse(code = 204, body = "")
                        }
                        else -> MockResponse(code = 404, body = "")
                    }
                }
            }

            val client = GoogleDriveApiClient(httpClient = OkHttpClient(), apiBaseUrl = base, uploadBaseUrl = base)
            val result = client.deleteFolderTreePermanently(
                accessToken = "synth-token",
                targetFolderId = "rec_folder",
                protectedFolderIds = setOf("root_id", "backups_id")
            )

            assertTrue("Expected complete permanent deletion, got $result", result.isComplete)
            assertEquals(listOf("doc1", "doc2", "sub1", "rec_folder"), deletedOrder)
        } finally {
            server.close()
        }
    }

    @Test
    fun driveClient_refusesProtectedGlobalFolders_andReportsPartialFailures() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    return when {
                        request.method == "GET" && path == "/drive/v3/files/global_root" -> {
                            MockResponse(code = 200, body = """{"id":"global_root","name":"Get a Job","mimeType":"application/vnd.google-apps.folder"}""")
                        }
                        request.method == "GET" && path == "/drive/v3/files/partial_dir" -> {
                            MockResponse(code = 200, body = """{"id":"partial_dir","name":"My_Post","mimeType":"application/vnd.google-apps.folder"}""")
                        }
                        request.method == "GET" && path == "/drive/v3/files" -> {
                            MockResponse(code = 200, body = """{"files":[{"id":"f_ok","name":"a.pdf","mimeType":"application/pdf"},{"id":"f_fail","name":"b.pdf","mimeType":"application/pdf"}]}""")
                        }
                        request.method == "DELETE" && path.endsWith("/f_ok") -> MockResponse(code = 204, body = "")
                        request.method == "DELETE" && path.endsWith("/f_fail") -> MockResponse(code = 500, body = "")
                        request.method == "DELETE" && path.endsWith("/partial_dir") -> MockResponse(code = 500, body = "")
                        else -> MockResponse(code = 404, body = "")
                    }
                }
            }
            val client = GoogleDriveApiClient(httpClient = OkHttpClient(), apiBaseUrl = base, uploadBaseUrl = base)

            val protectedById = client.deleteFolderTreePermanently("tok", "root_id", protectedFolderIds = setOf("root_id"))
            assertFalse(protectedById.isComplete)
            assertEquals(listOf("root_id"), protectedById.remainingFailedIds)

            val protectedByName = client.deleteFolderTreePermanently("tok", "global_root")
            assertFalse(protectedByName.isComplete)

            val partial = client.deleteFolderTreePermanently("tok", "partial_dir")
            assertFalse(partial.isComplete)
            assertTrue(partial.deletedIds.contains("f_ok"))
            assertTrue(partial.remainingFailedIds.contains("f_fail"))
            assertTrue(partial.remainingFailedIds.contains("partial_dir"))

            val alreadyGone = client.deleteFolderTreePermanently("tok", "missing_404")
            assertTrue(alreadyGone.isComplete)
            assertEquals(listOf("missing_404"), alreadyGone.alreadyMissingIds)
        } finally {
            server.close()
        }
    }

    @Test
    fun bengaliRuleDetector_matchesMultiPostProhibitionVariations_notUnrelatedClauses() {
        val variations = listOf(
            "একাধিক পদে আবেদন করা যাবে না।",
            "একাধিক\u200B  পদে আবেদন\nকরা যাবে না",
            "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।",
            "একজন প্রার্থী শুধুমাত্র একটি পদেই আবেদন করতে পারবেন",
            "একজন প্রার্থী একটির বেশি পদে আবেদন করতে পারবেন না।"
        )
        for (phrase in variations) {
            val report = CircularRuleDetector.detectAcrossPages(
                pages = listOf(2 to phrase),
                ocrAvailable = true
            )
            assertEquals("Should detect restriction in: '$phrase'", RuleDetectionStatus.DETECTED, report.status)
            assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
        }

        val unrelated = "আবেদন ফি অফেরতযোগ্য। অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে। নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়।"
        val negReport = CircularRuleDetector.detectAcrossPages(pages = listOf(1 to unrelated), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.NO_MATCH, negReport.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, negReport.multiAppPolicy)
    }

    @Test
    fun release030Contracts_version_nav_driveUi_closedSetting_bestMatch_andExamReminder() {
        val gradle = File("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 7"))
        assertTrue(gradle.contains("versionName = \"0.3.5\""))

        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("Hide closed jobs from Jobs feed"))
        assertFalse(strings.contains("Hide closed circulars from Home"))

        val mainSrc = File("src/main/java/com/getajob/tracker/ui/MainScreen.kt").readText()
        assertTrue("Pipeline selected tab must be hoisted in MainScreen", mainSrc.contains("onSelectTab = { requestedAppsTab = it }"))
        assertTrue("Duplicate consecutive JobDetail must be guarded", mainSrc.contains("if (backStack.lastOrNull() != dest)"))

        val settingsSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertFalse("Must show Drive email ONLY, never profile display name", settingsSrc.contains("s.driveAccountDisplayName"))
        assertTrue(
            "Must keep unified Backup and Automatic backup sections",
            settingsSrc.contains("R.string.backup_section_unified") &&
                settingsSrc.contains("R.string.backup_section_auto") &&
                settingsSrc.contains("R.string.backup_restore_action")
        )
        assertTrue("Restore must prompt explicit confirmation", settingsSrc.contains("Restore from Google Drive?"))
        assertTrue("Exam reminder label must state 48h only", settingsSrc.contains("Exam reminders (48h before)"))
        assertFalse(settingsSrc.contains("Exam reminders (48h & 3h)"))

        val selectorSrc = File("src/main/java/com/getajob/tracker/ui/components/RecruitmentMatchSelector.kt").readText()
        val cardStart = selectorSrc.indexOf("Surface(")
        val orgIdx = selectorSrc.indexOf("text = orgHeading")
        assertTrue("Organization must appear ABOVE Best Match Surface card, not inside it", orgIdx in 1 until cardStart)

        val repoSrc = File("src/main/java/com/getajob/tracker/data/repository/JobRepository.kt").readText()
        assertTrue("Backup restore must skip tombstoned deleted recruitments", repoSrc.contains("getAllTombstoneIds()"))
    }
}
