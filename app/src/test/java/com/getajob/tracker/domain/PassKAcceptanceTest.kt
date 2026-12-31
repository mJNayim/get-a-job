package com.getajob.tracker.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PassKAcceptanceTest {

    @Test
    fun bothSmsAndDocumentImport_shareUniversalRecruitmentMatchSelector() {
        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        val selectorUsages = Regex("""RecruitmentMatchSelector\(""").findAll(docsSrc).count()
        assertTrue("Expected RecruitmentMatchSelector in both SMS and Document review dialogs (found $selectorUsages)", selectorUsages >= 2)

        val selectorSrc = File("src/main/java/com/getajob/tracker/ui/components/RecruitmentMatchSelector.kt").readText()
        assertTrue(selectorSrc.contains("Best match ·"))
        assertTrue(selectorSrc.contains("More (\${alternativeOptions.size})"))
        assertTrue(selectorSrc.contains("includeNeedsReviewOption"))
        assertFalse("Best match org/post names must not truncate to 1 line", selectorSrc.contains("maxLines = 1"))
    }

    @Test
    fun documentImportPastePaymentSms_readsClipboardDirectlyWithoutManualBox() {
        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue(docsSrc.contains("ClipboardHelper.readText(docReviewContext)"))
        assertTrue(docsSrc.contains("onPasteInlineSms(clip.orEmpty())"))
        assertTrue(docsSrc.contains("viewModel.extractInlineSmsFromClipboard(text)"))
        assertFalse("Manual inline SMS draft text box must be removed", docsSrc.contains("inlineSmsDraft"))
        assertFalse("Manual extract button inside doc review must be removed", docsSrc.contains("Extract SMS Credentials"))

        val vmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(vmSrc.contains("fun extractInlineSmsFromClipboard("))
        assertTrue(vmSrc.contains("inlineSmsConflictNeedsConfirmation"))
        assertTrue(vmSrc.contains("credential save failed"))
        assertTrue(vmSrc.contains("ApplicationStatus.APPLIED"))
    }

    @Test
    fun jobsAndApplications_shareUniversalJobPostCard() {
        val feedSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedScreen.kt").readText()
        val pipeSrc = File("src/main/java/com/getajob/tracker/ui/pipeline/PipelineScreen.kt").readText()
        assertTrue(feedSrc.contains("JobPostCard("))
        assertFalse("Old duplicated OpportunityCard must be removed", feedSrc.contains("private fun OpportunityCard("))
        assertTrue(pipeSrc.contains("JobPostCard("))
        assertFalse("Old duplicated CompactApplicationCard must be removed", pipeSrc.contains("private fun CompactApplicationCard("))
    }

    @Test
    fun jobsReloadFab_usesRadarScanIcon_replacingRejectedRotateCw() {
        val mainSrc = File("src/main/java/com/getajob/tracker/ui/MainScreen.kt").readText()
        assertTrue(mainSrc.contains("painterResource(R.drawable.ic_refresh)"))
        val xml = File("src/main/res/drawable/ic_refresh.xml").readText()
        assertTrue("Must use radar scan concentric arc", xml.contains("M19.07,4.93A10,10"))
        assertTrue("Must use radar sweep line", xml.contains("M12,12L18.5,5.5"))
        assertFalse("Must NOT retain rejected rotate-cw icon", xml.contains("M21,12a9,9"))
        assertFalse("Must NOT retain old filled Material refresh arrow", xml.contains("M17.65,6.35"))
    }

    @Test
    fun jobsHeader_removesRedundantOpenCount_andPreservesAvailableAndSynced() {
        val feedSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedScreen.kt").readText()
        assertTrue(feedSrc.contains("\${state.availableDenominator} available"))
        assertTrue(feedSrc.contains("Synced \${LocaleFormatters.formatDateTime(log.ranAt)}"))
        assertFalse("Redundant 'N open' text must be removed from Jobs header", feedSrc.contains("availableDenominator} open"))
    }
}
