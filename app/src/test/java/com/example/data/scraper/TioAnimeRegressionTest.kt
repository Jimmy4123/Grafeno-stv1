package com.example.data.scraper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AnimeAv1HttpClient
import com.example.core.network.ScraperException
import com.example.core.network.executeFetchText
import com.example.domain.model.AnimeCategory
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.AudioTrackType
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.ResolvedPlayback
import com.example.domain.model.ServerHealthState
import com.example.domain.model.VideoSource
import com.example.ui.screens.player.EmbedNavigationPolicy
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TioAnimeRegressionTest {

    @After
    fun tearDown() {
        TioAnimeLogger.sink = null
    }

    @Test
    fun `decodeHtml handles spanish named entities, hex, decimal, japanese, and prevents double decoding`() {
        assertEquals("Acción, Fantasía", ProviderHtmlSupport.decodeHtml("Acci&oacute;n, Fantas&iacute;a"))
        assertEquals("Ciencia Ficción • Música • Español", ProviderHtmlSupport.decodeHtml("Ciencia Ficci&oacute;n &bull; M&uacute;sica &bull; Espa&ntilde;ol"))
        assertEquals("Demons' Crest", ProviderHtmlSupport.decodeHtml("Demons&#039; Crest"))
        assertEquals("Demons' Crest", ProviderHtmlSupport.decodeHtml("Demons&#x27; Crest"))
        assertEquals("Demons' Crest", ProviderHtmlSupport.decodeHtml("Demons&apos; Crest"))
        assertEquals("アニメ デモンズ・クレスト", ProviderHtmlSupport.decodeHtml("&#12450;&#12491;&#12513; &#x30C7;&#x30E2;&#x30F3;&#x30BA;&#x30FB;&#x30AF;&#x30EC;&#x30B9;&#x30C8;"))
        // Must NEVER double-decode already escaped HTML entities
        assertEquals("&lt;script&gt;", ProviderHtmlSupport.decodeHtml("&amp;lt;script&amp;gt;"))
        assertEquals("&#39;", ProviderHtmlSupport.decodeHtml("&amp;#39;"))
        assertEquals("&quot;", ProviderHtmlSupport.decodeHtml("&amp;quot;"))
    }

    @Test
    fun `catalog parses cards with lazy-loading, relative URLs, srcset, pagination, and ignores logos`() {
        val html = """
            <header>
              <a href="/"><img src="/assets/img/logo-dark.png" alt="TioAnime"></a>
              <nav><a href="/directorio?type%5B%5D=1">Pel&iacute;culas</a></nav>
            </header>
            <ul class="list-animes">
              <li>
                <article class="anime">
                  <a href="/anime/demons-crest">
                    <div class="thumb">
                      <figure>
                        <img src="data:image/svg+xml;base64,PHN2Zz4=" data-src="/uploads/portadas/4413.webp" alt="Demons&#039; Crest">
                      </figure>
                      <span class="anime-type-tv">TV</span>
                    </div>
                    <h3 class="title">Demons&#039; Crest</h3>
                  </a>
                </article>
              </li>
              <li>
                <article class="anime">
                  <a href="/anime/sample-movie">
                    <div class="thumb">
                      <figure>
                        <img data-original="uploads/portadas/5001.jpg" srcset="/uploads/portadas/5001-sm.jpg 320w, /uploads/portadas/5001.jpg 720w" alt="Pel&iacute;cula Demo">
                      </figure>
                      <span class="anime-type-peli">Pel&iacute;cula</span>
                    </div>
                    <h3 class="title">Pel&iacute;cula Demo</h3>
                  </a>
                </article>
              </li>
              <li>
                <article class="anime">
                  <a href="/anime/no-poster-ova">
                    <div class="thumb">
                      <figure>
                        <img src="/assets/img/logo-dark.png" alt="TioAnime">
                      </figure>
                      <span class="anime-type-ova">OVA</span>
                    </div>
                    <h3 class="title">Sin Portada OVA</h3>
                  </a>
                </article>
              </li>
              <li>
                <article class="anime">
                  <a href="/anime/banner-only-ona">
                    <div class="thumb">
                      <figure>
                        <img src="/uploads/fondos/9999.png" alt="Banner Only">
                      </figure>
                      <span class="anime-type-ona">ONA</span>
                    </div>
                    <h3 class="title">ONA Sin Poster</h3>
                  </a>
                </article>
              </li>
            </ul>
            <ul class="pagination">
              <li><a href="/directorio?p=1">1</a></li>
              <li><a href="/directorio?p=2">2</a></li>
              <li><a href="/directorio?p=4">4</a></li>
            </ul>
        """.trimIndent()

        val page = TioAnimeParser.parseCatalog(html, AnimeProviderId.TIOANIME, page = 1)
        assertEquals(4, page.items.size)
        assertEquals(4, page.pagination.totalPages)

        val demons = page.items[0]
        assertEquals("Demons' Crest", demons.title)
        assertEquals("https://tioanime.com/uploads/portadas/4413.webp", demons.posterUrl)
        assertEquals(AnimeCategory.TV_ANIME.categoryId, demons.categoryId)
        assertEquals(AnimeCategory.TV_ANIME.label, demons.categoryName)
        assertEquals("4413", demons.id)

        val movie = page.items[1]
        assertEquals("Película Demo", movie.title)
        assertEquals("https://tioanime.com/uploads/portadas/5001.jpg", movie.posterUrl)
        assertEquals(AnimeCategory.MOVIE.categoryId, movie.categoryId)
        assertEquals(AnimeCategory.MOVIE.label, movie.categoryName)

        val noPoster = page.items[2]
        assertEquals("", noPoster.posterUrl)
        assertEquals(AnimeCategory.OVA.categoryId, noPoster.categoryId)

        val bannerOnly = page.items[3]
        assertEquals("", bannerOnly.posterUrl)
        assertEquals(AnimeCategory.ONA.categoryId, bannerOnly.categoryId)
    }

    @Test
    fun `detail isolates Demons Crest from navbar Peliculas and site logo and preserves real metadata`() {
        val html = """
            <!DOCTYPE html>
            <html lang="es">
            <head>
              <meta content="/assets/img/logo-dark.png" property="og:image">
              <meta name="description" content="Fallback desc">
            </head>
            <body>
              <header>
                <a href="/"><img src="/assets/img/logo-dark.png" alt="TioAnime"></a>
                <nav>
                  <a href="/directorio?type%5B%5D=1">Pel&iacute;culas</a>
                  <span class="anime-type-peli">Película</span>
                </nav>
              </header>
              <article class="anime-single">
                <figure class="backdrop">
                  <img class="bg-fade" src="/uploads/fondos/4413.jpg" alt="Backdrop">
                </figure>
                <div class="thumb">
                  <figure>
                    <img data-src="/uploads/portadas/4413.jpg" src="data:image/gif;base64,R0lGODlhAQABAAD/ACwAAAAAAQABAAACADs=" alt="Demons&#039; Crest">
                  </figure>
                  <span class="anime-type-tv">TV</span>
                  <a class="btn status" href="#">En emisi&oacute;n</a>
                </div>
                <h1 class="title">Demons&#039; Crest</h1>
                <p class="genres">
                  <a href="/directorio?genero%5B%5D=accion">Acci&oacute;n</a>
                  <a href="/directorio?genero%5B%5D=fantasia">Fantas&iacute;a</a>
                </p>
                <p class="sinopsis">
                  Yuuma Ashihara y su hermana Sawa comienzan a jugar Actual Magic,
                  un MMORPG de realidad virtual&#8230;
                </p>
                <ul class="episodes-list list-unstyled" id="episodeList"></ul>
              </article>
              <section class="related">
                <article class="anime">
                  <a href="/anime/other-movie">
                    <img src="/uploads/portadas/1111.jpg" alt="Otra">
                    <span class="anime-type-peli">Película</span>
                  </a>
                </article>
              </section>
              <footer>&copy; 2026 TioAnime</footer>
              <script>
                var anime_info = ["4413", "demons-crest", "Demons' Crest"];
                var episodes = [3, 2, 1];
              </script>
            </body>
            </html>
        """.trimIndent()

        val detail = TioAnimeParser.parseDetail(
            html = html,
            canonicalUrl = "https://tioanime.com/anime/demons-crest",
            provider = AnimeProviderId.TIOANIME,
        )

        assertEquals("4413", detail.id)
        assertEquals("demons-crest", detail.slug)
        assertEquals("Demons' Crest", detail.title)
        assertEquals("https://tioanime.com/uploads/portadas/4413.jpg", detail.posterUrl)
        assertEquals(AnimeCategory.TV_ANIME.categoryId, detail.categoryId)
        assertEquals(AnimeCategory.TV_ANIME.label, detail.categoryName)
        assertEquals("En emisión", detail.status)
        assertEquals(listOf("Acción", "Fantasía"), detail.genres)
        assertTrue(detail.synopsis.contains("Actual Magic"))
        assertTrue(detail.synopsis.endsWith("…"))
        assertEquals(3, detail.episodesCount)
        assertEquals(listOf(1, 2, 3), detail.episodes.map { it.number })
        assertEquals("https://tioanime.com/ver/demons-crest-1", detail.episodes.first().canonicalUrl)
        assertEquals("https://tioanime.com/ver/demons-crest-3", detail.episodes.last().canonicalUrl)
    }

    @Test
    fun `detail handles reversed og image meta when thumb is missing and rejects logo og image`() {
        val withValidOg = """
            <html>
              <head><meta content="https://tioanime.com/uploads/portadas/7777.png" property="og:image"></head>
              <body>
                <header><img src="/assets/img/logo.png" alt="TioAnime"></header>
                <article class="anime-single">
                  <h1 class="title">Special Ep</h1>
                  <span class="anime-type-especial">Especial</span>
                  <a href="/ver/special-ep-0">Especial 0</a>
                </article>
              </body>
            </html>
        """.trimIndent()
        val parsedValid = TioAnimeParser.parseDetail(withValidOg, "https://tioanime.com/anime/special-ep")
        assertEquals("https://tioanime.com/uploads/portadas/7777.png", parsedValid.posterUrl)
        assertEquals(AnimeCategory.SPECIAL.categoryId, parsedValid.categoryId)
        assertEquals(0, parsedValid.episodes.single().number)

        val withLogoOnly = """
            <html>
              <head><meta property="og:image" content="https://tioanime.com/assets/img/logo-white.png"></head>
              <body>
                <header><img src="/assets/img/logo-white.png" alt="TioAnime"></header>
                <article class="anime-single">
                  <h1 class="title">Single TV</h1>
                  <span class="anime-type-tv">TV</span>
                </article>
              </body>
            </html>
        """.trimIndent()
        val parsedLogo = TioAnimeParser.parseDetail(withLogoOnly, "https://tioanime.com/anime/single-tv")
        // Must NOT fall back to logo, and must NOT infer Película from 0/1 episodes
        assertEquals("", parsedLogo.posterUrl)
        assertEquals(AnimeCategory.TV_ANIME.categoryId, parsedLogo.categoryId)
    }

    @Test
    fun `detail classification preserves TV, OVA, ONA, Movie, Special, and Serie without guessing by episode count`() {
        val cases = listOf(
            "anime-type-tv" to "TV" to AnimeCategory.TV_ANIME,
            "anime-type-peli" to "Película" to AnimeCategory.MOVIE,
            "anime-type-ova" to "OVA" to AnimeCategory.OVA,
            "anime-type-ona" to "ONA" to AnimeCategory.ONA,
            "anime-type-especial" to "Especial" to AnimeCategory.SPECIAL,
            "anime-type-serie" to "Serie" to AnimeCategory.TV_ANIME,
        )
        cases.forEach { (pair, expected) ->
            val (cssClass, label) = pair
            val html = """
                <article class="anime-single">
                  <h1 class="title">Movie Title 1</h1>
                  <span class="$cssClass">$label</span>
                </article>
                <script>var episodes = [1];</script>
            """.trimIndent()
            val detail = TioAnimeParser.parseDetail(html, "https://tioanime.com/anime/test-item")
            assertEquals("Expected $expected for $cssClass/$label", expected.categoryId, detail.categoryId)
            assertEquals(expected.label, detail.categoryName)
        }
    }

    @Test
    fun `parseEpisodeVideos supports escaped slashes, backslashes, single quotes, trailing commas, relative urls, and fragments`() {
        val html = """
            <script>
              var videos = [
                ["Mega", "https:\/\/mega.nz\/embed\/abc123#KEY_PART", 0, 0],
                ['Voe Latino', '//voe.sx/e/xyz?a=1&amp;b=2', 0, 0],
                ["Local", "/embed/player?v=9&x=];", 0, 0],
                ["Insecure", "http://evil.example/player", 0, 0],
                ["Escaped", "https://stream.example.org/e/a\\b", 0, 0],
              ];
            </script>
        """.trimIndent()

        val sources = TioAnimeParser.parseEpisodeVideos(html, AnimeProviderId.TIOANIME.baseUrl)
        assertEquals(4, sources.size)
        assertEquals("https://mega.nz/embed/abc123#KEY_PART", sources[0].url)
        assertEquals(AudioTrackType.SUB, sources[0].audioType)
        assertEquals("https://voe.sx/e/xyz?a=1&b=2", sources[1].url)
        assertEquals(AudioTrackType.DUB, sources[1].audioType)
        assertEquals("https://tioanime.com/embed/player?v=9&x=];", sources[2].url)
        assertTrue(sources[3].url.startsWith("https://stream.example.org/e/"))
    }

    @Test
    fun `parseEpisodeVideos falls back to player iframe while skipping tracker hosts`() {
        val html = """
            <div class="player-box">
              <iframe src="https://www.facebook.com/plugins/like.php"></iframe>
              <iframe data-src="https://player.example.org/embed/episode-42"></iframe>
            </div>
        """.trimIndent()

        val sources = TioAnimeParser.parseEpisodeVideos(html, AnimeProviderId.TIOANIME.baseUrl)
        assertEquals(1, sources.size)
        assertEquals("https://player.example.org/embed/episode-42", sources.single().url)
    }

    @Test
    fun `embed navigation policy prevents false 404 on different query subrequest while catching real iframe 404`() {
        val embed = "https://player.example.org/embed.php?id=abc123"

        // Real 404 on the exact iframe document MUST trigger failover
        assertTrue(
            EmbedNavigationPolicy.shouldTriggerFailover(
                isForMainFrame = false,
                requestUrl = "https://player.example.org/embed.php?id=abc123",
                currentEmbedUrl = embed,
                hasActiveVideo = false,
                statusCode = 404,
                secFetchDest = "iframe",
            ),
        )

        // Different query on same path (e.g. XHR/analytics/nested frame returning 404) MUST NOT trigger failover
        assertFalse(
            EmbedNavigationPolicy.shouldTriggerFailover(
                isForMainFrame = false,
                requestUrl = "https://player.example.org/embed.php?ping=1",
                currentEmbedUrl = embed,
                hasActiveVideo = false,
                statusCode = 404,
                secFetchDest = null,
            ),
        )
        assertFalse(
            EmbedNavigationPolicy.shouldTriggerFailover(
                isForMainFrame = false,
                requestUrl = "https://player.example.org/embed.php?ads=2",
                currentEmbedUrl = embed,
                hasActiveVideo = false,
                statusCode = 404,
                secFetchDest = "iframe",
            ),
        )
    }

    @Test
    fun `restricted redirects allow tioanime to www tioanime and logger redacts query tokens`() = runTest {
        val logs = mutableListOf<String>()
        TioAnimeLogger.sink = { _, _, msg -> logs.add(msg) }

        val redirectInterceptor = Interceptor { chain ->
            val req = chain.request()
            if (req.url.host == "tioanime.com") {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(301)
                    .message("Moved Permanently")
                    .header("Location", "https://www.tioanime.com/directorio?q=demons")
                    .body("".toResponseBody("text/html".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>ok</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
        }
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(redirectInterceptor).build()
        val res = executeFetchText(
            url = "https://tioanime.com/directorio?q=demons",
            referer = "https://tioanime.com/",
            userAgent = "TestUA",
            allowedRedirectHosts = AnimeProviderId.TIOANIME.domains,
            validateUrl = { it },
            standardClient = client,
            restrictedClient = client,
        )
        assertEquals("https://www.tioanime.com/directorio?q=demons", res.finalUrl)
        assertEquals(200, res.statusCode)

        TioAnimeLogger.i(
            "episode_sources",
            mapOf(
                "url" to "https://player.example.org/embed?token=SUPER_SECRET_123",
                "cookie" to "cf_clearance=SECRET",
                "status" to 200,
                "servers" to 2,
            ),
        )
        assertTrue(logs.single().contains("url=https://player.example.org/embed"))
        assertFalse(logs.single().contains("SUPER_SECRET_123"))
        assertTrue(logs.single().contains("cookie=<redacted>"))
        assertFalse(logs.single().contains("cf_clearance"))
    }

    @Test
    fun `real HTTP 404 propagates as NotFound instead of silent success`() = runTest {
        val notFoundClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("<html>404</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()

        var thrown: Throwable? = null
        try {
            executeFetchText(
                url = "https://tioanime.com/ver/missing-ep-99",
                referer = "https://tioanime.com/",
                userAgent = "TestUA",
                allowedRedirectHosts = AnimeProviderId.TIOANIME.domains,
                validateUrl = { it },
                standardClient = notFoundClient,
                restrictedClient = notFoundClient,
            )
        } catch (t: Throwable) {
            thrown = t
        }
        assertNotNull(thrown)
        assertTrue(thrown is ScraperException.NotFound)
    }

    @Test
    fun `resolveAndProbeSource keeps embed playable even if superficial probe returns 404`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val http = AnimeAv1HttpClient(context)
        val remote = AnimeAv1RemoteDataSource(http)
        // Use a public HTTPS URL format; probe may return 0 or 404 in offline test sandbox.
        val embedUrl = "https://player.example.org/embed/episode-1"
        val entry = remote.resolveAndProbeSource(
            baseUrl = AnimeProviderId.TIOANIME.baseUrl,
            source = VideoSource("Voe", embedUrl, AudioTrackType.SUB),
        )
        assertTrue(entry.playback is ResolvedPlayback.WebEmbed)
        assertEquals(embedUrl, (entry.playback as ResolvedPlayback.WebEmbed).embedUrl)
        assertEquals(ServerHealthState.EMBED_READY, entry.healthState)
        assertTrue(entry.isPlayable)
    }

    @Test
    fun `tioanime search filter normalizes to single page`() {
        val filter = AnimeProviderId.TIOANIME.catalogFilterCapabilities.normalize(
            CatalogFilterQuery(query = "demons crest", page = 3),
        )
        assertEquals(1, filter.page)
        assertEquals("demons crest", filter.query)
    }
}
