package com.example

import com.example.data.remote.firebase.GlobalEventAnnouncementDoc
import com.example.domain.events.ActionResolutionResult
import com.example.domain.events.EventAction
import com.example.domain.events.EventActionCodec
import com.example.domain.events.EventActionResolver
import com.example.domain.events.EventContentProcessor
import com.example.domain.events.EventPresentationKind
import com.example.domain.events.EventUpdateClassifier
import com.example.domain.events.InternalDestination
import com.example.domain.events.LinkPlatform
import com.example.domain.model.EventCtaType
import com.example.domain.model.EventDisplayLocation
import com.example.domain.model.EventType
import com.example.domain.model.GlobalEventAnnouncement
import com.example.domain.model.StoreCategory
import com.example.domain.model.StoreCosmeticItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration tests verifying the end-to-end flow:
 * Admin composer -> EventActionCodec -> Firestore DTO & rule bounds -> toDomain()
 * -> EventContentProcessor -> EventActionResolver.
 */
class EventsIntegrationFlowTest {

    private val allowedFirestoreKeys = setOf(
        "eventId", "title", "message", "badgeLabel", "accentColorHex", "bonusPointsHint",
        "active", "pinned", "startsAtMs", "endsAtMs", "priority", "targetAudience",
        "ctaType", "ctaTarget", "eventType", "displayLocations", "targetVersionName",
        "targetVersionCode", "hideIfUpToDate", "githubUrl", "secondaryCtaLabel",
        "secondaryCtaUrl", "createdBy", "updatedAtMs", "createdAt", "updatedAt",
    )

    private val allowedCtaTypes = setOf("NONE", "STORE", "PROFILE", "ANIME", "EXTERNAL_URL")

    private val liveCatalog = listOf(
        StoreCosmeticItem(
            itemId = "frame_eclipse_drop",
            title = "Marco Eclipse",
            category = StoreCategory.FRAME,
            active = true,
            featured = true,
        ),
    )

    @Test
    fun whatsappEventFlow_persistsValidFirestoreMapAndRendersPlatformLinkCard() {
        val rawMessage = "Únete a nuestro grupo de WhatsApp para conocer las novedades de Grafeno ST.\nhttps://chat.whatsapp.com/GrafenoSTGroup123"
        val created = GlobalEventAnnouncement(
            eventId = "evt_wa_01",
            title = "Comunidad Grafeno ST",
            message = rawMessage,
            badgeLabel = "Evento",
            accentColorHex = "#25D366",
            displayLocations = setOf(EventDisplayLocation.HOME, EventDisplayLocation.PROFILE),
        )

        val doc = GlobalEventAnnouncementDoc.fromDomain(created, "evt_wa_01", "admin@example.com")
        val createMap = doc.toCreateMap("admin@example.com")
        assertTrue(allowedFirestoreKeys.containsAll(createMap.keys))
        assertTrue(createMap["ctaType"] in allowedCtaTypes)
        assertTrue((createMap["message"] as String).length <= 280)

        val restored = doc.toDomain()
        val processed = EventContentProcessor.process(restored.message)
        assertEquals(1, processed.links.size)
        assertEquals(LinkPlatform.WHATSAPP, processed.links.first().platform)
        assertEquals("Comunidad de Grafeno ST", processed.links.first().displayTitle)
        assertEquals("Abrir grupo", processed.links.first().actionLabel)
        assertFalse(processed.cleanedText.contains("https://chat.whatsapp.com/"))
        assertEquals(EventPresentationKind.EXTERNAL_LINK, EventUpdateClassifier.presentationKindOf(restored))
    }

    @Test
    fun dropEventFlow_navigatesToExactStoreItemAndHandlesRemovalGracefully() {
        val action = EventAction.OpenStoreItem(
            itemId = "frame_eclipse_drop",
            label = "Ir al DROP",
            isDrop = true,
        )
        val (ctaType, ctaTarget) = EventActionCodec.encodeForGlobalEvent(action)
        val created = GlobalEventAnnouncement(
            eventId = "evt_drop_01",
            title = "Nuevo DROP: Marco Eclipse",
            message = "Disponible por tiempo limitado en la tienda.",
            badgeLabel = "Drop",
            ctaType = ctaType,
            ctaTarget = ctaTarget,
            displayLocations = setOf(EventDisplayLocation.HOME, EventDisplayLocation.STORE),
        )

        val doc = GlobalEventAnnouncementDoc.fromDomain(created, "evt_drop_01", "admin@example.com")
        val updateMap = doc.toUpdateMap()
        assertTrue(allowedFirestoreKeys.containsAll(updateMap.keys))
        assertEquals(EventCtaType.STORE.name, updateMap["ctaType"])
        assertTrue((updateMap["ctaTarget"] as String).length <= 400)

        val restored = doc.toDomain()
        val decoded = EventActionCodec.decodeFromGlobalEvent(restored)
        assertTrue(decoded is EventAction.OpenStoreItem)
        assertEquals(EventPresentationKind.DROP, EventUpdateClassifier.presentationKindOf(restored))

        // Live catalog contains the DROP -> opens Store directly on that item and category
        val resolved = EventActionResolver.resolve(decoded, liveCatalog) as ActionResolutionResult.ExecuteInternal
        assertEquals(InternalDestination.STORE, resolved.destination)
        assertEquals(StoreCategory.FRAME, resolved.storeCategory)
        assertEquals("frame_eclipse_drop", resolved.highlightItemId)

        // If the DROP is later removed from catalog -> safe fallback to STORE instead of dead tap
        val removedCatalog = listOf(StoreCosmeticItem(itemId = "other_item", title = "Otro", active = true))
        val fallback = EventActionResolver.resolve(decoded, removedCatalog) as ActionResolutionResult.Failed
        assertEquals(InternalDestination.STORE, fallback.fallbackDestination)
    }

    @Test
    fun apkUpdateFlow_keepsPureHttpsUrlsAndSeparatesFromContentNews() {
        val update = GlobalEventAnnouncement(
            eventId = "evt_apk_20",
            eventType = EventType.UPDATE,
            title = "Grafeno ST v20.0",
            message = "Mejoras de reproducción, estabilidad y nueva vista de eventos.",
            badgeLabel = "Actualización",
            targetVersionName = "20.0",
            targetVersionCode = 200,
            githubUrl = "https://github.com/grafenost/releases/tag/v20.0",
            secondaryCtaLabel = "MediaFire",
            secondaryCtaUrl = "https://www.mediafire.com/file/grafenost20",
        )
        val doc = GlobalEventAnnouncementDoc.fromDomain(update, "evt_apk_20", "admin@example.com")
        val createMap = doc.toCreateMap("admin@example.com")
        assertTrue(allowedFirestoreKeys.containsAll(createMap.keys))
        assertEquals("UPDATE", createMap["eventType"])
        assertEquals(EventPresentationKind.APK_UPDATE, EventUpdateClassifier.presentationKindOf(doc.toDomain()))
    }
}
