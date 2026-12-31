package com.getajob.tracker.worker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PendingUploadCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun deletesTempFileImmediatelyAndComputesCacheBytes() {
        val dir = tempFolder.newFolder("pending_uploads")
        val cache = PendingUploadCache(dir)
        val staged = cache.newTempFile()
        staged.writeBytes(ByteArray(2048) { 7 })

        assertEquals(2048L, cache.totalSizeBytes())
        assertTrue(cache.deleteFile(staged.absolutePath))
        assertFalse(staged.exists())
        assertEquals(0L, cache.totalSizeBytes())
    }

    @Test
    fun orphanSweeperDeletesOldUnreferencedFilesOnly() {
        val dir = tempFolder.newFolder("pending_uploads")
        val cache = PendingUploadCache(dir)
        val now = System.currentTimeMillis()
        val twoDaysAgo = now - (48L * 60L * 60L * 1000L)
        val oneHourAgo = now - (60L * 60L * 1000L)

        val oldOrphan = File(dir, "old_orphan.tmp").apply {
            writeText("stale")
            setLastModified(twoDaysAgo)
        }
        val oldActive = File(dir, "old_active.tmp").apply {
            writeText("queued")
            setLastModified(twoDaysAgo)
        }
        val recentOrphan = File(dir, "recent.tmp").apply {
            writeText("recent")
            setLastModified(oneHourAgo)
        }

        val deletedCount = cache.sweepOrphans(
            activeTempPaths = setOf(oldActive.absolutePath),
            nowMillis = now
        )

        assertEquals(1, deletedCount)
        assertFalse(oldOrphan.exists())
        assertTrue(oldActive.exists())
        assertTrue(recentOrphan.exists())

        val purged = cache.purgeInactive(activeTempPaths = setOf(oldActive.absolutePath))
        assertEquals(1, purged)
        assertFalse(recentOrphan.exists())
        assertTrue(oldActive.exists())
    }
}
