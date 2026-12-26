package com.example.domain.events

import com.example.domain.model.EventType
import com.example.domain.model.GlobalEventAnnouncement

/**
 * Visual presentation archetypes for adaptive Grafeno ST event cards.
 * Keeps cards proportional to their content and prevents treating every notice identically.
 */
enum class EventPresentationKind(val label: String) {
    INFO("Informativo"),
    ACTION("Acción"),
    EXTERNAL_LINK("Enlace externo"),
    PROMO("Promoción"),
    DROP("Drop"),
    APK_UPDATE("Actualización APK"),
    CONTENT_UPDATE("Novedad"),
    URGENT("Urgente"),
    MAINTENANCE("Mantenimiento");
}

/**
 * Distinguishes news/content updates cleanly from binary APK updates.
 */
enum class NewsCategory(val label: String) {
    ALL("Todo"),
    APP_APK("App / APK"),
    FEATURES_AND_FIXES("Novedades"),
    DROPS_AND_PROMOS("Drops y promos"),
    EVENTS("Eventos"),
    MAINTENANCE("Mantenimiento"),
}

/**
 * Pure Kotlin classifier that maps any [GlobalEventAnnouncement] (legacy or modern)
 * into a rich [EventPresentationKind] and [NewsCategory] without mutating stored data.
 */
object EventUpdateClassifier {

    fun presentationKindOf(
        event: GlobalEventAnnouncement,
        processedContent: ProcessedEventContent = EventContentProcessor.process(event.message),
        decodedAction: EventAction? = EventActionCodec.decodeFromGlobalEvent(event),
    ): EventPresentationKind {
        val badgeLower = event.badgeLabel.trim().lowercase()
        val titleLower = event.title.trim().lowercase()
        val combined = "$badgeLower $titleLower"

        return when {
            event.isApkReleaseUpdate() -> EventPresentationKind.APK_UPDATE
            badgeLower == "urgente" || event.priority >= 90 -> EventPresentationKind.URGENT
            badgeLower == "mantenimiento" || "mantenimiento" in combined -> EventPresentationKind.MAINTENANCE
            badgeLower == "drop" || (decodedAction is EventAction.OpenStoreItem && decodedAction.isDrop) -> EventPresentationKind.DROP
            event.eventType == EventType.UPDATE ||
                badgeLower in setOf("novedad", "función", "corrección", "mejora", "interfaz", "rendimiento", "contenido") ->
                EventPresentationKind.CONTENT_UPDATE
            badgeLower in setOf("promo", "bono", "descuento", "oferta") || event.bonusPointsHint > 0 ->
                EventPresentationKind.PROMO
            decodedAction is EventAction.OpenExternalLink || processedContent.hasEmbeddedLinks ->
                EventPresentationKind.EXTERNAL_LINK
            decodedAction != null -> EventPresentationKind.ACTION
            else -> EventPresentationKind.INFO
        }
    }

    fun newsCategoryOf(
        event: GlobalEventAnnouncement,
        kind: EventPresentationKind = presentationKindOf(event),
    ): NewsCategory = when (kind) {
        EventPresentationKind.APK_UPDATE -> NewsCategory.APP_APK
        EventPresentationKind.CONTENT_UPDATE -> NewsCategory.FEATURES_AND_FIXES
        EventPresentationKind.DROP, EventPresentationKind.PROMO -> NewsCategory.DROPS_AND_PROMOS
        EventPresentationKind.MAINTENANCE -> NewsCategory.MAINTENANCE
        EventPresentationKind.URGENT,
        EventPresentationKind.INFO,
        EventPresentationKind.ACTION,
        EventPresentationKind.EXTERNAL_LINK,
        -> NewsCategory.EVENTS
    }

    fun countUnread(events: List<GlobalEventAnnouncement>, seenIds: Set<String>): Int =
        events.count { it.eventId.isNotBlank() && it.eventId !in seenIds }

    /**
     * Sorts events prioritizing:
     * 1. Urgent / high priority (90+)
     * 2. APK release updates
     * 3. Explicit priority value
     * 4. Pinned state
     * 5. Most recently updated
     */
    fun sortForDisplay(events: List<GlobalEventAnnouncement>): List<GlobalEventAnnouncement> =
        events.sortedWith(
            compareByDescending<GlobalEventAnnouncement> { it.priority >= 90 }
                .thenByDescending { it.isApkReleaseUpdate() }
                .thenByDescending { it.priority }
                .thenByDescending { it.pinned }
                .thenByDescending { it.updatedAtMs },
        )
}
