package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeletalkUrlHelperTest {

    @Test
    fun extractsHostFromHttpsHttpAndSubpaths() {
        assertEquals(
            "biwta.teletalk.com.bd",
            TeletalkUrlHelper.extractSubdomainHost("https://biwta.teletalk.com.bd/")
        )
        assertEquals(
            "lged.teletalk.com.bd",
            TeletalkUrlHelper.extractSubdomainHost("http://lged.teletalk.com.bd/")
        )
        assertEquals(
            "cssylhet.teletalk.com.bd",
            TeletalkUrlHelper.extractSubdomainHost("https://cssylhet.teletalk.com.bd/cssylhet2026/")
        )
        assertEquals(
            "baccp.teletalk.com.bd",
            TeletalkUrlHelper.extractSubdomainHost("  https://www.BACCP.teletalk.com.bd/baccp202610/  ")
        )
    }

    @Test
    fun handlesBareHostAndInvalidInputsSafely() {
        assertEquals(
            "minlandir.teletalk.com.bd",
            TeletalkUrlHelper.extractSubdomainHost("minlandir.teletalk.com.bd")
        )
        assertNull(TeletalkUrlHelper.extractSubdomainHost(null))
        assertNull(TeletalkUrlHelper.extractSubdomainHost("   "))
    }
}
