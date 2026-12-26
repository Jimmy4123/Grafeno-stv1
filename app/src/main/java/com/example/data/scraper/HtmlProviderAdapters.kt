package com.example.data.scraper

import android.util.Base64
import com.example.core.concurrency.AppDispatchers
import com.example.core.network.AnimeAv1HttpClient
import com.example.core.network.ScraperException
import com.example.core.network.UrlSecurity
import com.example.domain.model.AnimeDetail
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.AudioTrackType
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.CatalogPage
import com.example.domain.model.EpisodeSources
import com.example.domain.model.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

class TioAnimeProviderAdapter(
    private val httpClient: AnimeAv1HttpClient,
) : AnimeProviderAdapter {
    override val providerId = AnimeProviderId.TIOANIME

    override suspend fun fetchCatalog(filter: CatalogFilterQuery, bypassCache: Boolean): CatalogPage {
        val isSearch = filter.query.isNotBlank()
        val op = if (isSearch) "search" else "catalog"
        val path = if (isSearch) {
            "/directorio?q=${ProviderHtmlSupport.encoded(filter.query.trim())}"
        } else {
            buildString {
                append("/directorio?p=${filter.page.coerceAtLeast(1)}")
                filter.genre.querySlug?.let { append("&genero%5B%5D=${ProviderHtmlSupport.encoded(it)}") }
            }
        }
        val targetUrl = ProviderHtmlSupport.pageUrl(providerId, path)
        return try {
            val result = ProviderHtmlSupport.fetchPageResult(
                httpClient = httpClient,
                provider = providerId,
                url = targetUrl,
                bypassCache = bypassCache,
            )
            val parsed = withContext(AppDispatchers.compute) {
                val page = TioAnimeParser.parseCatalog(result.body, providerId, filter.page)
                if (isSearch) ProviderHtmlSupport.singlePage(page) else page
            }
            TioAnimeLogger.i(
                op,
                mapOf(
                    "url" to targetUrl,
                    "finalUrl" to result.finalUrl,
                    "redirected" to (result.finalUrl != targetUrl),
                    "status" to result.statusCode,
                    "latencyMs" to result.latencyMs,
                    "items" to parsed.items.size,
                    "totalPages" to parsed.pagination.totalPages,
                    "validation" to if (parsed.items.isNotEmpty()) "ok" else "empty",
                ),
            )
            parsed
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            TioAnimeLogger.w(
                op,
                mapOf(
                    "url" to targetUrl,
                    "validation" to "failed",
                    "reason" to (t.message ?: t::class.java.simpleName),
                ),
            )
            throw t
        }
    }

    override suspend fun fetchAnimeDetail(canonicalUrl: String, bypassCache: Boolean): AnimeDetail {
        val safeUrl = ProviderHtmlSupport.canonicalAnimeUrl(providerId, canonicalUrl)
            ?: throw ScraperException.Network("URL canónica inválida para TioAnime.")
        return try {
            val result = ProviderHtmlSupport.fetchPageResult(
                httpClient = httpClient,
                provider = providerId,
                url = safeUrl,
                bypassCache = bypassCache,
            )
            val detail = withContext(AppDispatchers.compute) {
                TioAnimeParser.parseDetail(result.body, safeUrl, providerId)
            }
            TioAnimeLogger.i(
                "detail",
                mapOf(
                    "url" to safeUrl,
                    "finalUrl" to result.finalUrl,
                    "redirected" to (result.finalUrl != safeUrl),
                    "status" to result.statusCode,
                    "latencyMs" to result.latencyMs,
                    "category" to detail.categoryName,
                    "posterUrl" to detail.posterUrl,
                    "episodes" to detail.episodes.size,
                    "genres" to detail.genres.size,
                    "validation" to if (detail.posterUrl.isNotBlank()) "poster_ok" else "poster_missing",
                ),
            )
            detail
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            TioAnimeLogger.w(
                "detail",
                mapOf(
                    "url" to safeUrl,
                    "validation" to "failed",
                    "reason" to (t.message ?: t::class.java.simpleName),
                ),
            )
            throw t
        }
    }

    override suspend fun fetchEpisodeSources(
        canonicalUrl: String,
        bypassCache: Boolean,
        options: ProviderEpisodeOptions,
    ): EpisodeSources {
        val safeUrl = ProviderHtmlSupport.canonicalEpisodeUrl(providerId, canonicalUrl)
            ?: throw ScraperException.Network("URL canónica de episodio inválida para TioAnime.")
        return try {
            val result = ProviderHtmlSupport.fetchPageResult(
                httpClient = httpClient,
                provider = providerId,
                url = safeUrl,
                bypassCache = bypassCache,
            )
            val extracted = withContext(AppDispatchers.compute) {
                TioAnimeParser.parseEpisodeVideos(result.body, providerId.baseUrl)
            }
            val filteredSources = sources(extracted).filtered(options)
            val serverCount = filteredSources.subEmbeds.size + filteredSources.dubEmbeds.size
            TioAnimeLogger.i(
                "episode_sources",
                mapOf(
                    "url" to safeUrl,
                    "finalUrl" to result.finalUrl,
                    "redirected" to (result.finalUrl != safeUrl),
                    "status" to result.statusCode,
                    "latencyMs" to result.latencyMs,
                    "serversRaw" to extracted.size,
                    "servers" to serverCount,
                    "validation" to if (serverCount > 0) "ok" else "no_servers",
                ),
            )
            filteredSources
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            TioAnimeLogger.w(
                "episode_sources",
                mapOf(
                    "url" to safeUrl,
                    "validation" to "failed",
                    "reason" to (t.message ?: t::class.java.simpleName),
                ),
            )
            throw t
        }
    }
}

class MonosChinosProviderAdapter(
    private val httpClient: AnimeAv1HttpClient,
) : AnimeProviderAdapter {
    override val providerId = AnimeProviderId.MONOSCHINOS
    private val animePath = Regex("""/anime/[a-z0-9-]+/?$""", RegexOption.IGNORE_CASE)
    private val episodePath = Regex("""/ver/[a-z0-9-]*episodio-\d+/?$""", RegexOption.IGNORE_CASE)

    override suspend fun fetchCatalog(filter: CatalogFilterQuery, bypassCache: Boolean): CatalogPage {
        val path = if (filter.query.isNotBlank()) {
            "/buscar?q=${ProviderHtmlSupport.encoded(filter.query.trim())}"
        } else {
            buildString {
                append("/animes?p=${filter.page.coerceAtLeast(1)}")
                filter.genre.querySlug?.let { append("&genero=${ProviderHtmlSupport.encoded(it)}") }
            }
        }
        val html = ProviderHtmlSupport.fetchPage(
            httpClient,
            providerId,
            ProviderHtmlSupport.pageUrl(providerId, path),
            bypassCache = bypassCache,
        )
        val page = ProviderHtmlSupport.listPage(providerId, html, filter.page, animePath)
        return if (filter.query.isNotBlank()) ProviderHtmlSupport.singlePage(page) else page
    }

    override suspend fun fetchAnimeDetail(canonicalUrl: String, bypassCache: Boolean): AnimeDetail {
        val safeUrl = ProviderHtmlSupport.canonicalAnimeUrl(providerId, canonicalUrl)
            ?: throw ScraperException.Network("URL canónica inválida para MonosChinos.")
        val html = ProviderHtmlSupport.fetchPage(httpClient, providerId, safeUrl, bypassCache = bypassCache)
        return ProviderHtmlSupport.detailFromEpisodeAnchors(
            providerId,
            html,
            safeUrl,
            episodePath,
        ) { slug, number -> "${providerId.baseUrl}/ver/$slug-episodio-$number" }
    }

    override suspend fun fetchEpisodeSources(
        canonicalUrl: String,
        bypassCache: Boolean,
        options: ProviderEpisodeOptions,
    ): EpisodeSources {
        val safeUrl = ProviderHtmlSupport.canonicalEpisodeUrl(providerId, canonicalUrl)
            ?: throw ScraperException.Network("URL canónica de episodio inválida para MonosChinos.")
        val html = ProviderHtmlSupport.fetchPage(httpClient, providerId, safeUrl, bypassCache = bypassCache)
        val found = ProviderHtmlSupport.anchors(html).mapNotNull { anchor ->
            val classes = ProviderHtmlSupport.attribute(anchor.attributes, "class").orEmpty()
            if (!classes.split(Regex("""\s+""")).contains("play-video")) return@mapNotNull null
            val server = ProviderHtmlSupport.text(anchor.innerHtml).ifBlank { "Unknown" }
            if ((!options.includeMega && server.contains("mega", true)) ||
                options.excludeServers.any { server.contains(it, true) }
            ) return@mapNotNull null
            val encoded = ProviderHtmlSupport.attribute(anchor.attributes, "data-player") ?: return@mapNotNull null
            val decoded = runCatching {
                Base64.decode(encoded, Base64.DEFAULT).toString(Charsets.UTF_8)
            }.getOrNull() ?: return@mapNotNull null
            val safe = UrlSecurity.resolvePublicHttpsUrl(decoded, providerId.baseUrl) ?: return@mapNotNull null
            VideoSource(server = server, url = safe, audioType = AudioTrackType.SUB)
        }
        return sources(found.distinctBy(VideoSource::url))
    }
}

internal fun sources(links: List<VideoSource>): EpisodeSources {
    val unique = links.filter { UrlSecurity.validatePublicHttpsUrl(it.url) != null }
        .distinctBy { "${it.audioType.name}|${it.isDownload}|${it.url}" }
    return EpisodeSources(
        subEmbeds = unique.filter { !it.isDownload && it.audioType == AudioTrackType.SUB },
        dubEmbeds = unique.filter { !it.isDownload && it.audioType == AudioTrackType.DUB },
        subDownloads = unique.filter { it.isDownload && it.audioType == AudioTrackType.SUB },
        dubDownloads = unique.filter { it.isDownload && it.audioType == AudioTrackType.DUB },
    )
}
