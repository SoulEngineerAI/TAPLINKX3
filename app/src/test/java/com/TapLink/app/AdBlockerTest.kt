package com.TapLinkX3.app

import com.TapLinkX3.app.AdBlocker.Tap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdBlockerTest {
    @Before
    fun setUp() {
        AdBlocker.setDomainsForTest(setOf("doubleclick.net", "usrpubtrck.com", "ads.example.org"))
    }

    @Test
    fun listedHostMatchesParentDomainsButNotBareTld() {
        assertTrue(AdBlocker.isListedHost("doubleclick.net"))
        assertTrue(AdBlocker.isListedHost("stats.g.doubleclick.net"))
        assertTrue(AdBlocker.isListedHost("ADS.EXAMPLE.ORG"))
        assertFalse(AdBlocker.isListedHost("example.org"))
        assertFalse(AdBlocker.isListedHost("net"))
        assertFalse(AdBlocker.isListedHost(null))
    }

    @Test
    fun siteIsTheRegistrableDomain() {
        assertEquals("example.com", AdBlocker.site("a.b.example.com"))
        assertEquals("example.co.uk", AdBlocker.site("www.example.co.uk"))
        assertEquals("example.com", AdBlocker.site("example.com"))
    }

    @Test
    fun crossSiteJumpWithoutATapIsBlocked() {
        // The anisnatch.to case: the page sends the window to an Amazon ad on its own.
        assertTrue(
                AdBlocker.shouldBlockNavigation(
                        "https://anisnatch.to/watch/1",
                        "https://www.amazon.com/stores/page/X",
                        isServerRedirect = false,
                        lastTap = Tap.Other
                )
        )
    }

    @Test
    fun listedDomainIsAlwaysBlockedEvenWhenTappedOrRedirected() {
        val target = "https://usrpubtrck.com/click?id=1"
        assertTrue(AdBlocker.shouldBlockNavigation("https://a.com/", target, true, Tap.Link(target)))
    }

    @Test
    fun userNavigationIsAllowed() {
        // Same site, tapped link, form button, server redirect, sign-in, leaving local content.
        assertFalse(AdBlocker.shouldBlockNavigation("https://a.com/x", "https://www.a.com/y", false, Tap.Other))
        assertFalse(
                AdBlocker.shouldBlockNavigation(
                        "https://a.com/", "https://b.com/page", false, Tap.Link("https://www.b.com/page")
                )
        )
        assertFalse(AdBlocker.shouldBlockNavigation("https://a.com/", "https://b.com/", false, Tap.Form))
        assertFalse(AdBlocker.shouldBlockNavigation("https://a.com/", "https://b.com/", true, Tap.Other))
        assertFalse(
                AdBlocker.shouldBlockNavigation(
                        "https://a.com/", "https://accounts.google.com/o/oauth2", false, Tap.Other
                )
        )
        assertFalse(
                AdBlocker.shouldBlockNavigation(
                        "file:///android_asset/AR_Dashboard_Landscape_Sidebar.html",
                        "https://b.com/",
                        false,
                        Tap.Other
                )
        )
    }

    @Test
    fun tappingOneLinkDoesNotLetAnotherSiteOpen() {
        // Click-jacking: the tap was on a link to b.com but the page navigates to c.com.
        assertTrue(
                AdBlocker.shouldBlockNavigation(
                        "https://a.com/", "https://c.com/", false, Tap.Link("https://b.com/")
                )
        )
    }

    @Test
    fun popupRules() {
        assertTrue(AdBlocker.shouldBlockPopup("https://a.com/", "https://c.com/", Tap.Other))
        assertTrue(AdBlocker.shouldBlockPopup("https://a.com/", "https://doubleclick.net/x", Tap.Form))
        assertFalse(AdBlocker.shouldBlockPopup("https://a.com/", "https://cdn.a.com/x", Tap.Other))
        assertFalse(AdBlocker.shouldBlockPopup("https://a.com/", "https://b.com/", Tap.Link("https://b.com/")))
        assertFalse(AdBlocker.shouldBlockPopup("https://a.com/", "https://appleid.apple.com/auth", Tap.Other))
    }

    @Test
    fun learnedTriggerFormatsApplyOnTheirSiteThenEverywhereAfterTwoSites() {
        val formats = mapOf("div.pop-layer" to setOf("anisnatch.to"), "#clickjack" to setOf("a.com", "b.com"))
        assertEquals(listOf("div.pop-layer", "#clickjack"), AdBlocker.formatsFor(formats, "www.anisnatch.to"))
        assertEquals(listOf("#clickjack"), AdBlocker.formatsFor(formats, "c.com"))
    }

    @Test
    fun adUrlChecksTheListedDomain() {
        assertTrue(AdBlocker.isAdUrl("https://x.doubleclick.net/pixel.gif"))
        assertFalse(AdBlocker.isAdUrl("https://example.org/"))
        assertFalse(AdBlocker.isAdUrl("javascript:void(0)"))
    }
}
