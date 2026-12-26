package com.example.data.scraper

import com.example.core.network.ScraperException
import com.example.core.network.UrlSecurity
import com.example.domain.model.AnimeCategory
import com.example.domain.model.AnimeDetail
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.AnimeSummary
import com.example.domain.model.AudioTrackType
import com.example.domain.model.CatalogPage
import com.example.domain.model.EpisodeItem
import com.example.domain.model.PaginationInfo
import com.example.domain.model.VideoSource
import org.json.JSONArray
import java.net.URI

/**
 * Parser específico para la estructura HTML y variables JS embebidas de TioAnime.
 * Aísla la extracción principal de header/nav/footer/formularios/relacionados
 * para evitar contaminación de portadas y clasificaciones.
 */
internal object TioAnimeParser {
    private val animePathRegex = Regex("""/anime/[a-z0-9-]+/?$""", RegexOption.IGNORE_CASE)
    private val episodePathRegex = Regex("""/ver/[a-z0-9_-]+-\d+/?$""", RegexOption.IGNORE_CASE)
    private val articleCardRegex = Regex(
        """<article\b([^>]*)>(.*?)</article\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val figureRegex = Regex(
        """<figure\b[^>]*>(.*?)</figure\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val thumbDivRegex = Regex(
        """<div\b[^>]*class\s*=\s*["'][^"']*\bthumb\b[^"']*["'][^>]*>(.*?)</div\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val imgTagRegex = Regex("""<img\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val spanTypeRegex = Regex(
        """<(?:span|div|a)\b([^>]*class\s*=\s*["'][^"']*anime-type[^"']*["'][^>]*)>(.*?)</(?:span|div|a)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val animeTypeClassRegex = Regex("""anime-type[-_]([a-z]+)""", RegexOption.IGNORE_CASE)
    private val metaStripNoiseRegex = Regex(
        """<(?:header|nav|footer|aside|select|form|noscript)\b[^>]*>.*?</(?:header|nav|footer|aside|select|form|noscript)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val h3TitleRegex = Regex(
        """<h3\b[^>]*>(.*?)</h3\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val h1Regex = Regex(
        """<h1\b[^>]*>(.*?)</h1\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val sinopsisRegex = Regex(
        """<(?:p|div)\b[^>]*class\s*=\s*["'][^"']*(?:sinopsis|description|desc)[^"']*["'][^>]*>(.*?)</(?:p|div)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val genresBlockRegex = Regex(
        """<(?:p|div|ul)\b[^>]*class\s*=\s*["'][^"']*genres?[^"']*["'][^>]*>(.*?)</(?:p|div|ul)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val statusRegex = Regex(
        """<(?:a|span|div)\b[^>]*class\s*=\s*["'][^"']*(?:status|estado)[^"']*["'][^>]*>(.*?)</(?:a|span|div)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val yearSpanRegex = Regex(
        """<(?:span|div|time|a)\b[^>]*class\s*=\s*["'][^"']*(?:year|anio|date|meta)[^"']*["'][^>]*>(.*?)</(?:span|div|time|a)\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val yearValueRegex = Regex("""\b(19\d{2}|20[0-3]\d)\b""")
    private val portadaIdRegex = Regex("""/portadas/(\d{1,12})\.""", RegexOption.IGNORE_CASE)
    private val paginationPageRegex = Regex("""[?&]p=(\d+)""", RegexOption.IGNORE_CASE)
    private val paginationUlRegex = Regex(
        """<ul\b[^>]*class\s*=\s*["'][^"']*pagination[^"']*["'][^>]*>(.*?)</ul\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val slugSafeRegex = Regex("""^[a-zA-Z0-9][a-zA-Z0-9_-]{0,160}$""")
    private val siteTitleSuffixRegex = Regex("""\s*[—–\-|]\s*tioanime(?:\.com)?\s*$""", RegexOption.IGNORE_CASE)
    private val animeInfoDeclRegex = Regex("""\banime_info\s*=\s*\[""", RegexOption.IGNORE_CASE)
    private val episodesDeclRegex = Regex("""\b(?:var\s+|let\s+|const\s+)?episodes\s*=\s*\[""", RegexOption.IGNORE_CASE)
    private val videosDeclRegex = Regex("""\b(?:var\s+|let\s+|const\s+)?videos\s*=\s*\[""", RegexOption.IGNORE_CASE)
    private val relatedSplitRegex = Regex(
        """<(?:section|div)\b[^>]*class\s*=\s*["'][^"']*(?:related|recomend|episodes-list|list-animes|comment)[^"']*["']""",
        RegexOption.IGNORE_CASE,
    )
    private val playerContainerRegex = Regex(
        """<(?:div|section)\b[^>]*class\s*=\s*["'][^"']*(?:video|player|embed)[^"']*["'][^>]*>([\s\S]*?)""",
        RegexOption.IGNORE_CASE,
    )
    private val iframeSrcRegex = Regex("""<iframe\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val typeQueryRegex = Regex("""(?:type(?:\[\]|%5B%5D)?)=(\d+)""", RegexOption.IGNORE_CASE)

    private val rejectedPosterTokens = listOf(
        "/assets/img/logo",
        "/assets/logo",
        "/img/logo",
        "/images/logo",
        "/logo.",
        "/logo-",
        "/logo_",
        "logo-dark",
        "logo-white",
        "logo-light",
        "site-logo",
        "favicon",
        "apple-touch-icon",
        "og-default",
        "og_default",
        "share-default",
        "placeholder",
        "blank.gif",
        "loading.gif",
        "no-image",
        "noimage",
        "default-cover",
        "default_cover",
        "/icons/",
        "/avatars/",
    )

    private val bannerPathTokens = listOf(
        "/uploads/fondos/",
        "/fondos/",
        "/fondo/",
        "/backdrops/",
        "/backdrop/",
        "/banners/",
        "/banner/",
        "/headers/",
    )

    private val rejectedImageExtensions = listOf(".svg", ".ico", ".css", ".js", ".html", ".htm", ".xml")

    data class AnimeInfo(
        val id: String?,
        val slug: String?,
        val title: String?,
    )

    fun isRejectedPosterOrIconUrl(rawUrl: String?): Boolean {
        val safe = UrlSecurity.validatePublicHttpsUrl(rawUrl) ?: return true
        val parsed = runCatching { URI(safe) }.getOrNull() ?: return true
        val pathLower = parsed.rawPath.orEmpty().lowercase()
        if (pathLower.isBlank() || pathLower == "/") return true
        if (rejectedImageExtensions.any { pathLower.endsWith(it) }) return true
        if (rejectedPosterTokens.any { pathLower.contains(it) }) return true
        return false
    }

    fun isLikelyBannerUrl(rawUrl: String?): Boolean {
        val safe = UrlSecurity.validatePublicHttpsUrl(rawUrl) ?: return false
        val pathLower = runCatching { URI(safe).rawPath.orEmpty().lowercase() }.getOrDefault("")
        return bannerPathTokens.any { pathLower.contains(it) }
    }

    fun isValidPosterUrl(rawUrl: String?): Boolean =
        !isRejectedPosterOrIconUrl(rawUrl) && !isLikelyBannerUrl(rawUrl)

    fun parseCatalog(
        html: String,
        provider: AnimeProviderId = AnimeProviderId.TIOANIME,
        page: Int,
    ): CatalogPage {
        val cleanBody = metaStripNoiseRegex.replace(html, " ")
        val cardSummaries = articleCardRegex.findAll(cleanBody).mapNotNull { match ->
            val cardAttrs = match.groupValues[1]
            val cardClasses = ProviderHtmlSupport.attribute(cardAttrs, "class").orEmpty().lowercase()
            if (cardClasses.contains("anime-single")) return@mapNotNull null
            val cardInner = match.groupValues[2]
            parseCard(provider, cardAttrs, cardInner)
        }.toList()

        val items = (if (cardSummaries.isNotEmpty()) {
            cardSummaries
        } else {
            ProviderHtmlSupport.anchors(cleanBody).mapNotNull { anchor ->
                val href = ProviderHtmlSupport.attribute(anchor.attributes, "href") ?: return@mapNotNull null
                val pathOnly = href.substringBefore('?').substringBefore('#')
                if (!animePathRegex.containsMatchIn(pathOnly)) return@mapNotNull null
                val url = ProviderHtmlSupport.canonicalAnimeUrl(provider, href) ?: return@mapNotNull null
                val poster = extractPosterFromScope(anchor.innerHtml, provider.baseUrl)
                val title = ProviderHtmlSupport.firstHeading(anchor.innerHtml)
                    ?: ProviderHtmlSupport.attribute(anchor.attributes, "title")
                    ?: firstImageAlt(anchor.innerHtml)
                    ?: ProviderHtmlSupport.text(anchor.innerHtml).takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                val category = extractCategoryFromScope("${anchor.attributes} ${anchor.innerHtml}")
                    ?: AnimeCategory.TV_ANIME
                val id = extractId(anchor.attributes, poster) ?: url.hashCode().toString()
                AnimeSummary(
                    id = id,
                    slug = url.substringAfterLast('/'),
                    title = title,
                    synopsis = "",
                    categoryId = category.categoryId,
                    categoryName = category.label,
                    malId = null,
                    posterUrl = poster,
                    providerId = provider,
                    canonicalUrl = url,
                )
            }
        }).distinctBy { it.canonicalUrl }

        val current = page.coerceAtLeast(1)
        val totalPages = parseTotalPages(html, current, items.size)
        return CatalogPage(
            items = items,
            pagination = PaginationInfo(
                currentPage = current,
                recordsPerPage = 20,
                totalPages = totalPages,
                totalRecords = items.size,
            ),
        )
    }

    private fun parseCard(
        provider: AnimeProviderId,
        cardAttrs: String,
        cardInner: String,
    ): AnimeSummary? {
        val anchor = ProviderHtmlSupport.anchors(cardInner).firstOrNull { a ->
            val href = ProviderHtmlSupport.attribute(a.attributes, "href") ?: return@firstOrNull false
            animePathRegex.containsMatchIn(href.substringBefore('?').substringBefore('#'))
        } ?: return null

        val href = ProviderHtmlSupport.attribute(anchor.attributes, "href") ?: return null
        val url = ProviderHtmlSupport.canonicalAnimeUrl(provider, href) ?: return null
        val poster = extractPosterFromScope(cardInner, provider.baseUrl)
        val title = h3TitleRegex.find(cardInner)?.groupValues?.getOrNull(1)
            ?.let(ProviderHtmlSupport::text)?.takeIf(String::isNotBlank)
            ?: ProviderHtmlSupport.firstHeading(cardInner)
            ?: ProviderHtmlSupport.attribute(anchor.attributes, "title")
            ?: firstImageAlt(cardInner)
            ?: ProviderHtmlSupport.text(anchor.innerHtml).takeIf(String::isNotBlank)
            ?: return null
        val category = extractCategoryFromScope("$cardAttrs $cardInner") ?: AnimeCategory.TV_ANIME
        val id = extractId("$cardAttrs ${anchor.attributes}", poster) ?: url.hashCode().toString()
        val year = yearSpanRegex.find(cardInner)?.groupValues?.getOrNull(1)
            ?.let { yearValueRegex.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        return AnimeSummary(
            id = id,
            slug = url.substringAfterLast('/'),
            title = title,
            synopsis = "",
            categoryId = category.categoryId,
            categoryName = category.label,
            malId = null,
            posterUrl = poster,
            year = year,
            providerId = provider,
            canonicalUrl = url,
        )
    }

    private fun parseTotalPages(html: String, currentPage: Int, itemCount: Int): Int {
        val paginationBlock = paginationUlRegex.find(html)?.groupValues?.getOrNull(1)
        if (paginationBlock != null) {
            val maxPage = paginationPageRegex.findAll(paginationBlock)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
            if (maxPage != null && maxPage >= currentPage) return maxPage
            if (maxPage != null) return maxOf(maxPage, currentPage)
        }
        return if (itemCount >= 20) currentPage + 1 else currentPage
    }

    fun parseDetail(
        html: String,
        canonicalUrl: String,
        provider: AnimeProviderId = AnimeProviderId.TIOANIME,
    ): AnimeDetail {
        val cleanUrl = ProviderHtmlSupport.canonicalAnimeUrl(provider, canonicalUrl)
            ?: throw ScraperException.Network("URL canónica inválida para TioAnime.")
        val urlSlug = cleanUrl.substringAfterLast('/')

        val animeInfo = parseAnimeInfo(html)
        val mainSection = extractMainDetailSection(html)
        val metadataScope = isolatePrimaryMetadata(mainSection)

        val title = h1Regex.find(metadataScope)?.groupValues?.getOrNull(1)
            ?.let(ProviderHtmlSupport::text)?.takeIf(String::isNotBlank)
            ?: animeInfo.title?.takeIf(String::isNotBlank)
            ?: h1Regex.find(html)?.groupValues?.getOrNull(1)
                ?.let(ProviderHtmlSupport::text)?.takeIf(String::isNotBlank)
            ?: ProviderHtmlSupport.metaContent(html, "og:title")
                ?.replace(siteTitleSuffixRegex, "")?.trim()?.takeIf(String::isNotBlank)
            ?: urlSlug.replace('-', ' ').replaceFirstChar(Char::uppercase)

        val synopsis = sinopsisRegex.find(metadataScope)?.groupValues?.getOrNull(1)
            ?.let(ProviderHtmlSupport::text)?.takeIf(String::isNotBlank)
            ?: sinopsisRegex.find(mainSection)?.groupValues?.getOrNull(1)
                ?.let(ProviderHtmlSupport::text)?.takeIf(String::isNotBlank)
            ?: ProviderHtmlSupport.metaContent(html, "description")?.trim()?.takeIf(String::isNotBlank)
            ?: ProviderHtmlSupport.metaContent(html, "og:description")?.trim().orEmpty()

        val poster = extractDetailPoster(metadataScope, mainSection, html, provider.baseUrl)
        val category = extractCategoryFromScope(metadataScope)
            ?: extractCategoryFromScope(mainSection)
            ?: AnimeCategory.TV_ANIME

        val genres = extractGenres(metadataScope).ifEmpty { extractGenres(mainSection) }
        val status = extractStatus(metadataScope) ?: extractStatus(mainSection)

        val episodeSlug = animeInfo.slug?.takeIf { slugSafeRegex.matches(it) } ?: urlSlug
        val anchorEpisodes = ProviderHtmlSupport.anchors(mainSection).mapNotNull { anchor ->
            val href = ProviderHtmlSupport.attribute(anchor.attributes, "href") ?: return@mapNotNull null
            val pathOnly = href.substringBefore('?').substringBefore('#')
            if (!episodePathRegex.containsMatchIn(pathOnly)) return@mapNotNull null
            val safe = ProviderHtmlSupport.canonicalEpisodeUrl(provider, href) ?: return@mapNotNull null
            val number = extractEpisodeNumber(safe, ProviderHtmlSupport.text(anchor.innerHtml))
                ?: return@mapNotNull null
            EpisodeItem(id = number, number = number, canonicalUrl = safe)
        }.distinctBy(EpisodeItem::number).sortedBy(EpisodeItem::number)

        val hintedNumbers = parseEpisodeNumbers(html)
        val episodes = if (anchorEpisodes.isNotEmpty()) {
            anchorEpisodes
        } else {
            hintedNumbers.distinct().sorted().map { number ->
                EpisodeItem(
                    id = number,
                    number = number,
                    canonicalUrl = "${provider.baseUrl}/ver/$episodeSlug-$number",
                )
            }
        }

        val id = animeInfo.id?.takeIf { it.isNotBlank() }
            ?: portadaIdRegex.find(poster)?.groupValues?.getOrNull(1)
            ?: extractId(metadataScope, poster)
            ?: urlSlug.hashCode().toString()

        return AnimeDetail(
            slug = urlSlug,
            id = id,
            title = title,
            synopsis = synopsis,
            score = null,
            votes = null,
            malId = null,
            episodesCount = maxOf(episodes.size, hintedNumbers.size),
            categoryId = category.categoryId,
            categoryName = category.label,
            posterUrl = poster,
            status = status,
            genres = genres,
            episodes = episodes,
            providerId = provider,
            canonicalUrl = cleanUrl,
        )
    }

    private fun extractMainDetailSection(html: String): String {
        val withoutNoise = metaStripNoiseRegex.replace(html, " ")
        val articleMatch = articleCardRegex.findAll(withoutNoise).firstOrNull { match ->
            val cls = ProviderHtmlSupport.attribute(match.groupValues[1], "class").orEmpty().lowercase()
            cls.contains("anime-single")
        }
        if (articleMatch != null) return articleMatch.groupValues[2]

        val singleStart = Regex(
            """class\s*=\s*["'][^"']*\banime-single\b[^"']*["']""",
            RegexOption.IGNORE_CASE,
        ).find(withoutNoise)?.range?.first
        if (singleStart != null) {
            return withoutNoise.substring(singleStart)
        }
        return withoutNoise
    }

    private fun isolatePrimaryMetadata(mainSection: String): String {
        val splitIdx = relatedSplitRegex.find(mainSection)?.range?.first
        return if (splitIdx != null && splitIdx > 0) mainSection.substring(0, splitIdx) else mainSection
    }

    private fun extractDetailPoster(
        metadataScope: String,
        mainSection: String,
        fullHtml: String,
        baseUrl: String,
    ): String {
        // 1. Dedicated poster container (<div class="thumb"> or <figure>) in main detail section
        val thumbMatch = thumbDivRegex.find(metadataScope)?.groupValues?.getOrNull(1)
        if (thumbMatch != null) {
            extractPosterFromScope(thumbMatch, baseUrl).takeIf(String::isNotBlank)?.let { return it }
        }
        figureRegex.findAll(metadataScope).forEach { fig ->
            val figClass = fig.value.substringBefore('>').lowercase()
            if (!figClass.contains("backdrop") && !figClass.contains("banner") && !figClass.contains("fondo")) {
                extractPosterFromScope(fig.groupValues[1], baseUrl).takeIf(String::isNotBlank)?.let { return it }
            }
        }

        // 2. Explicit /portadas/ image anywhere inside main section
        extractImagesFromHtml(mainSection, baseUrl)
            .firstOrNull { url ->
                url.lowercase().contains("/portadas/") && isValidPosterUrl(url)
            }?.let { return it }

        // 3. Valid og:image / twitter:image (only if not logo/icon/banner)
        listOf("og:image", "twitter:image").forEach { key ->
            val candidate = ProviderHtmlSupport.metaContent(fullHtml, key)
                ?.let { UrlSecurity.resolvePublicHttpsUrl(it, baseUrl) }
            if (candidate != null && isValidPosterUrl(candidate)) {
                return candidate
            }
        }

        // 4. First valid non-logo, non-banner image inside primary metadata section
        return extractImagesFromHtml(metadataScope, baseUrl)
            .firstOrNull(::isValidPosterUrl)
            .orEmpty()
    }

    fun extractPosterFromScope(html: String, baseUrl: String): String {
        val candidates = extractImagesFromHtml(html, baseUrl)
        return candidates.firstOrNull { it.lowercase().contains("/portadas/") && isValidPosterUrl(it) }
            ?: candidates.firstOrNull(::isValidPosterUrl)
            .orEmpty()
    }

    internal fun extractImagesFromHtml(html: String, baseUrl: String): List<String> {
        val results = mutableListOf<String>()
        imgTagRegex.findAll(html).forEach { match ->
            val attrs = match.groupValues[1]
            val cls = ProviderHtmlSupport.attribute(attrs, "class").orEmpty().lowercase()
            val alt = ProviderHtmlSupport.attribute(attrs, "alt").orEmpty().lowercase()
            if (cls.contains("bg-fade") || cls.contains("backdrop") || cls.contains("banner") || cls.contains("logo")) {
                return@forEach
            }
            if (alt == "tioanime" || alt == "logo") {
                return@forEach
            }
            val rawCandidates = listOfNotNull(
                ProviderHtmlSupport.attribute(attrs, "data-src"),
                ProviderHtmlSupport.attribute(attrs, "data-lazy-src"),
                ProviderHtmlSupport.attribute(attrs, "data-original"),
                ProviderHtmlSupport.pickBestSrcsetUrl(ProviderHtmlSupport.attribute(attrs, "data-srcset")),
                ProviderHtmlSupport.pickBestSrcsetUrl(ProviderHtmlSupport.attribute(attrs, "srcset")),
                ProviderHtmlSupport.attribute(attrs, "src"),
            )
            rawCandidates.forEach { raw ->
                val resolved = UrlSecurity.resolvePublicHttpsUrl(raw, baseUrl)
                if (resolved != null) {
                    results.add(resolved)
                }
            }
        }
        return results.distinct()
    }

    private fun extractCategoryFromScope(scope: String): AnimeCategory? {
        // 1. Explicit anime-type badge class or inner label
        spanTypeRegex.find(scope)?.let { match ->
            val attrs = match.groupValues[1]
            val innerText = ProviderHtmlSupport.text(match.groupValues[2])
            val cls = ProviderHtmlSupport.attribute(attrs, "class").orEmpty()
            val classSlug = animeTypeClassRegex.find(cls)?.groupValues?.getOrNull(1)
            mapCategoryToken(classSlug)?.let { return it }
            mapCategoryToken(innerText)?.let { return it }
        }

        // 2. Class token directly (e.g. <article class="anime anime-type-ova">)
        animeTypeClassRegex.find(scope)?.groupValues?.getOrNull(1)?.let { slug ->
            mapCategoryToken(slug)?.let { return it }
        }

        // 3. Explicit type filter link inside the anime's own metadata (e.g. ?type[]=1)
        ProviderHtmlSupport.anchors(scope).forEach { anchor ->
            val href = ProviderHtmlSupport.attribute(anchor.attributes, "href").orEmpty()
            if (href.contains("type", ignoreCase = true)) {
                val inner = ProviderHtmlSupport.text(anchor.innerHtml)
                mapCategoryToken(inner)?.let { return it }
                when (typeQueryRegex.find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()) {
                    0 -> return AnimeCategory.TV_ANIME
                    1 -> return AnimeCategory.MOVIE
                    2 -> return AnimeCategory.OVA
                    3 -> return AnimeCategory.SPECIAL
                }
            }
        }

        // 4. Labeled text fallback (e.g. "Tipo: ONA" or standalone badge ">TV<")
        Regex("""(?:Tipo|Categor[ií]a)\s*:\s*([a-zA-ZÁÉÍÓÚáéíóú]+)""", RegexOption.IGNORE_CASE)
            .find(ProviderHtmlSupport.text(scope))?.groupValues?.getOrNull(1)?.let { label ->
                mapCategoryToken(label)?.let { return it }
            }

        Regex(""">\s*(TV|TV Anime|Anime|Serie|Pel[ií]cula|Pel[ií]culas|Movie|OVA|OVAs|ONA|ONAs|Especial|Especiales|Special)\s*<""", RegexOption.IGNORE_CASE)
            .find(scope)?.groupValues?.getOrNull(1)?.let { label ->
                mapCategoryToken(label)?.let { return it }
            }

        return null
    }

    internal fun mapCategoryToken(raw: String?): AnimeCategory? {
        val norm = raw?.trim()?.lowercase()?.replace('í', 'i')?.replace('ó', 'o')?.replace('á', 'a')
            ?: return null
        if (norm.isBlank()) return null
        return when (norm) {
            "tv", "tv anime", "serie", "series", "anime" -> AnimeCategory.TV_ANIME
            "peli", "pelicula", "peliculas", "movie", "movies", "film" -> AnimeCategory.MOVIE
            "ova", "ovas" -> AnimeCategory.OVA
            "ona", "onas" -> AnimeCategory.ONA
            "esp", "especial", "especiales", "special", "specials" -> AnimeCategory.SPECIAL
            else -> AnimeCategory.fromRawLabelOrSlug(norm)
        }
    }

    private fun extractGenres(scope: String): List<String> {
        val genreAnchors = genresBlockRegex.find(scope)?.groupValues?.getOrNull(1)
            ?.let(ProviderHtmlSupport::anchors)
            ?: ProviderHtmlSupport.anchors(scope).filter { anchor ->
                val href = ProviderHtmlSupport.attribute(anchor.attributes, "href").orEmpty()
                href.contains("genero", ignoreCase = true) || href.contains("genre", ignoreCase = true)
            }
        return genreAnchors.mapNotNull { anchor ->
            ProviderHtmlSupport.text(anchor.innerHtml).takeIf(String::isNotBlank)
        }.distinct()
    }

    private fun extractStatus(scope: String): String? {
        statusRegex.find(scope)?.groupValues?.getOrNull(1)
            ?.let(ProviderHtmlSupport::text)
            ?.takeIf(String::isNotBlank)
            ?.let { return it }
        val plain = ProviderHtmlSupport.text(scope)
        return when {
            Regex("""\bEn\s+emisi[oó]n\b""", RegexOption.IGNORE_CASE).containsMatchIn(plain) -> "En emisión"
            Regex("""\bFinalizado\b""", RegexOption.IGNORE_CASE).containsMatchIn(plain) -> "Finalizado"
            Regex("""\bPr[oó]ximamente\b""", RegexOption.IGNORE_CASE).containsMatchIn(plain) -> "Próximamente"
            else -> null
        }
    }

    private fun extractId(rawAttrs: String, posterUrl: String): String? =
        portadaIdRegex.find(posterUrl)?.groupValues?.getOrNull(1)
            ?: Regex("""\bdata-id\s*=\s*["']?(\d{1,12})""", RegexOption.IGNORE_CASE)
                .find(rawAttrs)?.groupValues?.getOrNull(1)

    private fun firstImageAlt(html: String): String? =
        imgTagRegex.findAll(html).mapNotNull { ProviderHtmlSupport.attribute(it.groupValues[1], "alt") }
            .firstOrNull { it.isNotBlank() && !it.equals("tioanime", ignoreCase = true) }

    private fun extractEpisodeNumber(canonicalUrl: String, title: String): Int? =
        Regex("""-(\d+)/?$""").find(canonicalUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: ProviderHtmlSupport.episodeNumber(canonicalUrl, title)

    internal fun parseAnimeInfo(html: String): AnimeInfo {
        val rawArray = extractBalancedJsonArray(html, animeInfoDeclRegex) ?: return AnimeInfo(null, null, null)
        val parsed = parseJsStringArray(rawArray) ?: return AnimeInfo(null, null, null)
        val id = parsed.optString(0).takeIf(String::isNotBlank)
        val slug = parsed.optString(1).takeIf(String::isNotBlank)
        val title = parsed.optString(2).takeIf(String::isNotBlank)?.let(ProviderHtmlSupport::decodeHtml)
        return AnimeInfo(id = id, slug = slug, title = title)
    }

    internal fun parseEpisodeNumbers(html: String): List<Int> {
        val rawArray = extractBalancedJsonArray(html, episodesDeclRegex) ?: return emptyList()
        return Regex("""\d+""").findAll(rawArray)
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it >= 0 }
            .toList()
    }

    /**
     * Extrae servidores desde `var videos = [...]` usando un escáner de corchetes balanceados
     * que respeta literales de cadena y escapes. Nunca corrompe secuencias `\\`.
     */
    fun parseEpisodeVideos(html: String, baseUrl: String): List<VideoSource> {
        val rawBlock = extractBalancedJsonArray(html, videosDeclRegex)
        val parsed = rawBlock?.let(::parseJsStringArray)
        val fromArray = if (parsed != null) {
            (0 until parsed.length()).mapNotNull { index ->
                val item = parsed.optJSONArray(index) ?: return@mapNotNull null
                val rawUrl = item.optString(1).trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val decodedUrl = if (rawUrl.contains('&') && rawUrl.contains(';')) {
                    ProviderHtmlSupport.decodeHtml(rawUrl)
                } else {
                    rawUrl
                }
                val safeUrl = UrlSecurity.resolvePublicHttpsUrl(decodedUrl, baseUrl) ?: return@mapNotNull null
                val serverLabel = item.optString(0).let(ProviderHtmlSupport::decodeHtml).trim()
                    .ifBlank { inferServerLabel(safeUrl) }
                VideoSource(
                    server = serverLabel,
                    url = safeUrl,
                    audioType = inferAudioType(serverLabel),
                )
            }
        } else {
            emptyList()
        }

        if (fromArray.isNotEmpty()) {
            return fromArray.distinctBy(VideoSource::url)
        }

        // Respaldo acotado: iframe directo dentro del contenedor del reproductor
        val playerStart = playerContainerRegex.find(html)?.range?.first ?: return emptyList()
        val playerSlice = html.substring(playerStart, minOf(html.length, playerStart + 8_000))
        return iframeSrcRegex.findAll(playerSlice).mapNotNull { match ->
            val attrs = match.groupValues[1]
            val rawSrc = ProviderHtmlSupport.attribute(attrs, "src")
                ?: ProviderHtmlSupport.attribute(attrs, "data-src")
                ?: return@mapNotNull null
            val safeUrl = UrlSecurity.resolvePublicHttpsUrl(rawSrc, baseUrl) ?: return@mapNotNull null
            val host = runCatching { URI(safeUrl).host.orEmpty().lowercase() }.getOrDefault("")
            if (isNonVideoIframeHost(host)) return@mapNotNull null
            VideoSource(
                server = inferServerLabel(safeUrl),
                url = safeUrl,
                audioType = AudioTrackType.SUB,
            )
        }.distinctBy(VideoSource::url).toList()
    }

    private fun inferAudioType(serverLabel: String): AudioTrackType {
        val lower = serverLabel.lowercase()
        return if (lower.contains("latino") || lower.contains("castellano") || lower.contains("dub") || lower.contains("dobl")) {
            AudioTrackType.DUB
        } else {
            AudioTrackType.SUB
        }
    }

    private fun inferServerLabel(url: String): String {
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        val clean = host.removePrefix("www.").substringBefore('.')
        return clean.replaceFirstChar { it.uppercase() }.ifBlank { "Embed" }
    }

    private fun isNonVideoIframeHost(host: String): Boolean {
        val blocked = listOf("facebook.com", "twitter.com", "disqus.com", "googletagmanager.com", "doubleclick.net", "googlesyndication.com")
        return blocked.any { host == it || host.endsWith(".$it") }
    }

    private fun extractBalancedJsonArray(source: String, declarationRegex: Regex): String? {
        val match = declarationRegex.find(source) ?: return null
        val startIdx = source.indexOf('[', startIndex = match.range.first)
        if (startIdx < 0) return null

        var depth = 0
        var inString = false
        var quoteChar = '\u0000'
        var escaped = false

        for (i in startIdx until source.length) {
            val ch = source[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quoteChar) {
                    inString = false
                }
            } else {
                when (ch) {
                    '"', '\'' -> {
                        inString = true
                        quoteChar = ch
                    }
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            return source.substring(startIdx, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun parseJsStringArray(rawArray: String): JSONArray? {
        val withoutTrailingCommas = removeTrailingCommas(rawArray)
        runCatching { JSONArray(withoutTrailingCommas) }.getOrNull()?.let { return it }
        val normalizedQuotes = convertSingleQuotedStringsToJson(withoutTrailingCommas)
        return runCatching { JSONArray(normalizedQuotes) }.getOrNull()
    }

    private fun removeTrailingCommas(raw: String): String =
        raw.replace(Regex(""",\s*(?=[\]}])"""), "")

    private fun convertSingleQuotedStringsToJson(raw: String): String = buildString(raw.length) {
        var inSingle = false
        var inDouble = false
        var escaped = false
        for (ch in raw) {
            when {
                inDouble -> {
                    append(ch)
                    if (escaped) escaped = false
                    else if (ch == '\\') escaped = true
                    else if (ch == '"') inDouble = false
                }
                inSingle -> {
                    if (escaped) {
                        if (ch == '\'') append('\'') else append('\\').append(ch)
                        escaped = false
                    } else when (ch) {
                        '\\' -> escaped = true
                        '\'' -> {
                            append('"')
                            inSingle = false
                        }
                        '"' -> append("\\\"")
                        else -> append(ch)
                    }
                }
                else -> when (ch) {
                    '"' -> {
                        inDouble = true
                        append(ch)
                    }
                    '\'' -> {
                        inSingle = true
                        append('"')
                    }
                    else -> append(ch)
                }
            }
        }
    }
}
