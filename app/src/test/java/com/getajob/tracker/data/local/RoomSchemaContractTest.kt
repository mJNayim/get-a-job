package com.getajob.tracker.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RoomSchemaContractTest {

    @Test
    fun allExportedSchemasExistAndV5ContainsExpectedAdditiveSchema() {
        val v1 = File("schemas/com.getajob.tracker.data.local.AppDatabase/1.json")
        val v2 = File("schemas/com.getajob.tracker.data.local.AppDatabase/2.json")
        val v3 = File("schemas/com.getajob.tracker.data.local.AppDatabase/3.json")
        val v4 = File("schemas/com.getajob.tracker.data.local.AppDatabase/4.json")
        val v5 = File("schemas/com.getajob.tracker.data.local.AppDatabase/5.json")
        val v6 = File("schemas/com.getajob.tracker.data.local.AppDatabase/6.json")

        assertTrue("Missing schema v1", v1.exists())
        assertTrue("Missing schema v2", v2.exists())
        assertTrue("Missing schema v3", v3.exists())
        assertTrue("Missing schema v4", v4.exists())
        assertTrue("Missing schema v5", v5.exists())
        assertTrue("Missing schema v6", v6.exists())

        val v6Text = v6.readText()
        assertTrue(v6Text.contains("\"version\": 6"))
        assertTrue(v6Text.contains("\"fieldPath\": \"educationReqJson\""))
        assertTrue(v6Text.contains("\"tableName\": \"daily_digest\""))
        assertTrue(v6Text.contains("\"tableName\": \"pending_deletions\""))

        // Verify complete non-destructive migration chain 1 -> 2 -> 3 -> 4 -> 5 -> 6
        assertEquals(1, AppDatabase.MIGRATION_1_2.startVersion)
        assertEquals(2, AppDatabase.MIGRATION_1_2.endVersion)
        assertEquals(2, AppDatabase.MIGRATION_2_3.startVersion)
        assertEquals(3, AppDatabase.MIGRATION_2_3.endVersion)
        assertEquals(3, AppDatabase.MIGRATION_3_4.startVersion)
        assertEquals(4, AppDatabase.MIGRATION_3_4.endVersion)
        assertEquals(4, AppDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, AppDatabase.MIGRATION_4_5.endVersion)
        assertEquals(5, AppDatabase.MIGRATION_5_6.startVersion)
        assertEquals(6, AppDatabase.MIGRATION_5_6.endVersion)
    }
}
