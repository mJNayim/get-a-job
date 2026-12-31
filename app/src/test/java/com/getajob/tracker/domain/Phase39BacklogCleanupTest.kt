package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Phase39BacklogCleanupTest {

    @Test
    fun copy01_detailDocsConnectHintPointsToBackupAndRestore() {
        val stringsFile = File("src/main/res/values/strings.xml")
        assertTrue("strings.xml must exist", stringsFile.exists())
        val content = stringsFile.readText()
        val line = content.lines().firstOrNull { it.contains("name=\"detail_docs_connect_hint\"") }
        assertTrue("detail_docs_connect_hint must exist", line != null)
        assertTrue("Must reference More → Backup & Restore", line!!.contains("More → Backup &amp; Restore"))
        assertFalse("Must not reference removed More → Google Drive", line.contains("More → Google Drive"))
    }

    @Test
    fun relSign01_buildScriptDisablesSilentDebugFallback() {
        val buildScript = File("build.gradle.kts")
        assertTrue("app/build.gradle.kts must exist", buildScript.exists())
        val content = buildScript.readText()
        assertFalse(
            "Must not silently fall back to debug signing",
            content.contains("?: signingConfigs.getByName(\"debug\")")
        )
        assertTrue(
            "Must require explicit opt-in property for legacy debug signer",
            content.contains("allowExistingDebugSigner")
        )
        assertTrue(
            "Must fail loudly with GradleException when release signing is missing",
            content.contains("throw GradleException")
        )
        assertTrue(
            "docs/SIGNING_CONFIG.md must exist",
            File("../docs/SIGNING_CONFIG.md").exists()
        )
    }

    @Test
    fun newLoc01_locationAssetIntegrityAndProvenanceDocExist() {
        val jsonFile = File("src/main/assets/bd_locations.json")
        assertTrue("bd_locations.json must exist", jsonFile.exists())
        val raw = jsonFile.readText()
        assertTrue("Must remain pure ASCII", raw.all { it.code < 128 })
        val tree = BangladeshLocations.parseJson(raw)
        assertEquals(8, tree.size)
        assertEquals(64, tree.values.sumOf { it.size })
        var totalEntries = 0
        for ((div, districts) in tree) {
            for ((dist, upazilas) in districts) {
                assertTrue("No blank entries in $div/$dist", upazilas.none { it.isBlank() })
                assertEquals("No duplicates in $div/$dist", upazilas.size, upazilas.distinct().size)
                totalEntries += upazilas.size
            }
        }
        assertEquals(510, totalEntries)
        assertTrue(
            "docs/LOCATION_DATA_PROVENANCE.md must exist",
            File("../docs/LOCATION_DATA_PROVENANCE.md").exists()
        )
    }
}
