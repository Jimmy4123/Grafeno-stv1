package com.example.ui.screens.search

import com.example.domain.model.AnimeGenreFilter
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.ProviderBlockReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderVerificationPolicyTest {

    @Test
    fun topLevelNavigationAllowsOnlyProviderHttpsDomains() {
        assertTrue(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("https://monoschinos.st/animes", AnimeProviderId.MONOSCHINOS))
        assertTrue(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("https://www.monoschinos.st/animes", AnimeProviderId.MONOSCHINOS))
        assertFalse(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("http://monoschinos.st/animes", AnimeProviderId.MONOSCHINOS))
        assertFalse(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("javascript:alert(1)", AnimeProviderId.MONOSCHINOS))
        assertFalse(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("https://evil.example/animes", AnimeProviderId.MONOSCHINOS))
        assertFalse(ProviderVerificationPolicy.shouldAllowTopLevelNavigation("https://127.0.0.1/animes", AnimeProviderId.MONOSCHINOS))
    }

    @Test
    fun subResourcesAllowChallengeWidgetsAndRejectUnsafeUrls() {
        assertTrue(ProviderVerificationPolicy.shouldAllowSubResource("https://challenges.cloudflare.com/turnstile/v0/api.js", AnimeProviderId.TIOANIME))
        assertTrue(ProviderVerificationPolicy.shouldAllowSubResource("https://tioanime.com/assets/poster.jpg", AnimeProviderId.TIOANIME))
        assertTrue(ProviderVerificationPolicy.shouldAllowSubResource("https://newassets.hcaptcha.com/captcha.js", AnimeProviderId.TIOANIME))
        assertFalse(ProviderVerificationPolicy.shouldAllowSubResource("http://challenges.cloudflare.com/turnstile.js", AnimeProviderId.TIOANIME))
        assertFalse(ProviderVerificationPolicy.shouldAllowSubResource("https://tracker.untrusted.example/x.js", AnimeProviderId.TIOANIME))
        assertFalse(ProviderVerificationPolicy.shouldAllowSubResource("https://169.254.169.254/latest/meta-data", AnimeProviderId.TIOANIME))
        assertTrue(ProviderVerificationPolicy.shouldAllowSubResource("blob:https://challenges.cloudflare.com/abc-123", AnimeProviderId.TIOANIME))
        assertTrue(ProviderVerificationPolicy.shouldAllowSubResource("blob:https://tioanime.com/worker-1", AnimeProviderId.TIOANIME))
        assertFalse(ProviderVerificationPolicy.shouldAllowSubResource("blob:https://evil.example/worker-1", AnimeProviderId.TIOANIME))
        assertFalse(ProviderVerificationPolicy.shouldAllowSubResource("blob:http://tioanime.com/worker-1", AnimeProviderId.TIOANIME))
    }

    @Test
    fun autoOpenTriggersOnlyForAntiBotChallenge() {
        assertTrue(ProviderVerificationPolicy.shouldAutoOpenVerification(ProviderBlockReason.CLOUDFLARE_CHALLENGE))
        assertFalse(ProviderVerificationPolicy.shouldAutoOpenVerification(ProviderBlockReason.WAF_OR_FORBIDDEN))
        assertFalse(ProviderVerificationPolicy.shouldAutoOpenVerification(ProviderBlockReason.RATE_LIMITED))
        assertFalse(ProviderVerificationPolicy.shouldAutoOpenVerification(ProviderBlockReason.SCHEMA_MISMATCH))

        assertTrue(ProviderVerificationPolicy.canVerifyInWebView(ProviderBlockReason.CLOUDFLARE_CHALLENGE))
        assertTrue(ProviderVerificationPolicy.canVerifyInWebView(ProviderBlockReason.WAF_OR_FORBIDDEN))
        assertFalse(ProviderVerificationPolicy.canVerifyInWebView(ProviderBlockReason.RATE_LIMITED))
    }

    @Test
    fun verificationUrlAlwaysPointsToHtmlCatalogPage() {
        val url = ProviderVerificationPolicy.verificationUrlFor(
            provider = AnimeProviderId.TIOANIME,
            filter = CatalogFilterQuery(query = "naruto", genre = AnimeGenreFilter.ACTION),
        )
        assertEquals("https://tioanime.com/directorio", url)
        assertFalse(url.orEmpty().contains("/ajax/"))
    }

    @Test
    fun decodeEvaluateJavascriptStringUnescapesJsonHtmlSafely() {
        val decoded = ProviderVerificationPolicy.decodeEvaluateJavascriptString(
            "\"<html><body><div class=\\\"catalog\\\"></div></body></html>\"",
        )
        assertEquals("<html><body><div class=\"catalog\"></div></body></html>", decoded)
        assertNull(ProviderVerificationPolicy.decodeEvaluateJavascriptString("null"))
        assertNull(ProviderVerificationPolicy.decodeEvaluateJavascriptString(""))
    }

    @Test
    fun parseCapturedPageDetectsChallengeAndReturnsInvalidForUnsupportedDirectExtraction() {
        val stillChallenged = ProviderVerificationPolicy.parseCapturedPage(
            provider = AnimeProviderId.TIOANIME,
            html = "<html><title>Just a moment...</title><body>cloudflare _cf_chl_opt</body></html>",
            page = 1,
            filter = CatalogFilterQuery(),
        )
        assertTrue(stillChallenged is CapturedPageResult.StillChallenged)

        val nonChallenged = ProviderVerificationPolicy.parseCapturedPage(
            provider = AnimeProviderId.TIOANIME,
            html = "<html><body><h1>Catalogo</h1></body></html>",
            page = 1,
            filter = CatalogFilterQuery(),
        )
        assertTrue(nonChallenged is CapturedPageResult.Invalid)
    }
}
