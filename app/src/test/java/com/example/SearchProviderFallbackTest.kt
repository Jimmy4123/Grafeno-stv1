package com.example

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.network.AnimeAv1HttpClient
import com.example.core.network.ScraperException
import com.example.data.local.KoriDatabase
import com.example.data.local.UserPreferencesRepository
import com.example.data.player.ServerPrewarmEngine
import com.example.data.player.VideoPreloadManager
import com.example.data.repository.AnimeRepository
import com.example.data.scraper.AnimeAv1RemoteDataSource
import com.example.data.scraper.AnimeProviderAdapter
import com.example.data.scraper.AnimeProviderRegistry
import com.example.data.scraper.ProviderEpisodeOptions
import com.example.domain.model.AnimeCategory
import com.example.domain.model.AnimeDetail
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.AnimeSummary
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.CatalogPage
import com.example.domain.model.EpisodeSources
import com.example.domain.model.PaginationInfo
import com.example.domain.model.ProviderBlockReason
import com.example.ui.screens.home.CatalogFallbackHeroCard
import com.example.ui.screens.search.SearchViewModel
import com.example.ui.theme.KoriAnimeTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SearchProviderFallbackTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var context: Context
    private lateinit var db: KoriDatabase

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, KoriDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private class FakeProviderAdapter(
        override val providerId: AnimeProviderId,
        private val catalogHandler: suspend (CatalogFilterQuery) -> CatalogPage,
    ) : AnimeProviderAdapter {
        override suspend fun fetchCatalog(filter: CatalogFilterQuery, bypassCache: Boolean): CatalogPage =
            catalogHandler(filter)

        override suspend fun fetchAnimeDetail(canonicalUrl: String, bypassCache: Boolean): AnimeDetail =
            error("Unused in catalog fallback tests")

        override suspend fun fetchEpisodeSources(
            canonicalUrl: String,
            bypassCache: Boolean,
            options: ProviderEpisodeOptions,
        ): EpisodeSources = error("Unused in catalog fallback tests")
    }

    private fun buildRepository(adapters: Map<AnimeProviderId, suspend (CatalogFilterQuery) -> CatalogPage>): AnimeRepository {
        val http = AnimeAv1HttpClient(context)
        val remote = AnimeAv1RemoteDataSource(http)
        val engine = ServerPrewarmEngine(remote, db.koriDao())
        val preloadManager = VideoPreloadManager(context, http)
        val prefs = UserPreferencesRepository(context)
        val registry = AnimeProviderRegistry(
            AnimeProviderId.entries.map { id ->
                FakeProviderAdapter(id, adapters[id] ?: {
                    CatalogPage(emptyList(), PaginationInfo(1, 20, 1, 0))
                })
            },
        )
        return AnimeRepository(
            context = context,
            httpClient = http,
            remote = remote,
            dao = db.koriDao(),
            preferences = prefs,
            prewarmEngine = engine,
            videoPreloadManager = preloadManager,
            providerRegistry = registry,
        )
    }

    private fun sampleAnime(providerId: AnimeProviderId, slug: String, title: String) = AnimeSummary(
        id = slug,
        slug = slug,
        title = title,
        synopsis = "",
        categoryId = AnimeCategory.TV_ANIME.categoryId,
        categoryName = AnimeCategory.TV_ANIME.label,
        malId = null,
        posterUrl = "https://cdn.example/poster.webp",
        providerId = providerId,
        canonicalUrl = "${providerId.baseUrl}/media/$slug",
    )

    @Test
    fun `tioAnime 403 Cloudflare exposes typed diagnostics and switches to AnimeAV1 keeping query`() = runTest {
        var lastAnimeAv1Query = ""
        val repo = buildRepository(
            mapOf(
                AnimeProviderId.TIOANIME to {
                    throw ScraperException.Blocked(
                        statusCode = 403,
                        message = "Acceso bloqueado por protección anti-bot/Cloudflare (HTTP 403).",
                        reason = ProviderBlockReason.CLOUDFLARE_CHALLENGE,
                        serverLabel = "Cloudflare",
                    )
                },
                AnimeProviderId.ANIMEAV1 to { filter ->
                    lastAnimeAv1Query = filter.query
                    CatalogPage(
                        items = listOf(sampleAnime(AnimeProviderId.ANIMEAV1, "frieren", "Frieren")),
                        pagination = PaginationInfo(1, 20, 1, 1),
                    )
                },
            ),
        )
        val viewModel = SearchViewModel(repo)
        viewModel.updateQuery("frieren")
        viewModel.selectProvider(AnimeProviderId.TIOANIME)
        advanceUntilIdle()
        awaitCondition { viewModel.uiState.value.errorState != null }

        val errorState = viewModel.uiState.value.errorState
        assertNotNull(errorState)
        assertEquals(AnimeProviderId.TIOANIME, errorState?.failedProviderId)
        assertEquals(AnimeProviderId.ANIMEAV1, errorState?.suggestedProviderId)
        assertEquals("Bloqueado por protección anti-bot", errorState?.title)
        assertTrue(errorState?.technicalHint.orEmpty().contains("403"))
        assertTrue(errorState?.technicalHint.orEmpty().contains("Cloudflare"))
        assertEquals("https://tioanime.com/directorio", errorState?.externalUrl)

        viewModel.switchToSuggestedProvider()
        advanceUntilIdle()
        awaitCondition { !viewModel.uiState.value.isLoading && viewModel.uiState.value.results.isNotEmpty() }

        assertEquals(AnimeProviderId.ANIMEAV1, viewModel.uiState.value.providerId)
        assertEquals("frieren", lastAnimeAv1Query)
        assertNull(viewModel.uiState.value.errorState)
        assertEquals(1, viewModel.uiState.value.results.size)
        assertEquals("Frieren", viewModel.uiState.value.results.single().title)
    }

    private fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10L)
        }
    }

    @Test
    fun `late error from previous provider never overrides active provider results`() = runTest {
        val slowFailure = CompletableDeferred<CatalogPage>()
        val repo = buildRepository(
            mapOf(
                AnimeProviderId.MONOSCHINOS to { slowFailure.await() },
                AnimeProviderId.TIOANIME to {
                    CatalogPage(
                        items = listOf(sampleAnime(AnimeProviderId.TIOANIME, "lain", "Serial Experiments Lain")),
                        pagination = PaginationInfo(1, 20, 1, 1),
                    )
                },
            ),
        )
        val viewModel = SearchViewModel(repo)
        viewModel.selectProvider(AnimeProviderId.MONOSCHINOS)
        viewModel.selectProvider(AnimeProviderId.TIOANIME)
        advanceUntilIdle()

        slowFailure.completeExceptionally(
            ScraperException.Blocked(
                statusCode = 403,
                message = "blocked",
                reason = ProviderBlockReason.WAF_OR_FORBIDDEN,
            ),
        )
        advanceUntilIdle()

        assertEquals(AnimeProviderId.TIOANIME, viewModel.uiState.value.providerId)
        assertNull(viewModel.uiState.value.errorState)
        assertEquals(1, viewModel.uiState.value.results.size)
        assertFalse(viewModel.uiState.value.isLoading)
    }

    @Test
    fun `fallback card renders diagnostic chip and triggers provider switch and retry`() {
        var switched = false
        var retried = false
        var openedExternal = false

        composeRule.setContent {
            KoriAnimeTheme {
                CatalogFallbackHeroCard(
                    title = "Bloqueado por protección anti-bot",
                    description = "TioAnime exige verificación anti-bot en navegador (HTTP 403).",
                    technicalHint = "TioAnime · HTTP 403 · Protección anti-bot · Cloudflare",
                    isError = true,
                    primaryLabel = "Usar AnimeAV1",
                    primaryIcon = Icons.Rounded.SwapHoriz,
                    primaryTestTag = "fallback_switch_provider_button",
                    onPrimaryClick = { switched = true },
                    secondaryLabel = "Reintentar",
                    secondaryIcon = Icons.Rounded.Refresh,
                    secondaryTestTag = "fallback_retry_button",
                    onSearchClick = { retried = true },
                    linkLabel = "Abrir en navegador",
                    onLinkClick = { openedExternal = true },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("fallback_diagnostic_chip").assertIsDisplayed()
        composeRule.onNodeWithText("Usar AnimeAV1").assertIsDisplayed()
        composeRule.onNodeWithText("Reintentar").assertIsDisplayed()
        composeRule.onNodeWithText("Abrir en navegador").assertIsDisplayed()
        composeRule.onNodeWithText("Buscar").assertDoesNotExist()

        composeRule.onNodeWithTag("fallback_switch_provider_button").performClick()
        composeRule.onNodeWithTag("fallback_retry_button").performClick()
        composeRule.onNodeWithTag("fallback_link_button").performClick()
        composeRule.waitForIdle()

        assertTrue(switched)
        assertTrue(retried)
        assertTrue(openedExternal)
    }

    @Test
    fun `cloudflare challenge auto-opens verification WebView and applies captured catalog page`() = runTest {
        val repo = buildRepository(
            mapOf(
                AnimeProviderId.TIOANIME to {
                    throw ScraperException.Blocked(
                        statusCode = 403,
                        message = "Cloudflare challenge",
                        reason = ProviderBlockReason.CLOUDFLARE_CHALLENGE,
                        serverLabel = "Cloudflare",
                    )
                },
            ),
        )
        val viewModel = SearchViewModel(repo)
        viewModel.selectProvider(AnimeProviderId.TIOANIME)
        advanceUntilIdle()
        awaitCondition { viewModel.uiState.value.errorState != null }

        val req = viewModel.uiState.value.verificationRequest
        assertNotNull(req)
        assertEquals(AnimeProviderId.TIOANIME, req?.providerId)
        assertTrue(req?.autoOpened == true)
        assertEquals("https://tioanime.com/directorio", req?.url)
        assertTrue(viewModel.uiState.value.errorState?.canVerifyInWebView == true)

        viewModel.applyVerifiedCatalogPage(
            CatalogPage(
                items = listOf(sampleAnime(AnimeProviderId.TIOANIME, "blue-season", "Blue Season")),
                pagination = PaginationInfo(1, 20, 1, 1),
            ),
        )

        assertNull(viewModel.uiState.value.verificationRequest)
        assertNull(viewModel.uiState.value.errorState)
        assertEquals(1, viewModel.uiState.value.results.size)
        assertEquals("Blue Season", viewModel.uiState.value.results.single().title)
    }

    @Test
    fun `waf 403 does not auto-open verification WebView but allows explicit open and dismiss`() = runTest {
        val repo = buildRepository(
            mapOf(
                AnimeProviderId.TIOANIME to {
                    throw ScraperException.Blocked(
                        statusCode = 403,
                        message = "Forbidden",
                        reason = ProviderBlockReason.WAF_OR_FORBIDDEN,
                    )
                },
            ),
        )
        val viewModel = SearchViewModel(repo)
        viewModel.selectProvider(AnimeProviderId.TIOANIME)
        advanceUntilIdle()
        awaitCondition { viewModel.uiState.value.errorState != null }

        assertNull(viewModel.uiState.value.verificationRequest)
        assertTrue(viewModel.uiState.value.errorState?.canVerifyInWebView == true)

        viewModel.openVerificationWebView()
        assertNotNull(viewModel.uiState.value.verificationRequest)
        assertFalse(viewModel.uiState.value.verificationRequest!!.autoOpened)

        viewModel.dismissVerificationWebView()
        assertNull(viewModel.uiState.value.verificationRequest)
    }
}
