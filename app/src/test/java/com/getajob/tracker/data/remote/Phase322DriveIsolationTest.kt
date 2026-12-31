package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.DriveEnvironmentConfig
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class Phase322DriveIsolationTest {

    private lateinit var server: MockWebServer
    private lateinit var client: GoogleDriveApiClient

    private fun jsonResp(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Content-Type", "application/json")
            .body(body)
            .build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val base = server.url("/drive/v3").toString().trimEnd('/')
        client = GoogleDriveApiClient(
            apiBaseUrl = base,
            uploadBaseUrl = server.url("/upload/drive/v3").toString().trimEnd('/'),
            requireHttpsSessionUrl = false
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun config_isDeterministicAndProtectsBothRoots() {
        assertEquals("Get a Job", DriveEnvironmentConfig.resolveRootFolderName(isDebug = false))
        assertEquals("Get a Job (Debug)", DriveEnvironmentConfig.resolveRootFolderName(isDebug = true))
        assertEquals(setOf("Get a Job"), DriveEnvironmentConfig.forbiddenRootNamesFor(isDebug = true))
        assertEquals(setOf("Get a Job (Debug)"), DriveEnvironmentConfig.forbiddenRootNamesFor(isDebug = false))
        assertTrue(GoogleDriveApiClient.PROTECTED_GLOBAL_FOLDER_NAMES.contains("Get a Job"))
        assertTrue(GoogleDriveApiClient.PROTECTED_GLOBAL_FOLDER_NAMES.contains("Get a Job (Debug)"))
    }

    @Test
    fun resolveRoot_debugFindsExistingDebugRoot() = runBlocking {
        val methods = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                methods.add(request.method)
                return if (request.method == "GET" && request.target.contains("/files?")) {
                    jsonResp(200, """{"files":[{"id":"dbg-root","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false}]}""")
                } else {
                    MockResponse.Builder().code(404).build()
                }
            }
        }
        val root = client.resolveValidatedRootFolder(
            accessToken = "tok",
            cachedRootFolderId = null,
            expectedRootName = DriveEnvironmentConfig.DEBUG_ROOT_FOLDER_NAME,
            forbiddenRootNames = setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        )
        assertEquals("dbg-root", root.id)
        assertEquals("Get a Job (Debug)", root.name)
        assertTrue(methods.all { it == "GET" })
    }

    @Test
    fun resolveRoot_debugCreatesDebugRootWhenMissing_neverProduction() = runBlocking {
        var createdBody = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "GET" -> jsonResp(200, """{"files":[]}""")
                "POST" -> {
                    createdBody = request.body?.utf8().orEmpty()
                    jsonResp(200, """{"id":"dbg-new","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder"}""")
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
        val root = client.resolveValidatedRootFolder(
            accessToken = "tok",
            cachedRootFolderId = null,
            expectedRootName = DriveEnvironmentConfig.DEBUG_ROOT_FOLDER_NAME,
            forbiddenRootNames = setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
        )
        assertEquals("dbg-new", root.id)
        assertTrue(createdBody.contains("\"name\":\"Get a Job (Debug)\""))
    }

    @Test
    fun resolveRoot_debugRejectsCachedProductionRootId() = runBlocking {
        var mutationCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method != "GET") mutationCount++
                return jsonResp(200, """{"id":"prod-root","name":"Get a Job","mimeType":"application/vnd.google-apps.folder","trashed":false}""")
            }
        }
        try {
            client.resolveValidatedRootFolder(
                accessToken = "tok",
                cachedRootFolderId = "prod-root",
                expectedRootName = DriveEnvironmentConfig.DEBUG_ROOT_FOLDER_NAME,
                forbiddenRootNames = setOf(DriveEnvironmentConfig.PRODUCTION_ROOT_FOLDER_NAME)
            )
            fail("Expected IsolationViolation")
        } catch (_: GoogleDriveException.IsolationViolation) {
            assertEquals(0, mutationCount)
        }
    }

    @Test
    fun resolveRoot_debugRejectsUnexpectedNameAndAmbiguousDuplicates() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.target.contains("/files/weird")) {
                    jsonResp(200, """{"id":"weird","name":"Some Other Folder","mimeType":"application/vnd.google-apps.folder","trashed":false}""")
                } else {
                    jsonResp(
                        200,
                        """{"files":[
                            {"id":"d1","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false},
                            {"id":"d2","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false}
                        ]}"""
                    )
                }
        }
        try {
            client.resolveValidatedRootFolder("tok", "weird", "Get a Job (Debug)", setOf("Get a Job"))
            fail("Expected IsolationViolation for wrong folder name")
        } catch (_: GoogleDriveException.IsolationViolation) { /* expected */ }

        try {
            client.resolveValidatedRootFolder("tok", null, "Get a Job (Debug)", setOf("Get a Job"))
            fail("Expected IsolationViolation for ambiguous duplicate roots")
        } catch (_: GoogleDriveException.IsolationViolation) { /* expected */ }
    }

    @Test
    fun resolveRoot_apiErrorFailsClosedWithZeroFallback() = runBlocking {
        var postCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") postCount++
                return jsonResp(500, """{"error":"boom"}""")
            }
        }
        try {
            client.resolveValidatedRootFolder("tok", "cached-dbg", "Get a Job (Debug)", setOf("Get a Job"))
            fail("Expected HttpError")
        } catch (e: GoogleDriveException.HttpError) {
            assertEquals(500, e.code)
            assertEquals(0, postCount)
        }
    }

    @Test
    fun verifyBelongsToRoot_allowsDebugDescendants_blocksRootSelfAndProdChildren() = runBlocking {
        val graph = mapOf(
            "dbg-root" to """{"id":"dbg-root","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false}""",
            "dbg-org" to """{"id":"dbg-org","name":"ACC","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["dbg-root"]}""",
            "dbg-post" to """{"id":"dbg-post","name":"Operator","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["dbg-org"]}""",
            "prod-root" to """{"id":"prod-root","name":"Get a Job","mimeType":"application/vnd.google-apps.folder","trashed":false}""",
            "prod-org" to """{"id":"prod-org","name":"ACC","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["prod-root"]}""",
            "prod-post" to """{"id":"prod-post","name":"Operator","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["prod-org"]}""",
            "cyc-a" to """{"id":"cyc-a","name":"A","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["cyc-b"]}""",
            "cyc-b" to """{"id":"cyc-b","name":"B","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["cyc-a"]}"""
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.target.substringAfter("/files/").substringBefore("?")
                val body = graph[id] ?: return MockResponse.Builder().code(404).build()
                return jsonResp(200, body)
            }
        }

        val forbidden = setOf("Get a Job")
        assertTrue(client.verifyBelongsToRoot("tok", "dbg-post", "dbg-root", forbidden))
        assertFalse("Must block deleting root itself", client.verifyBelongsToRoot("tok", "dbg-root", "dbg-root", forbidden, allowSelf = false))
        assertFalse("Must block production child inside debug", client.verifyBelongsToRoot("tok", "prod-post", "dbg-root", forbidden))
        assertFalse("Must handle cycles safely", client.verifyBelongsToRoot("tok", "cyc-a", "dbg-root", forbidden))
        assertFalse("Must handle 404 safely", client.verifyBelongsToRoot("tok", "missing", "dbg-root", forbidden))
    }

    @Test
    fun deleteFolderTreePermanently_blocksBothRoots() = runBlocking {
        var deleteCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "DELETE") deleteCalls++
                val id = request.target.substringAfter("/files/").substringBefore("?")
                return when (id) {
                    "dbg-root" -> jsonResp(200, """{"id":"dbg-root","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false}""")
                    "prod-root" -> jsonResp(200, """{"id":"prod-root","name":"Get a Job","mimeType":"application/vnd.google-apps.folder","trashed":false}""")
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        val r1 = client.deleteFolderTreePermanently("tok", "prod-root", emptySet())
        val r2 = client.deleteFolderTreePermanently("tok", "dbg-root", emptySet())
        assertFalse(r1.isComplete)
        assertFalse(r2.isComplete)
        assertEquals(0, deleteCalls)
    }
}
