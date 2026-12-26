package com.example.ui.screens.search

import com.example.core.network.UrlSecurity
import com.example.core.network.isBotChallengeResponse
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.CatalogPage
import com.example.domain.model.ProviderBlockReason
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONTokener
import java.net.URI

sealed interface CapturedPageResult {
    data class Parsed(val page: CatalogPage) : CapturedPageResult
    data object StillChallenged : CapturedPageResult
    data class Invalid(val message: String) : CapturedPageResult
}

/**
 * Política pura y comprobable de navegación, aislamiento y extracción segura
 * para la vista WebView de verificación humana ante retos anti-bot.
 */
object ProviderVerificationPolicy {
    private const val MAX_CAPTURED_HTML_BYTES = 6 * 1024 * 1024

    private val allowedChallengeHosts = setOf(
        "challenges.cloudflare.com",
        "static.cloudflareinsights.com",
        "www.google.com",
        "www.gstatic.com",
        "www.recaptcha.net",
        "hcaptcha.com",
        "assets.hcaptcha.com",
        "newassets.hcaptcha.com",
        "imgs.hcaptcha.com",
        "cdnjs.cloudflare.com",
        "cdn.jsdelivr.net",
        "fonts.googleapis.com",
        "fonts.gstatic.com",
    )

    fun shouldAutoOpenVerification(reason: ProviderBlockReason): Boolean =
        reason == ProviderBlockReason.CLOUDFLARE_CHALLENGE

    fun canVerifyInWebView(reason: ProviderBlockReason): Boolean =
        reason == ProviderBlockReason.CLOUDFLARE_CHALLENGE ||
            reason == ProviderBlockReason.WAF_OR_FORBIDDEN

    fun verificationUrlFor(provider: AnimeProviderId, filter: CatalogFilterQuery): String? {
        val raw = when (provider) {
            AnimeProviderId.ANIMEAV1 -> "${provider.baseUrl}/catalogo"
            AnimeProviderId.TIOANIME -> "${provider.baseUrl}/directorio"
            AnimeProviderId.MONOSCHINOS -> "${provider.baseUrl}/animes"
        }
        return UrlSecurity.validatePublicHttpsUrl(raw)
    }

    fun shouldAllowTopLevelNavigation(candidateUrl: String?, provider: AnimeProviderId): Boolean {
        val safeUrl = UrlSecurity.validatePublicHttpsUrl(candidateUrl) ?: return false
        val host = runCatching { URI(safeUrl).host }.getOrNull() ?: return false
        return provider.acceptsHost(host)
    }

    fun shouldAllowSubResource(candidateUrl: String?, provider: AnimeProviderId): Boolean {
        val raw = candidateUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (raw.startsWith("blob:", ignoreCase = true)) {
            val inner = raw.substring(5)
            return inner.startsWith("https://", ignoreCase = true) && shouldAllowSubResource(inner, provider)
        }
        val safeUrl = UrlSecurity.validatePublicHttpsUrl(raw) ?: return false
        val host = safeUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        if (provider.acceptsHost(host)) return true
        if (host in allowedChallengeHosts) return true
        return host.endsWith(".cloudflare.com") || host.endsWith(".hcaptcha.com")
    }

    fun decodeEvaluateJavascriptString(rawResult: String?): String? {
        val trimmed = rawResult?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
        if (trimmed.length > MAX_CAPTURED_HTML_BYTES + 1024) return null
        return runCatching {
            val parsed = JSONTokener(trimmed).nextValue()
            parsed as? String
        }.getOrNull()
    }

    fun parseCapturedPage(
        provider: AnimeProviderId,
        html: String,
        page: Int,
        filter: CatalogFilterQuery,
    ): CapturedPageResult {
        if (html.isBlank()) {
            return CapturedPageResult.Invalid("La página aún no termina de cargar.")
        }
        if (html.toByteArray(Charsets.UTF_8).size > MAX_CAPTURED_HTML_BYTES) {
            return CapturedPageResult.Invalid("La respuesta excede el límite de tamaño permitido.")
        }
        if (isBotChallengeResponse(statusCode = 200, body = html, cfMitigated = null)) {
            return CapturedPageResult.StillChallenged
        }
        return CapturedPageResult.Invalid(
            "La extracción directa tras verificar aún no está disponible para ${provider.displayName}. Puedes reintentar en la app.",
        )
    }
}
