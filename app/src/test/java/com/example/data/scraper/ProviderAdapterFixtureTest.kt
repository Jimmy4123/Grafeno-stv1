package com.example.data.scraper

import com.example.domain.model.AnimeProviderId
import com.example.domain.model.CatalogPage
import com.example.domain.model.PaginationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProviderAdapterFixtureTest {
    @Test
    fun `provider episode fixtures preserve each canonical path format`() {
        val tioanime = ProviderHtmlSupport.detailFromEpisodeAnchors(
            provider = AnimeProviderId.TIOANIME,
            html = """<h1>Blue Season</h1><a href="/ver/blue-season-2">Episodio 2</a>""",
            canonicalUrl = "https://tioanime.com/anime/blue-season",
            episodePath = Regex("""/ver/[a-z0-9-]+-\d+/?$""", RegexOption.IGNORE_CASE),
            generatedEpisodeUrl = { slug, number -> "https://tioanime.com/ver/$slug-$number" },
        )
        val monoschinos = ProviderHtmlSupport.detailFromEpisodeAnchors(
            provider = AnimeProviderId.MONOSCHINOS,
            html = """<h1>Blue Season</h1><a href="/ver/blue-season-episodio-2">Episodio 2</a>""",
            canonicalUrl = "https://monoschinos.st/anime/blue-season",
            episodePath = Regex("""/ver/[a-z0-9-]*episodio-\d+/?$""", RegexOption.IGNORE_CASE),
            generatedEpisodeUrl = { slug, number -> "https://monoschinos.st/ver/$slug-episodio-$number" },
        )

        assertEquals("https://tioanime.com/ver/blue-season-2", tioanime.episodes.single().canonicalUrl)
        assertEquals(
            "https://monoschinos.st/ver/blue-season-episodio-2",
            monoschinos.episodes.single().canonicalUrl,
        )
        assertTrue(tioanime.episodes.single().canonicalUrl!!.contains("/ver/blue-season-2"))
    }

    @Test
    fun `single page search response cannot advertise a repeated next page`() {
        val result = ProviderHtmlSupport.singlePage(
            CatalogPage(
                items = emptyList(),
                pagination = PaginationInfo(currentPage = 3, recordsPerPage = 20, totalPages = 4, totalRecords = 60),
            ),
        )

        assertEquals(1, result.pagination.currentPage)
        assertEquals(1, result.pagination.totalPages)
    }
}
