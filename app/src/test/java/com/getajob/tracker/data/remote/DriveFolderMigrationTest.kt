package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.AppSettingsBackupPayload
import com.getajob.tracker.domain.DriveFilenameSequencer
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DriveFolderMigrationTest {

    private data class FakeFolder(val id: String, var name: String, val parentId: String)

    private lateinit var server: MockWebServer
    private lateinit var client: GoogleDriveApiClient
    private val folders = CopyOnWriteArrayList<FakeFolder>()
    private val renamedIds = CopyOnWriteArrayList<String>()
    private val createdNames = CopyOnWriteArrayList<String>()
    private val deletedIds = CopyOnWriteArrayList<String>()
    private var forceListErrorCode: Int? = null
    private var nextId = 100

    @Before
    fun setUp() {
        folders.clear()
        renamedIds.clear()
        createdNames.clear()
        deletedIds.clear()
        forceListErrorCode = null
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val method = request.method
                return when {
                    method == "GET" && path == "/files" -> {
                        val err = forceListErrorCode
                        if (err != null) {
                            return MockResponse.Builder().code(err).body("""{"error":"boom"}""").build()
                        }
                        val q = request.url.queryParameter("q").orEmpty()
                        val nameMatch = Regex("""name = '([^']+)'""").find(q)?.groupValues?.get(1)
                        val parentMatch = Regex("""'([^']+)' in parents""").find(q)?.groupValues?.get(1)
                        val hits = folders.filter {
                            (nameMatch == null || it.name == nameMatch) &&
                                (parentMatch == null || it.parentId == parentMatch)
                        }
                        val items = hits.joinToString(",") {
                            """{"id":"${it.id}","name":"${it.name}","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["${it.parentId}"]}"""
                        }
                        MockResponse.Builder().code(200)
                            .addHeader("Content-Type", "application/json")
                            .body("""{"files":[$items]}""")
                            .build()
                    }
                    method == "PATCH" && path.startsWith("/files/") -> {
                        val id = path.removePrefix("/files/")
                        val newName = Regex(""""name"\s*:\s*"([^"]+)"""").find(request.body?.utf8().orEmpty())?.groupValues?.get(1).orEmpty()
                        val target = folders.firstOrNull { it.id == id }
                            ?: return MockResponse.Builder().code(404).body("{}").build()
                        target.name = newName
                        renamedIds.add("$id->$newName")
                        MockResponse.Builder().code(200)
                            .addHeader("Content-Type", "application/json")
                            .body("""{"id":"${target.id}","name":"${target.name}","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["${target.parentId}"]}""")
                            .build()
                    }
                    method == "POST" && path == "/files" -> {
                        val bodyText = request.body?.utf8().orEmpty()
                        val name = Regex(""""name"\s*:\s*"([^"]+)"""").find(bodyText)?.groupValues?.get(1).orEmpty()
                        val parent = Regex(""""parents"\s*:\s*\["([^"]+)"\]""").find(bodyText)?.groupValues?.get(1).orEmpty()
                        val created = FakeFolder("new_${nextId++}", name, parent)
                        folders.add(created)
                        createdNames.add(name)
                        MockResponse.Builder().code(200)
                            .addHeader("Content-Type", "application/json")
                            .body("""{"id":"${created.id}","name":"${created.name}","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["${created.parentId}"]}""")
                            .build()
                    }
                    method == "DELETE" && path.startsWith("/files/") -> {
                        deletedIds.add(path.removePrefix("/files/"))
                        MockResponse.Builder().code(204).build()
                    }
                    else -> MockResponse.Builder().code(404).body("{}").build()
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        client = GoogleDriveApiClient(httpClient = OkHttpClient(), apiBaseUrl = base, uploadBaseUrl = "$base/upload")
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    @Test
    fun constantsAndProtection_includeNewAndLegacyNames() {
        assertEquals("Backups", AppSettingsBackupPayload.BACKUPS_FOLDER_NAME)
        assertEquals("_Backups", AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME)
        assertEquals("My_Profile", DriveFilenameSequencer.KIT_FOLDER_NAME)
        assertEquals("_My_Profile", DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME_UNDERSCORE)

        val protected = GoogleDriveApiClient.PROTECTED_GLOBAL_FOLDER_NAMES
        assertTrue(protected.contains("Backups"))
        assertTrue(protected.contains("_Backups"))
        assertTrue(protected.contains("My_Profile"))
        assertTrue(protected.contains("_My_Profile"))
    }

    @Test
    fun renamesLegacyFoldersInPlace_preservingExactIds_andIsIdempotent() = runTest {
        folders.add(FakeFolder("bak_id_1", "_Backups", "root_1"))
        folders.add(FakeFolder("prof_id_1", "_My_Profile", "root_1"))
        // Unrelated user folder outside `root_1` must never be touched!
        folders.add(FakeFolder("user_unrelated", "_Backups", "other_parent"))

        val r1 = client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = false)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.RENAMED_IN_PLACE, r1.status)
        assertEquals("bak_id_1", r1.folder?.id)
        assertEquals("Backups", r1.folder?.name)
        assertEquals("bak_id_1", r1.previousId)

        val r2 = client.resolveOrMigrateAppFolder("tok", "root_1", "My_Profile", listOf("_My_Profile"), createIfMissing = false)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.RENAMED_IN_PLACE, r2.status)
        assertEquals("prof_id_1", r2.folder?.id)
        assertEquals("My_Profile", r2.folder?.name)

        // Repeated execution is a no-op (zero additional renames/creates/deletes).
        val r1Again = client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = true)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.ALREADY_CURRENT, r1Again.status)
        assertEquals("bak_id_1", r1Again.folder?.id)
        assertEquals(listOf("bak_id_1->Backups", "prof_id_1->My_Profile"), renamedIds)
        assertTrue(createdNames.isEmpty())
        assertTrue(deletedIds.isEmpty())
        // Unrelated user folder untouched!
        assertEquals("_Backups", folders.first { it.id == "user_unrelated" }.name)
    }

    @Test
    fun missingFolder_respectsCreateIfMissing_andConflictsNeverDeleteOrMerge() = runTest {
        // 1. Read-only lookup when missing -> MISSING, creates nothing.
        val missing = client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = false)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.MISSING, missing.status)
        assertNull(missing.folder)
        assertTrue(createdNames.isEmpty())

        // 2. Write lookup when missing -> CREATED using new name.
        val created = client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = true)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.CREATED, created.status)
        assertEquals("Backups", created.folder?.name)
        assertEquals(listOf("Backups"), createdNames)

        // 3. Both old and new exist -> BOTH_EXIST_CONFLICT, no rename/merge/delete!
        folders.add(FakeFolder("old_bak", "_Backups", "root_1"))
        val both = client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = true)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.BOTH_EXIST_CONFLICT, both.status)
        assertEquals("Backups", both.folder?.name)
        assertEquals(listOf("old_bak"), both.duplicateIds)
        assertTrue(renamedIds.isEmpty())
        assertTrue(deletedIds.isEmpty())

        // 4. Multiple legacy folders without target -> DUPLICATE_LEGACY_CONFLICT, no rename/merge/delete!
        folders.add(FakeFolder("dup_prof_1", "_My_Profile", "root_1"))
        folders.add(FakeFolder("dup_prof_2", "_My_Profile", "root_1"))
        val dup = client.resolveOrMigrateAppFolder("tok", "root_1", "My_Profile", listOf("_My_Profile"), createIfMissing = true)
        assertEquals(GoogleDriveApiClient.FolderMigrationStatus.DUPLICATE_LEGACY_CONFLICT, dup.status)
        assertNotNull(dup.folder)
        assertEquals(2, dup.duplicateIds.size)
        assertTrue(renamedIds.isEmpty())
        assertTrue(deletedIds.isEmpty())
    }

    @Test
    fun driveApiFailure_throwsCleanlyWithoutFakeSuccess() = runTest {
        forceListErrorCode = 500
        val failed = runCatching {
            client.resolveOrMigrateAppFolder("tok", "root_1", "Backups", listOf("_Backups"), createIfMissing = true)
        }
        assertTrue(failed.isFailure)
        assertTrue(renamedIds.isEmpty())
        assertTrue(createdNames.isEmpty())
    }
}
