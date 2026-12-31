package com.getajob.tracker.data.remote

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class GoogleDriveApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: GoogleDriveApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val base = server.url("/drive/v3").toString()
        val uploadBase = server.url("/upload/drive/v3").toString()
        client = GoogleDriveApiClient(apiBaseUrl = base, uploadBaseUrl = uploadBase)
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun findsExistingFolderOrCreatesWhenMissing() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"files":[{"id":"root_123","name":"Get a Job","mimeType":"application/vnd.google-apps.folder","trashed":false}]}""")
                .build()
        )
        val found = client.getOrCreateFolder("tok", "Get a Job")
        assertEquals("root_123", found.id)
        assertEquals(1, server.requestCount)

        // Missing -> find returns [] then create POST runs
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"files":[]}""")
                .build()
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("""{"id":"job_456","name":"2026-12_BIWTA","mimeType":"application/vnd.google-apps.folder"}""")
                .build()
        )
        val created = client.getOrCreateFolder("tok", "2026-12_BIWTA", parentId = "root_123")
        assertEquals("job_456", created.id)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun uploadsMultipartAndReplacesExistingFileInPlace() = runTest {
        val temp = File.createTempFile("drive_test", ".pdf")
        temp.writeText("%PDF-1.4 fake content")
        try {
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"id":"file_1","name":"01_Circular.pdf","mimeType":"application/pdf","size":"21","webViewLink":"https://drive.google.com/file/d/file_1/view"}""")
                    .build()
            )
            val created = client.uploadFile("tok", temp, "01_Circular.pdf", "application/pdf", "folder_1")
            assertEquals("file_1", created.id)
            assertNotNull(created.webViewLink)
            val firstReq = server.takeRequest()
            assertEquals("POST", firstReq.method)
            assertTrue(firstReq.url.encodedPath.endsWith("/upload/drive/v3/files"))

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"id":"file_1","name":"01_Circular.pdf","mimeType":"application/pdf","size":"21","webViewLink":"https://drive.google.com/file/d/file_1/view"}""")
                    .build()
            )
            val updated = client.uploadFile("tok", temp, "01_Circular.pdf", "application/pdf", "folder_1", existingFileId = "file_1")
            assertEquals("file_1", updated.id)
            val secondReq = server.takeRequest()
            assertEquals("PATCH", secondReq.method)
            assertTrue(secondReq.url.encodedPath.endsWith("/upload/drive/v3/files/file_1"))
        } finally {
            temp.delete()
        }
    }

    @Test(expected = GoogleDriveException.AuthExpired::class)
    fun throwsAuthExpiredOnHttp401() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(401)
                .body("""{"error":{"code":401,"message":"Invalid Credentials"}}""")
                .build()
        )
        client.findFolder("expired_tok", "Get a Job")
    }

    @Test(expected = GoogleDriveException.InvalidResponse::class)
    fun rejectsNonHttpsResumableSessionUrl() {
        val strictClient = GoogleDriveApiClient()
        strictClient.validateResumableSessionUrl("http://www.googleapis.com/upload/drive/v3/files?upload_id=abc")
    }

    @Test(expected = GoogleDriveException.InvalidResponse::class)
    fun rejectsDisallowedHostInResumableSessionUrl() {
        val strictClient = GoogleDriveApiClient()
        strictClient.validateResumableSessionUrl("https://evil.example.com/upload?upload_id=abc")
    }

    @Test
    fun uploadsResumableChunksHandlingHttp308AndFinal200() = runTest {
        val localHost = server.url("/").host
        val resumableClient = GoogleDriveApiClient(
            apiBaseUrl = server.url("/drive/v3").toString(),
            uploadBaseUrl = server.url("/upload/drive/v3").toString(),
            resumableThresholdBytes = 10L,
            resumableChunkSizeBytes = 10,
            requireHttpsSessionUrl = false,
            allowedSessionHostSuffixes = setOf(localHost)
        )
        val temp = File.createTempFile("resumable_test", ".pdf")
        temp.writeBytes("%PDF-1.4-0123456789ABCDEF".toByteArray()) // 25 bytes -> 3 chunks (10, 10, 5)
        try {
            val sessionUrl = server.url("/upload/session/123").toString()
            server.enqueue(MockResponse.Builder().code(200).addHeader("Location", sessionUrl).build())
            server.enqueue(MockResponse.Builder().code(308).addHeader("Range", "bytes=0-9").build())
            server.enqueue(MockResponse.Builder().code(308).addHeader("Range", "bytes=0-19").build())
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"id":"res_file_99","name":"01_Circular.pdf","size":"25","webViewLink":"https://drive.google.com/file/d/res_file_99/view"}""")
                    .build()
            )

            val uploaded = resumableClient.uploadFile("tok", temp, "01_Circular.pdf", "application/pdf", "folder_1")
            assertEquals("res_file_99", uploaded.id)

            val initReq = server.takeRequest()
            assertEquals("POST", initReq.method)
            val c1 = server.takeRequest()
            assertEquals("bytes 0-9/25", c1.headers["Content-Range"])
            val c2 = server.takeRequest()
            assertEquals("bytes 10-19/25", c2.headers["Content-Range"])
            val c3 = server.takeRequest()
            assertEquals("bytes 20-24/25", c3.headers["Content-Range"])
        } finally {
            temp.delete()
        }
    }
}
