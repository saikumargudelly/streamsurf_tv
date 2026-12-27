package dev.veyra.tv.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackNavigationDeciderTest {

    private fun historyOf(vararg urls: String): List<HistoryEntry> =
        urls.mapIndexed { idx, url -> HistoryEntry(index = idx, url = url) }

    @Test
    fun overlayTakesPrecedenceOverEverything() {
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                isOverlayOpen = true,
                isToolbarVisible = true,
                isFullscreen = true,
                isErrorOverlayVisible = true,
                isInTvApp = true,
                history = historyOf("https://example.com", "https://example.com/page"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.DismissOverlay, decision)
    }

    @Test
    fun toolbarClosesBeforeFullscreenAndHistory() {
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                isToolbarVisible = true,
                isFullscreen = true,
                history = historyOf("https://example.com", "https://example.com/page"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.HideToolbar, decision)
    }

    @Test
    fun fullscreenExitsBeforeHistoryOnRegularSite() {
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                isFullscreen = true,
                isInTvApp = false,
                history = historyOf("https://example.com", "https://example.com/watch"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.ExitFullscreen, decision)
    }

    @Test
    fun errorOverlayExitsToHome() {
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                isErrorOverlayVisible = true,
                history = historyOf("https://example.com", "https://broken.test"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.ExitToHome, decision)
    }

    @Test
    fun tvAppDelegatesBackAndLongPressShowsToolbar() {
        val shortPress = BackNavigationDecider.decide(
            BackDecisionContext(
                isInTvApp = true,
                isLongPress = false,
                history = historyOf("https://example.com", "https://www.youtube.com/tv#/"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.DelegateToWebViewBackOrExit, shortPress)

        val longPress = BackNavigationDecider.decide(
            BackDecisionContext(
                isInTvApp = true,
                isLongPress = true,
                history = historyOf("https://example.com", "https://www.youtube.com/tv#/"),
                currentIndex = 1
            )
        )
        assertEquals(BackDecision.ShowToolbar, longPress)
    }

    @Test
    fun neverCrossesSessionStartIndexIntoEarlierSession() {
        val history = historyOf(
            "https://www.youtube.com/tv#/",
            "about:blank",
            "https://example.com/",
            "about:blank",
            "https://www.hotstar.com/in/home"
        )
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://www.hotstar.com/in/home",
                history = history,
                currentIndex = 4,
                sessionStartIndex = 4
            )
        )
        assertEquals(BackDecision.ExitToHome, decision)
    }

    @Test
    fun stepsBackWithinCurrentSessionThenExitsHome() {
        val history = historyOf(
            "https://old-session.example/",
            "about:blank",
            "https://example.com/",
            "https://www.iana.org/help/example-domains"
        )
        // From second page of new session -> back to entry page of new session
        val firstBack = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://www.iana.org/help/example-domains",
                history = history,
                currentIndex = 3,
                sessionStartIndex = 2
            )
        )
        assertEquals(BackDecision.GoBackTo(2, "https://example.com/"), firstBack)

        // From entry page of new session -> Home (does NOT reach about:blank or old-session.example)
        val secondBack = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://example.com/",
                history = history,
                currentIndex = 2,
                sessionStartIndex = 2
            )
        )
        assertEquals(BackDecision.ExitToHome, secondBack)
    }

    @Test
    fun skipsInitialRedirectStubsOnEntry() {
        val history = historyOf(
            "https://www.hotstar.com",
            "https://www.hotstar.com/in",
            "https://www.hotstar.com/in/onboarding/profile?ref=%2Fin"
        )
        val redirects = setOf(
            "https://www.hotstar.com/",
            "https://www.hotstar.com/in"
        )
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://www.hotstar.com/in/onboarding/profile?ref=%2Fin",
                history = history,
                currentIndex = 2,
                sessionStartIndex = 0,
                sessionRedirectUrls = redirects
            )
        )
        assertEquals(BackDecision.ExitToHome, decision)
    }

    @Test
    fun afterUserNavigationBackReturnsToSettledEntryNotRedirectStub() {
        val history = historyOf(
            "https://www.hotstar.com/in",
            "https://www.hotstar.com/in/onboarding/profile?ref=%2Fin",
            "https://www.hotstar.com/in/home"
        )
        val redirects = setOf("https://www.hotstar.com/in")

        // From /in/home -> back to settled entry /in/onboarding/profile
        val back1 = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://www.hotstar.com/in/home",
                history = history,
                currentIndex = 2,
                sessionStartIndex = 0,
                sessionRedirectUrls = redirects
            )
        )
        assertEquals(
            BackDecision.GoBackTo(1, "https://www.hotstar.com/in/onboarding/profile?ref=%2Fin"),
            back1
        )

        // From /in/onboarding/profile -> skip redirect stub /in -> Home
        val back2 = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://www.hotstar.com/in/onboarding/profile?ref=%2Fin",
                history = history,
                currentIndex = 1,
                sessionStartIndex = 0,
                sessionRedirectUrls = redirects
            )
        )
        assertEquals(BackDecision.ExitToHome, back2)
    }

    @Test
    fun skipsAuthTrapAndBlankEntries() {
        val history = historyOf(
            "https://site.example/",
            "about:blank",
            "https://accounts.google.com/signin",
            "https://site.example/dashboard"
        )
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://site.example/dashboard",
                history = history,
                currentIndex = 3,
                sessionStartIndex = 0,
                isAuthOrTrapUrl = { it.contains("accounts.google.com") }
            )
        )
        assertEquals(BackDecision.GoBackTo(0, "https://site.example/"), decision)
    }

    @Test
    fun skipsNormalizedDuplicateCurrentUrl() {
        val target = BackNavigationDecider.findBackTarget(
            history = historyOf(
                "https://example.com",
                "https://www.example.com/#/",
                "https://example.com/"
            ),
            currentIndex = 2,
            sessionStartIndex = 0,
            currentUrl = "https://example.com/"
        )
        assertNull(target)
    }

    @Test
    fun preservesDistinctSpaHashRoutes() {
        val target = BackNavigationDecider.findBackTarget(
            history = historyOf(
                "https://spa.example/#/home",
                "https://spa.example/#/watch?id=42"
            ),
            currentIndex = 1,
            sessionStartIndex = 0,
            currentUrl = "https://spa.example/#/watch?id=42"
        )
        assertEquals(HistoryEntry(0, "https://spa.example/#/home"), target)
    }

    @Test
    fun skipsAuthOnlySessionBackToHome() {
        val decision = BackNavigationDecider.decide(
            BackDecisionContext(
                currentUrl = "https://accounts.google.com/o/oauth2/auth",
                history = historyOf(
                    "https://previous.example/",
                    "about:blank",
                    "https://accounts.google.com/signin",
                    "https://accounts.google.com/o/oauth2/auth"
                ),
                currentIndex = 3,
                sessionStartIndex = 2,
                isAuthOrTrapUrl = { it.contains("accounts.google.com") }
            )
        )
        assertEquals(BackDecision.ExitToHome, decision)
    }
}
