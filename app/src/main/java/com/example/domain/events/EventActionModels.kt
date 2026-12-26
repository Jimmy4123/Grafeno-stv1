package com.example.domain.events

import com.example.core.network.UrlSecurity
import com.example.domain.model.EventCtaType
import com.example.domain.model.EventType
import com.example.domain.model.GlobalEventAnnouncement
import com.example.domain.model.NotificationCtaType
import com.example.domain.model.StoreCategory
import com.example.domain.model.StoreCosmeticItem

/**
 * Closed, strictly allowlisted set of internal Grafeno ST navigation destinations.
 * External free-text URLs can NEVER select or execute these destinations.
 */
enum class InternalDestination(
    val key: String,
    val label: String,
    val defaultButtonLabel: String,
    val description: String,
) {
    HOME("HOME", "Inicio", "Ir a Inicio", "Pantalla principal"),
    SEARCH("SEARCH", "Explorar", "Explorar catálogo", "Catálogo y buscador"),
    COLLECTION("COLLECTION", "Mi lista", "Abrir Mi lista", "Favoritos y seguimiento"),
    STATS("STATS", "Actividad", "Ver actividad", "Estadísticas de visualización"),
    PROFILE("PROFILE", "Perfil", "Ir a perfil", "Tu perfil de usuario"),
    STORE("STORE", "Tienda", "Ir a Tienda", "Catálogo de cosméticos"),
    INVENTORY("INVENTORY", "Inventario", "Ver inventario", "Tus artículos y ajustes"),
    COMMUNITY("COMMUNITY", "Comunidad", "Ver comunidad", "Perfiles públicos"),
    SETTINGS("SETTINGS", "Ajustes", "Abrir ajustes", "Configuración de la app"),
    APPEARANCE("APPEARANCE", "Apariencia", "Personalizar tema", "Estudio de apariencia"),
    ECONOMY_OVERVIEW("ECONOMY_OVERVIEW", "Economía", "Abrir Economía", "Resumen de puntos"),
    ECONOMY_COMMUNITY("ECONOMY_COMMUNITY", "Encuestas y comunidad", "Ver encuestas", "Votaciones y eventos"),
    ECONOMY_CLUBS("ECONOMY_CLUBS", "Clubes", "Explorar clubes", "Clubes de la comunidad"),
    ECONOMY_AUCTIONS("ECONOMY_AUCTIONS", "Subastas", "Ver subastas", "Subastas activas"),
    ECONOMY_MISSIONS("ECONOMY_MISSIONS", "Misiones", "Ver misiones", "Objetivos y recompensas"),
    ECONOMY_RANKINGS("ECONOMY_RANKINGS", "Rankings", "Ver salón", "Clasificación global"),
    NEWS_FEED("NEWS_FEED", "Novedades", "Ver novedades", "Centro de anuncios y cambios");

    companion object {
        fun fromKeyOrNull(raw: String?): InternalDestination? {
            val clean = raw?.trim()?.uppercase().orEmpty()
            return entries.firstOrNull { it.key == clean || it.name == clean }
        }
    }
}

/**
 * Typed action contract separating internal Grafeno ST navigation from validated external links.
 */
sealed interface EventAction {
    val label: String

    data class InternalNavigation(
        val destination: InternalDestination,
        override val label: String = destination.defaultButtonLabel,
        val targetId: String? = null,
    ) : EventAction

    data class OpenStoreItem(
        val itemId: String,
        val isDrop: Boolean = false,
        override val label: String = if (isDrop) "Ver DROP" else "Ver producto",
    ) : EventAction

    data class OpenStoreCategory(
        val category: StoreCategory,
        override val label: String = "Ver ${category.label}",
    ) : EventAction

    data class OpenAnime(
        val slug: String,
        override val label: String = "Ver anime",
    ) : EventAction

    data class OpenExternalLink(
        val link: ProcessedLink,
        override val label: String = link.actionLabel,
    ) : EventAction
}

/**
 * Result produced by [EventActionResolver]. Guarantees safe fallback and diagnostic messages
 * when a target is missing, inactive, incompatible, or unsafe.
 */
sealed interface ActionResolutionResult {
    data class ExecuteInternal(
        val destination: InternalDestination,
        val targetId: String? = null,
        val storeCategory: StoreCategory? = null,
        val highlightItemId: String? = null,
        val animeSlug: String? = null,
    ) : ActionResolutionResult

    data class ExecuteExternal(
        val safeUrl: String,
        val platform: LinkPlatform,
        val title: String,
    ) : ActionResolutionResult

    data class Failed(
        val reason: String,
        val fallbackDestination: InternalDestination? = null,
        val fallbackLabel: String? = null,
    ) : ActionResolutionResult
}

/**
 * Backward-compatible codec that serializes typed [EventAction] targets inside the existing
 * Firestore `global_events` (`ctaType`, `ctaTarget`) schema without requiring breaking rule changes.
 *
 * Wire format:
 * - `STORE` + `""` -> Open Store tab
 * - `STORE` + `"drop:<itemId>"` (optional `|label=<text>`) -> Open Store highlighting exact DROP
 * - `STORE` + `"item:<itemId>"` (optional `|label=<text>`) -> Open Store highlighting exact product
 * - `STORE` + `"category:<STORE_CATEGORY>"` (optional `|label=<text>`) -> Open Store filtered by category
 * - `PROFILE` + `""` -> Open Profile tab
 * - `PROFILE` + `"route:<INTERNAL_DEST>"` (optional `|label=<text>`) -> Navigate to exact allowlisted screen
 * - `ANIME` + `"<slug>"` -> Pure slug (keeps full compatibility with existing Firestore/repo checks)
 * - `EXTERNAL_URL` + `"https://..."` -> Pure HTTPS URL (keeps full compatibility with Firestore URL rule)
 */
object EventActionCodec {
    private const val PREFIX_DROP = "drop:"
    private const val PREFIX_ITEM = "item:"
    private const val PREFIX_CATEGORY = "category:"
    private const val PREFIX_ROUTE = "route:"
    private const val LABEL_TOKEN = "|label="
    private const val MAX_CUSTOM_LABEL = 28

    fun encodeForGlobalEvent(action: EventAction?): Pair<EventCtaType, String> {
        if (action == null) return EventCtaType.NONE to ""
        return when (action) {
            is EventAction.OpenStoreItem -> {
                val cleanId = sanitizeItemId(action.itemId)
                val prefix = if (action.isDrop) PREFIX_DROP else PREFIX_ITEM
                val defaultLbl = if (action.isDrop) "Ver DROP" else "Ver producto"
                EventCtaType.STORE to appendOptionalLabel("$prefix$cleanId", action.label, defaultLbl)
            }
            is EventAction.OpenStoreCategory -> {
                val defaultLbl = "Ver ${action.category.label}"
                EventCtaType.STORE to appendOptionalLabel(
                    "$PREFIX_CATEGORY${action.category.name}",
                    action.label,
                    defaultLbl,
                )
            }
            is EventAction.InternalNavigation -> when (action.destination) {
                InternalDestination.STORE -> {
                    val base = if (action.label.isNotBlank() && action.label != InternalDestination.STORE.defaultButtonLabel) {
                        appendOptionalLabel("$PREFIX_ROUTE${InternalDestination.STORE.key}", action.label, InternalDestination.STORE.defaultButtonLabel)
                    } else {
                        ""
                    }
                    EventCtaType.STORE to base
                }
                InternalDestination.PROFILE -> {
                    val base = if (action.label.isNotBlank() && action.label != InternalDestination.PROFILE.defaultButtonLabel) {
                        appendOptionalLabel("$PREFIX_ROUTE${InternalDestination.PROFILE.key}", action.label, InternalDestination.PROFILE.defaultButtonLabel)
                    } else {
                        ""
                    }
                    EventCtaType.PROFILE to base
                }
                else -> {
                    val base = appendOptionalLabel(
                        "$PREFIX_ROUTE${action.destination.key}",
                        action.label,
                        action.destination.defaultButtonLabel,
                    )
                    EventCtaType.PROFILE to base
                }
            }
            is EventAction.OpenAnime -> {
                val slug = UrlSecurity.sanitizeSlug(action.slug).orEmpty()
                EventCtaType.ANIME to slug
            }
            is EventAction.OpenExternalLink -> {
                val safe = UrlSecurity.validatePublicHttpsUrl(action.link.safeUrl ?: action.link.rawUrl).orEmpty()
                EventCtaType.EXTERNAL_URL to safe
            }
        }
    }

    fun decodeFromGlobalEvent(event: GlobalEventAnnouncement): EventAction? =
        decode(event.ctaType, event.ctaTarget)

    fun decode(ctaType: EventCtaType, rawTarget: String): EventAction? {
        val trimmed = rawTarget.trim()
        return when (ctaType) {
            EventCtaType.NONE -> null
            EventCtaType.STORE -> decodeStoreTarget(trimmed)
            EventCtaType.PROFILE -> decodeProfileOrRouteTarget(trimmed)
            EventCtaType.ANIME -> {
                val slug = UrlSecurity.sanitizeSlug(trimmed)
                if (slug != null) {
                    EventAction.OpenAnime(slug = slug, label = "Ver anime")
                } else {
                    EventAction.OpenAnime(slug = trimmed, label = "Ver anime")
                }
            }
            EventCtaType.EXTERNAL_URL -> {
                if (trimmed.isBlank()) return null
                val processed = EventContentProcessor.classifyAndValidate(trimmed)
                EventAction.OpenExternalLink(link = processed, label = processed.actionLabel)
            }
        }
    }

    fun decodeFromNotification(ctaType: NotificationCtaType, rawTarget: String): EventAction? {
        val trimmed = rawTarget.trim()
        return when (ctaType) {
            NotificationCtaType.NONE -> null
            NotificationCtaType.HOME -> EventAction.InternalNavigation(InternalDestination.HOME)
            NotificationCtaType.STORE -> decodeStoreTarget(trimmed)
            NotificationCtaType.PROFILE -> decodeProfileOrRouteTarget(trimmed)
            NotificationCtaType.ANIME -> EventAction.OpenAnime(slug = trimmed, label = "Ver anime")
            NotificationCtaType.EXTERNAL_URL -> {
                if (trimmed.isBlank()) return null
                val processed = EventContentProcessor.classifyAndValidate(trimmed)
                EventAction.OpenExternalLink(link = processed, label = processed.actionLabel)
            }
        }
    }

    private fun decodeStoreTarget(raw: String): EventAction {
        if (raw.isEmpty()) {
            return EventAction.InternalNavigation(InternalDestination.STORE)
        }
        val (targetBody, customLabel) = splitTargetAndLabel(raw)
        return when {
            targetBody.startsWith(PREFIX_DROP, ignoreCase = true) -> {
                val id = sanitizeItemId(targetBody.substring(PREFIX_DROP.length))
                if (id.isNotEmpty()) {
                    EventAction.OpenStoreItem(
                        itemId = id,
                        label = customLabel ?: "Ver DROP",
                        isDrop = true,
                    )
                } else {
                    EventAction.InternalNavigation(
                        destination = InternalDestination.STORE,
                        label = customLabel ?: InternalDestination.STORE.defaultButtonLabel,
                    )
                }
            }
            targetBody.startsWith(PREFIX_ITEM, ignoreCase = true) -> {
                val id = sanitizeItemId(targetBody.substring(PREFIX_ITEM.length))
                if (id.isNotEmpty()) {
                    EventAction.OpenStoreItem(
                        itemId = id,
                        label = customLabel ?: "Ver producto",
                        isDrop = false,
                    )
                } else {
                    EventAction.InternalNavigation(
                        destination = InternalDestination.STORE,
                        label = customLabel ?: InternalDestination.STORE.defaultButtonLabel,
                    )
                }
            }
            targetBody.startsWith(PREFIX_CATEGORY, ignoreCase = true) -> {
                val catRaw = targetBody.substring(PREFIX_CATEGORY.length).trim()
                val category = StoreCategory.entries.firstOrNull { it.name.equals(catRaw, ignoreCase = true) }
                    ?: StoreCategory.ALL
                EventAction.OpenStoreCategory(
                    category = category,
                    label = customLabel ?: "Ver ${category.label}",
                )
            }
            targetBody.startsWith(PREFIX_ROUTE, ignoreCase = true) -> {
                val destKey = targetBody.substring(PREFIX_ROUTE.length)
                val dest = InternalDestination.fromKeyOrNull(destKey) ?: InternalDestination.STORE
                EventAction.InternalNavigation(
                    destination = dest,
                    label = customLabel ?: dest.defaultButtonLabel,
                )
            }
            else -> {
                // Tolerant fallback: legacy plain text inside STORE target opens the store cleanly.
                EventAction.InternalNavigation(
                    destination = InternalDestination.STORE,
                    label = customLabel ?: InternalDestination.STORE.defaultButtonLabel,
                )
            }
        }
    }

    private fun decodeProfileOrRouteTarget(raw: String): EventAction {
        if (raw.isEmpty()) {
            return EventAction.InternalNavigation(InternalDestination.PROFILE)
        }
        val (targetBody, customLabel) = splitTargetAndLabel(raw)
        if (targetBody.startsWith(PREFIX_ROUTE, ignoreCase = true)) {
            val destKey = targetBody.substring(PREFIX_ROUTE.length)
            val dest = InternalDestination.fromKeyOrNull(destKey) ?: InternalDestination.PROFILE
            return EventAction.InternalNavigation(
                destination = dest,
                label = customLabel ?: dest.defaultButtonLabel,
            )
        }
        val directDest = InternalDestination.fromKeyOrNull(targetBody)
        return EventAction.InternalNavigation(
            destination = directDest ?: InternalDestination.PROFILE,
            label = customLabel ?: (directDest ?: InternalDestination.PROFILE).defaultButtonLabel,
        )
    }

    private fun splitTargetAndLabel(raw: String): Pair<String, String?> {
        val idx = raw.indexOf(LABEL_TOKEN)
        if (idx < 0) return raw.trim() to null
        val body = raw.substring(0, idx).trim()
        val label = raw.substring(idx + LABEL_TOKEN.length)
            .trim()
            .replace('|', ' ')
            .take(MAX_CUSTOM_LABEL)
            .ifBlank { null }
        return body to label
    }

    private fun appendOptionalLabel(base: String, label: String, defaultLabel: String): String {
        val clean = label.trim().replace('|', ' ').take(MAX_CUSTOM_LABEL)
        if (clean.isEmpty() || clean.equals(defaultLabel, ignoreCase = true)) {
            return base.take(400)
        }
        return "$base$LABEL_TOKEN$clean".take(400)
    }

    fun sanitizeItemId(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(128)
}

/**
 * Centralized validator and resolver for all typed [EventAction] instances.
 * Prevents dead taps, validates destination existence against live store items,
 * enforces safe HTTPS external URL opening, and provides controlled fallbacks.
 */
object EventActionResolver {

    /**
     * Pre-publish validation used by the Admin Event Editor and repository layer.
     * Returns a user-readable error string if invalid, or `null` when valid.
     */
    fun validateForPublish(
        action: EventAction?,
        availableStoreItems: List<StoreCosmeticItem>? = null,
    ): String? {
        if (action == null) return null
        return when (action) {
            is EventAction.InternalNavigation -> null
            is EventAction.OpenStoreCategory -> null
            is EventAction.OpenStoreItem -> {
                val id = EventActionCodec.sanitizeItemId(action.itemId)
                if (id.isEmpty()) {
                    "Selecciona un artículo o DROP válido de la tienda."
                } else if (availableStoreItems != null && availableStoreItems.isNotEmpty()) {
                    val found = availableStoreItems.firstOrNull { it.itemId == id }
                    when {
                        found == null -> "El artículo seleccionado ($id) no existe en el catálogo actual."
                        !found.active -> "El artículo \"${found.title}\" está oculto. Actívalo antes de enlazarlo."
                        else -> null
                    }
                } else {
                    null
                }
            }
            is EventAction.OpenAnime -> {
                if (UrlSecurity.sanitizeSlug(action.slug) == null) {
                    "Indica un slug de anime válido (solo letras, números, guiones)."
                } else {
                    null
                }
            }
            is EventAction.OpenExternalLink -> {
                val safe = UrlSecurity.validatePublicHttpsUrl(action.link.safeUrl ?: action.link.rawUrl)
                if (safe == null) {
                    action.link.invalidReason ?: "El enlace debe ser una URL pública https:// válida."
                } else {
                    null
                }
            }
        }
    }

    /**
     * Runtime resolution executed when a user taps an event or notification CTA button.
     */
    fun resolve(
        action: EventAction?,
        storeCatalog: List<StoreCosmeticItem> = emptyList(),
    ): ActionResolutionResult {
        if (action == null) {
            return ActionResolutionResult.Failed(reason = "Este evento no tiene una acción configurada.")
        }
        return when (action) {
            is EventAction.InternalNavigation -> ActionResolutionResult.ExecuteInternal(
                destination = action.destination,
                targetId = action.targetId,
            )
            is EventAction.OpenStoreCategory -> ActionResolutionResult.ExecuteInternal(
                destination = InternalDestination.STORE,
                storeCategory = action.category,
            )
            is EventAction.OpenStoreItem -> {
                val cleanId = EventActionCodec.sanitizeItemId(action.itemId)
                if (cleanId.isEmpty()) {
                    return ActionResolutionResult.Failed(
                        reason = "El identificador del producto ya no es válido.",
                        fallbackDestination = InternalDestination.STORE,
                        fallbackLabel = "Ir a la tienda",
                    )
                }
                if (storeCatalog.isNotEmpty()) {
                    val item = storeCatalog.firstOrNull { it.itemId == cleanId }
                    if (item == null || !item.active) {
                        return ActionResolutionResult.Failed(
                            reason = if (action.isDrop) {
                                "Este DROP ya no está disponible en la tienda."
                            } else {
                                "Este producto ya no está disponible en la tienda."
                            },
                            fallbackDestination = InternalDestination.STORE,
                            fallbackLabel = "Ver tienda",
                        )
                    }
                    return ActionResolutionResult.ExecuteInternal(
                        destination = InternalDestination.STORE,
                        storeCategory = item.category,
                        highlightItemId = item.itemId,
                    )
                }
                // Catalog still loading remotely: navigate directly to Store with the highlight request intact.
                ActionResolutionResult.ExecuteInternal(
                    destination = InternalDestination.STORE,
                    highlightItemId = cleanId,
                )
            }
            is EventAction.OpenAnime -> {
                val slug = UrlSecurity.sanitizeSlug(action.slug)
                    ?: return ActionResolutionResult.Failed(
                        reason = "La ficha de anime ya no está disponible o el enlace es inválido.",
                        fallbackDestination = InternalDestination.SEARCH,
                        fallbackLabel = "Explorar catálogo",
                    )
                ActionResolutionResult.ExecuteInternal(
                    destination = InternalDestination.HOME,
                    animeSlug = slug,
                )
            }
            is EventAction.OpenExternalLink -> {
                val safeUrl = UrlSecurity.validatePublicHttpsUrl(action.link.safeUrl ?: action.link.rawUrl)
                    ?: return ActionResolutionResult.Failed(
                        reason = action.link.invalidReason ?: "El enlace externo no es seguro o es inválido.",
                    )
                ActionResolutionResult.ExecuteExternal(
                    safeUrl = safeUrl,
                    platform = action.link.platform,
                    title = action.link.displayTitle,
                )
            }
        }
    }
}

/**
 * Simple thread-safe tap guard to prevent duplicate navigations from rapid double-taps
 * on event cards, link cards, or notification CTAs.
 */
class EventActionClickGuard(
    private val minIntervalMs: Long = 500L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var lastKey: String = ""

    @Volatile
    private var lastAtMs: Long = 0L

    fun allow(key: String): Boolean {
        val now = clockMs()
        if (lastKey == key && (now - lastAtMs) < minIntervalMs) return false
        lastKey = key
        lastAtMs = now
        return true
    }

    fun reset() {
        lastKey = ""
        lastAtMs = 0L
    }
}

/**
 * Convenience helper for checking whether an event represents an APK release update vs
 * an in-app content/news update.
 */
fun GlobalEventAnnouncement.isApkReleaseUpdate(): Boolean =
    eventType == EventType.UPDATE &&
        (targetVersionName.isNotBlank() || targetVersionCode > 0 || githubUrl.isNotBlank() || secondaryCtaUrl.isNotBlank())
