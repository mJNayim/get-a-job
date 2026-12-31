package com.getajob.tracker.ui.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationParityTest {

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val name = node.attributes.getNamedItem("name").nodeValue
            map[name] = node.textContent.orEmpty()
        }
        return map
    }

    @Test
    fun englishOnlyUiResourcesExistWithoutFeeManagementOrBengaliUiFolder() {
        val enFile = File("src/main/res/values/strings.xml")
        val bnDir = File("src/main/res/values-bn")
        assertTrue("Missing English strings.xml", enFile.exists())
        assertFalse("values-bn should be removed for English-only Pass C UI", bnDir.exists())

        val en = parseStrings(enFile)
        assertTrue("Expected populated strings.xml", en.size >= 100)
        for ((key, value) in en) {
            assertTrue("Blank string resource '$key'", value.isNotBlank())
        }
        // Confirm fee-management strings were removed.
        assertFalse(en.containsKey("status_fee_pending"))
        assertFalse(en.containsKey("home_metric_fee_due"))
        assertFalse(en.containsKey("home_fee_started_msg"))
    }
}
