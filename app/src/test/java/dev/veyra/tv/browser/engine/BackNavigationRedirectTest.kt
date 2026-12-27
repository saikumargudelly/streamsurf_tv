package dev.veyra.tv.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class BackNavigationRedirectTest {

    private fun historyOf(vararg urls: String): List<HistoryEntry> =
        urls.mapIndexed { idx, url -> HistoryEntry(index = idx, url = url) }

    @Test
    fun c8_doesNotSkipRedirectUrlWhenVisitedIntentionallyLaterInSession() {
        // Entry A (index 0) redirected to B (index 1, e.g. signin).
        // Later in the same session, user intentionally visits A (index 2), then clicks into C (index 3).
        val history = historyOf(
            "https://site.example/home",
            "https://accounts.google.com/signin",
            "https://site.example/home",
            "https://site.example/article"
        )
        val target = BackNavigationDecider.findBackTarget(
            history = history,
            currentIndex = 3,
            sessionStartIndex = 0,
            currentUrl = "https://site.example/article",
            sessionRedirectUrls = setOf("https://site.example/home"),
            isAuthOrTrapUrl = { it.contains("accounts.google.com") }
        )
        assertEquals(HistoryEntry(2, "https://site.example/home"), target)
    }

    @Test
    fun c8_redirectIndicesOnlySkipTheRedirectStubOccurrence() {
        val history = historyOf(
            "https://site.example/home",
            "https://accounts.google.com/signin",
            "https://site.example/home",
            "https://site.example/article"
        )
        // From article (3) -> intentional revisit of /home (2) is NOT skipped
        val backFromArticle = BackNavigationDecider.findBackTarget(
            history = history,
            currentIndex = 3,
            sessionStartIndex = 0,
            currentUrl = "https://site.example/article",
            sessionRedirectIndices = setOf(0),
            isAuthOrTrapUrl = { it.contains("accounts.google.com") }
        )
        assertEquals(HistoryEntry(2, "https://site.example/home"), backFromArticle)

        // From intentional /home (2) -> skip signin (1, auth) and redirect stub (0) -> null (Home)
        val backFromHome = BackNavigationDecider.findBackTarget(
            history = history,
            currentIndex = 2,
            sessionStartIndex = 0,
            currentUrl = "https://site.example/home",
            sessionRedirectIndices = setOf(0),
            isAuthOrTrapUrl = { it.contains("accounts.google.com") }
        )
        assertEquals(null, backFromHome)
    }
}
