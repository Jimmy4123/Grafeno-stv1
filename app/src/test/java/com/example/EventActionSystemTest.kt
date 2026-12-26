package com.example

import com.example.domain.events.ActionResolutionResult
import com.example.domain.events.EventAction
import com.example.domain.events.EventActionClickGuard
import com.example.domain.events.EventActionCodec
import com.example.domain.events.EventActionResolver
import com.example.domain.events.EventContentProcessor
import com.example.domain.events.EventPresentationKind
import com.example.domain.events.EventUpdateClassifier
import com.example.domain.events.InternalDestination
import com.example.domain.events.LinkPlatform
import com.example.domain.events.NewsCategory
import com.example.domain.model.EventCtaType
import com.example.domain.model.EventType
import com.example.domain.model.GlobalEventAnnouncement
import com.example.domain.model.NotificationCtaType
import com.example.domain.model.StoreCategory
import com.example.domain.model.StoreCosmeticItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventActionSystemTest {

    private val sampleCatalog = listOf(
        StoreCosmeticItem(itemId = "drop_obsidian_frame", title = "Marco Obsidiana", category = StoreCategory.FRAME, active = true),
        StoreCosmeticItem(itemId = "hidden_legacy_banner", title = "Banner Oculto", category = StoreCategory.BANNER, active = false),
    )

    @Test
    fun codecRoundtripsTypedActionsWithinLegacyFirestoreSchema() {
        val dropAction = EventAction.OpenStoreItem(
            itemId = "drop_obsidian_frame",
            label = "Ir al DROP",
            isDrop = true,
        )
        val (dropType, dropTarget) = EventActionCodec.encodeForGlobalEvent(dropAction)
        assertEquals(EventCtaType.STORE, dropType)
        assertEquals("drop:drop_obsidian_frame|label=Ir al DROP", dropTarget)
        val decodedDrop = EventActionCodec.decode(dropType, dropTarget) as EventAction.OpenStoreItem
        assertEquals("drop_obsidian_frame", decodedDrop.itemId)
        assertTrue(decodedDrop.isDrop)
        assertEquals("Ir al DROP", decodedDrop.label)

        val categoryAction = EventAction.OpenStoreCategory(StoreCategory.BANNER, "Explorar banners")
        val (catType, catTarget) = EventActionCodec.encodeForGlobalEvent(categoryAction)
        assertEquals(EventCtaType.STORE, catType)
        val decodedCat = EventActionCodec.decode(catType, catTarget) as EventAction.OpenStoreCategory
        assertEquals(StoreCategory.BANNER, decodedCat.category)
        assertEquals("Explorar banners", decodedCat.label)

        val routeAction = EventAction.InternalNavigation(InternalDestination.ECONOMY_MISSIONS, "Ver retos")
        val (routeType, routeTarget) = EventActionCodec.encodeForGlobalEvent(routeAction)
        assertEquals(EventCtaType.PROFILE, routeType)
        val decodedRoute = EventActionCodec.decode(routeType, routeTarget) as EventAction.InternalNavigation
        assertEquals(InternalDestination.ECONOMY_MISSIONS, decodedRoute.destination)
        assertEquals("Ver retos", decodedRoute.label)

        // Pure anime slug stays unprefixed for repository/rule compatibility
        val (animeType, animeTarget) = EventActionCodec.encodeForGlobalEvent(EventAction.OpenAnime("solo-leveling"))
        assertEquals(EventCtaType.ANIME, animeType)
        assertEquals("solo-leveling", animeTarget)

        // External URL stays pure HTTPS URL for Firestore rule validation
        val waLink = EventContentProcessor.classifyAndValidate("https://chat.whatsapp.com/ABC999")
        val (extType, extTarget) = EventActionCodec.encodeForGlobalEvent(EventAction.OpenExternalLink(waLink))
        assertEquals(EventCtaType.EXTERNAL_URL, extType)
        assertEquals("https://chat.whatsapp.com/ABC999", extTarget)

        // Legacy empty STORE target still maps to STORE (not PROFILE)
        val legacyStore = EventActionCodec.decode(EventCtaType.STORE, "") as EventAction.InternalNavigation
        assertEquals(InternalDestination.STORE, legacyStore.destination)

        val legacyNotifStore = EventActionCodec.decodeFromNotification(NotificationCtaType.STORE, "") as EventAction.InternalNavigation
        assertEquals(InternalDestination.STORE, legacyNotifStore.destination)
    }

    @Test
    fun resolverValidatesAndResolvesStoreDropsWithSafeFallback() {
        val validDrop = EventAction.OpenStoreItem("drop_obsidian_frame", isDrop = true)
        assertNull(EventActionResolver.validateForPublish(validDrop, sampleCatalog))
        val ok = EventActionResolver.resolve(validDrop, sampleCatalog) as ActionResolutionResult.ExecuteInternal
        assertEquals(InternalDestination.STORE, ok.destination)
        assertEquals(StoreCategory.FRAME, ok.storeCategory)
        assertEquals("drop_obsidian_frame", ok.highlightItemId)

        // Missing item returns graceful failure with STORE fallback
        val missingDrop = EventAction.OpenStoreItem("drop_deleted_99", isDrop = true)
        assertNotNull(EventActionResolver.validateForPublish(missingDrop, sampleCatalog))
        val failMissing = EventActionResolver.resolve(missingDrop, sampleCatalog) as ActionResolutionResult.Failed
        assertEquals(InternalDestination.STORE, failMissing.fallbackDestination)

        // Inactive item returns graceful failure with STORE fallback
        val inactiveItem = EventAction.OpenStoreItem("hidden_legacy_banner", isDrop = false)
        assertNotNull(EventActionResolver.validateForPublish(inactiveItem, sampleCatalog))
        val failInactive = EventActionResolver.resolve(inactiveItem, sampleCatalog) as ActionResolutionResult.Failed
        assertEquals(InternalDestination.STORE, failInactive.fallbackDestination)

        // Invalid anime slug falls back to SEARCH
        val badAnime = EventAction.OpenAnime("invalid slug!!!")
        assertNotNull(EventActionResolver.validateForPublish(badAnime))
        val failAnime = EventActionResolver.resolve(badAnime, sampleCatalog) as ActionResolutionResult.Failed
        assertEquals(InternalDestination.SEARCH, failAnime.fallbackDestination)

        // Unsafe external link is blocked
        val badLink = EventContentProcessor.classifyAndValidate("javascript:alert(1)")
        val badExtAction = EventAction.OpenExternalLink(badLink)
        assertNotNull(EventActionResolver.validateForPublish(badExtAction))
        assertTrue(EventActionResolver.resolve(badExtAction, sampleCatalog) is ActionResolutionResult.Failed)
    }

    @Test
    fun clickGuardBlocksRapidDoubleTap() {
        var now = 1_000L
        val guard = EventActionClickGuard(minIntervalMs = 500L, clockMs = { now })
        assertTrue(guard.allow("evt_1"))
        now = 1_200L
        assertFalse(guard.allow("evt_1"))
        assertTrue(guard.allow("evt_2"))
        now = 1_750L
        assertTrue(guard.allow("evt_2"))
    }

    @Test
    fun updateClassifierSeparatesApkUpdatesFromInAppNewsAndCountsUnread() {
        val apkUpdate = GlobalEventAnnouncement(
            eventId = "apk_1",
            eventType = EventType.UPDATE,
            title = "Grafeno ST 20.0",
            message = "Nueva APK disponible",
            badgeLabel = "Actualización",
            targetVersionName = "20.0",
            githubUrl = "https://github.com/grafenost/app/releases",
            updatedAtMs = 100L,
        )
        val contentUpdate = GlobalEventAnnouncement(
            eventId = "news_1",
            eventType = EventType.ANNOUNCEMENT,
            title = "Mejoras de tarjetas",
            message = "Ahora los enlaces de WhatsApp se muestran como tarjetas",
            badgeLabel = "Novedad",
            updatedAtMs = 200L,
        )
        val whatsappEvent = GlobalEventAnnouncement(
            eventId = "wa_1",
            eventType = EventType.ANNOUNCEMENT,
            title = "Comunidad WhatsApp",
            message = "Únete en https://chat.whatsapp.com/ABC123",
            badgeLabel = "Evento",
            updatedAtMs = 300L,
        )
        val urgentEvent = GlobalEventAnnouncement(
            eventId = "urg_1",
            eventType = EventType.ANNOUNCEMENT,
            title = "Aviso crítico",
            message = "Revisa tu conexión",
            badgeLabel = "Urgente",
            priority = 95,
            updatedAtMs = 50L,
        )

        assertEquals(EventPresentationKind.APK_UPDATE, EventUpdateClassifier.presentationKindOf(apkUpdate))
        assertEquals(NewsCategory.APP_APK, EventUpdateClassifier.newsCategoryOf(apkUpdate))

        assertEquals(EventPresentationKind.CONTENT_UPDATE, EventUpdateClassifier.presentationKindOf(contentUpdate))
        assertEquals(NewsCategory.FEATURES_AND_FIXES, EventUpdateClassifier.newsCategoryOf(contentUpdate))

        assertEquals(EventPresentationKind.EXTERNAL_LINK, EventUpdateClassifier.presentationKindOf(whatsappEvent))
        assertEquals(NewsCategory.EVENTS, EventUpdateClassifier.newsCategoryOf(whatsappEvent))

        val sorted = EventUpdateClassifier.sortForDisplay(listOf(contentUpdate, whatsappEvent, apkUpdate, urgentEvent))
        assertEquals(listOf("urg_1", "apk_1", "wa_1", "news_1"), sorted.map { it.eventId })

        assertEquals(2, EventUpdateClassifier.countUnread(sorted, seenIds = setOf("urg_1", "apk_1")))

        val extOk = EventActionResolver.resolve(
            EventAction.OpenExternalLink(EventContentProcessor.classifyAndValidate("https://chat.whatsapp.com/ABC123")),
        ) as ActionResolutionResult.ExecuteExternal
        assertEquals(LinkPlatform.WHATSAPP, extOk.platform)
    }
}
