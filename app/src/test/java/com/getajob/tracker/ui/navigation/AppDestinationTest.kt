package com.getajob.tracker.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDestinationTest {

    @Test
    fun topLevelTabsAreUniqueAndContainFourPrimaryDestinations() {
        assertEquals(4, topLevelTabs.size)
        assertEquals(4, topLevelTabs.map { it.destination }.distinct().size)
        assertTrue(AppDestination.Home.isTopLevel())
        assertTrue(AppDestination.Applications.isTopLevel())
        assertTrue(AppDestination.Documents.isTopLevel())
        assertTrue(AppDestination.More.isTopLevel())
    }

    @Test
    fun secondaryDestinationsAreNotTopLevel() {
        assertFalse(AppDestination.JobDetail("15864").isTopLevel())
        assertFalse(AppDestination.MyProfile.isTopLevel())
        assertFalse(AppDestination.ScanHistory.isTopLevel())
        assertFalse(AppDestination.ScanSettings.isTopLevel())
        assertFalse(AppDestination.DriveAccount.isTopLevel())
        assertFalse(AppDestination.AppearanceSettings.isTopLevel())
        assertFalse(AppDestination.Updates.isTopLevel())
        assertFalse(AppDestination.About.isTopLevel())
    }
}
