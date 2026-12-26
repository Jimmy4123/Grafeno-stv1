package com.example.ui.screens.admin

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.network.UrlSecurity
import com.example.domain.events.EventAction
import com.example.domain.events.EventContentProcessor
import com.example.domain.events.InternalDestination
import com.example.domain.model.StoreCategory
import com.example.domain.model.StoreCosmeticItem
import com.example.ui.components.events.ExternalLinkCard
import com.example.ui.components.events.InvalidLinkNoticeChip
import com.example.ui.theme.KoriPalette
import com.example.ui.theme.LocalArcticTheme

enum class AdminEventActionMode(val label: String) {
    NONE("Sin botón"),
    INTERNAL("Pantalla interna"),
    STORE_ITEM("DROP / Producto"),
    STORE_CATEGORY("Categoría tienda"),
    ANIME("Anime"),
    EXTERNAL_URL("Enlace externo"),
}

fun actionModeOf(action: EventAction?): AdminEventActionMode = when (action) {
    null -> AdminEventActionMode.NONE
    is EventAction.InternalNavigation -> AdminEventActionMode.INTERNAL
    is EventAction.OpenStoreItem -> AdminEventActionMode.STORE_ITEM
    is EventAction.OpenStoreCategory -> AdminEventActionMode.STORE_CATEGORY
    is EventAction.OpenAnime -> AdminEventActionMode.ANIME
    is EventAction.OpenExternalLink -> AdminEventActionMode.EXTERNAL_URL
}

/**
 * Visual, type-safe action constructor for the Admin Event Composer.
 * Eliminates manual route strings or malformed targets by allowing admins to pick
 * allowlisted destinations, real store DROPs/products, categories, anime slugs, or
 * auto-classified external HTTPS links with live preview.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdminEventActionBuilder(
    action: EventAction?,
    availableStoreItems: List<StoreCosmeticItem>,
    onActionChange: (EventAction?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val presetTheme = LocalArcticTheme.current
    val mode = actionModeOf(action)
    var itemSearchQuery by remember { mutableStateOf("") }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Link,
                contentDescription = null,
                tint = presetTheme.primaryAccent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Acción principal del evento (CTA)",
                style = MaterialTheme.typography.labelLarge,
                color = KoriPalette.TextPrimary,
            )
        }

        // Action mode chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AdminEventActionMode.entries.forEach { option ->
                EventFilterChip(
                    label = option.label,
                    selected = mode == option,
                    accent = presetTheme.primaryAccent,
                ) {
                    if (option != mode) {
                        val next = when (option) {
                            AdminEventActionMode.NONE -> null
                            AdminEventActionMode.INTERNAL -> EventAction.InternalNavigation(InternalDestination.STORE)
                            AdminEventActionMode.STORE_ITEM -> {
                                val firstActive = availableStoreItems.firstOrNull { it.active }
                                EventAction.OpenStoreItem(
                                    itemId = firstActive?.itemId.orEmpty(),
                                    label = "Ver DROP",
                                    isDrop = true,
                                )
                            }
                            AdminEventActionMode.STORE_CATEGORY -> EventAction.OpenStoreCategory(
                                category = StoreCategory.FRAME,
                                label = "Ver ${StoreCategory.FRAME.label}",
                            )
                            AdminEventActionMode.ANIME -> EventAction.OpenAnime(slug = "", label = "Ver anime")
                            AdminEventActionMode.EXTERNAL_URL -> EventAction.OpenExternalLink(
                                link = EventContentProcessor.classifyAndValidate(""),
                                label = "Abrir enlace",
                            )
                        }
                        onActionChange(next)
                    }
                }
            }
        }

        when (action) {
            null -> {
                Text(
                    text = "No se mostrará botón CTA principal (los enlaces pegados en el mensaje sí se convertirán en tarjetas).",
                    style = MaterialTheme.typography.labelSmall,
                    color = KoriPalette.TextMuted,
                )
            }

            is EventAction.InternalNavigation -> {
                Text(
                    text = "Elige la pantalla interna de destino:",
                    style = MaterialTheme.typography.labelSmall,
                    color = KoriPalette.TextSecondary,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    InternalDestination.entries.forEach { dest ->
                        EventFilterChip(
                            label = dest.label,
                            selected = action.destination == dest,
                            accent = presetTheme.primaryAccent,
                        ) {
                            val keepCustom = action.label.isNotBlank() &&
                                action.label != action.destination.defaultButtonLabel
                            onActionChange(
                                action.copy(
                                    destination = dest,
                                    label = if (keepCustom) action.label else dest.defaultButtonLabel,
                                ),
                            )
                        }
                    }
                }
                EditableButtonLabelField(
                    label = action.label,
                    defaultHint = action.destination.defaultButtonLabel,
                    onLabelChange = { newLabel -> onActionChange(action.copy(label = newLabel)) },
                )
            }

            is EventAction.OpenStoreItem -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EventFilterChip(
                        label = "Es un DROP",
                        selected = action.isDrop,
                        accent = KoriPalette.BadgeAmber,
                    ) {
                        val nextLabel = if (action.label == "Ver producto" || action.label.isBlank()) "Ver DROP" else action.label
                        onActionChange(action.copy(isDrop = true, label = nextLabel))
                    }
                    EventFilterChip(
                        label = "Es un producto",
                        selected = !action.isDrop,
                        accent = presetTheme.primaryAccent,
                    ) {
                        val nextLabel = if (action.label == "Ver DROP" || action.label.isBlank()) "Ver producto" else action.label
                        onActionChange(action.copy(isDrop = false, label = nextLabel))
                    }
                }

                if (availableStoreItems.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = KoriPalette.BadgeAmber.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, KoriPalette.BadgeAmber.copy(alpha = 0.4f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Rounded.Info, contentDescription = null, tint = KoriPalette.BadgeAmber, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Aún no hay artículos cargados desde el catálogo de la tienda. Puedes escribir el ID manualmente o esperar a que cargue.",
                                style = MaterialTheme.typography.labelSmall,
                                color = KoriPalette.TextSecondary,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = action.itemId,
                        onValueChange = { raw -> onActionChange(action.copy(itemId = raw.take(128))) },
                        label = { Text("ID del artículo / DROP") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("admin_event_store_item_id_input"),
                        shape = RoundedCornerShape(14.dp),
                        colors = adminInputColors(),
                    )
                } else {
                    val selectedItem = availableStoreItems.firstOrNull { it.itemId == action.itemId }
                    if (selectedItem != null) {
                        val statusColor = if (selectedItem.active) KoriPalette.BadgeEmerald else KoriPalette.ErrorRed
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = statusColor.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = if (selectedItem.active) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                                    contentDescription = null,
                                    tint = statusColor,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Destino seleccionado: ${selectedItem.title}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = KoriPalette.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${selectedItem.category.singularLabel} • ${selectedItem.rarity.label} • ${if (selectedItem.active) "Activo" else "Oculto (actívalo antes de publicar)"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (selectedItem.active) KoriPalette.TextSecondary else KoriPalette.ErrorRed,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    } else if (action.itemId.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = KoriPalette.ErrorRed.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, KoriPalette.ErrorRed.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Rounded.Warning, contentDescription = null, tint = KoriPalette.ErrorRed, modifier = Modifier.size(18.dp))
                                Text(
                                    text = "El ID \"${action.itemId}\" no está en el catálogo actual. Selecciona uno existente abajo.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KoriPalette.ErrorRed,
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = itemSearchQuery,
                        onValueChange = { if (it.length <= 40) itemSearchQuery = it },
                        label = { Text("Buscar artículo o DROP en tienda") },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        trailingIcon = if (itemSearchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { itemSearchQuery = "" }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Limpiar búsqueda", modifier = Modifier.size(16.dp))
                                }
                            }
                        } else null,
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("admin_event_store_item_search"),
                        shape = RoundedCornerShape(14.dp),
                        colors = adminInputColors(),
                    )

                    val filteredItems = remember(availableStoreItems, itemSearchQuery) {
                        val q = itemSearchQuery.trim().lowercase()
                        availableStoreItems
                            .sortedWith(compareByDescending<StoreCosmeticItem> { it.featured }.thenByDescending { it.active }.thenBy { it.title })
                            .filter { item ->
                                q.isEmpty() ||
                                    item.title.lowercase().contains(q) ||
                                    item.itemId.lowercase().contains(q) ||
                                    item.category.label.lowercase().contains(q)
                            }
                            .take(8)
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        filteredItems.forEach { item ->
                            val isSelected = item.itemId == action.itemId
                            val accent = when {
                                isSelected -> presetTheme.primaryAccent
                                item.active -> presetTheme.glassBorder
                                else -> KoriPalette.ErrorRed.copy(alpha = 0.45f)
                            }
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        onActionChange(action.copy(itemId = item.itemId))
                                    }
                                    .testTag("admin_store_pick_${item.itemId}"),
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) presetTheme.primaryAccent.copy(alpha = 0.18f) else presetTheme.glassSurfaceElevated,
                                border = BorderStroke(1.dp, accent),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Storefront,
                                        contentDescription = null,
                                        tint = if (isSelected) presetTheme.primaryAccent else KoriPalette.TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = KoriPalette.TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${item.category.singularLabel} • ${item.rarity.label} • ${item.pricePoints} pts",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = KoriPalette.TextMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BadgeTag(
                                        text = if (item.active) "Activo" else "Oculto",
                                        accent = if (item.active) KoriPalette.BadgeEmerald else KoriPalette.ErrorRed,
                                    )
                                }
                            }
                        }
                        if (filteredItems.isEmpty()) {
                            Text(
                                text = "Ningún artículo coincide con \"$itemSearchQuery\".",
                                style = MaterialTheme.typography.labelSmall,
                                color = KoriPalette.TextMuted,
                            )
                        }
                    }
                }

                EditableButtonLabelField(
                    label = action.label,
                    defaultHint = if (action.isDrop) "Ver DROP" else "Ver producto",
                    onLabelChange = { newLabel -> onActionChange(action.copy(label = newLabel)) },
                )
            }

            is EventAction.OpenStoreCategory -> {
                Text(
                    text = "Selecciona la categoría de la tienda:",
                    style = MaterialTheme.typography.labelSmall,
                    color = KoriPalette.TextSecondary,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StoreCategory.visibleCategories.forEach { cat ->
                        EventFilterChip(
                            label = cat.label,
                            selected = action.category == cat,
                            accent = presetTheme.primaryAccent,
                        ) {
                            val defaultPrev = "Ver ${action.category.label}"
                            val keepCustom = action.label.isNotBlank() && action.label != defaultPrev
                            onActionChange(
                                action.copy(
                                    category = cat,
                                    label = if (keepCustom) action.label else "Ver ${cat.label}",
                                ),
                            )
                        }
                    }
                }
                EditableButtonLabelField(
                    label = action.label,
                    defaultHint = "Ver ${action.category.label}",
                    onLabelChange = { newLabel -> onActionChange(action.copy(label = newLabel)) },
                )
            }

            is EventAction.OpenAnime -> {
                val slugValid = action.slug.isBlank() || UrlSecurity.sanitizeSlug(action.slug) != null
                OutlinedTextField(
                    value = action.slug,
                    onValueChange = { if (it.length <= 120) onActionChange(action.copy(slug = it)) },
                    label = { Text("Slug del anime destino (ej. solo-leveling)") },
                    isError = !slugValid,
                    supportingText = if (!slugValid) {
                        { Text("Usa solo letras minúsculas, números y guiones.", color = KoriPalette.ErrorRed) }
                    } else null,
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("admin_event_cta_target_input"),
                    shape = RoundedCornerShape(14.dp),
                    colors = adminInputColors(),
                )
            }

            is EventAction.OpenExternalLink -> {
                val rawUrl = action.link.rawUrl
                val processed = action.link
                OutlinedTextField(
                    value = rawUrl,
                    onValueChange = { newRaw ->
                        if (newRaw.length <= 400) {
                            val classified = EventContentProcessor.classifyAndValidate(newRaw)
                            onActionChange(
                                EventAction.OpenExternalLink(
                                    link = classified,
                                    label = classified.actionLabel,
                                ),
                            )
                        }
                    },
                    label = { Text("Pega URL externa (WhatsApp, Telegram, Discord, web…)") },
                    isError = rawUrl.isNotBlank() && !processed.isValid,
                    supportingText = {
                        when {
                            rawUrl.isBlank() -> Text(
                                "Detectamos automáticamente la plataforma y mostramos una tarjeta integrada.",
                                color = KoriPalette.TextMuted,
                            )
                            processed.isValid -> Text(
                                "Plataforma detectada: ${processed.platform.displayName} • ${processed.domain}",
                                color = KoriPalette.BadgeEmerald,
                            )
                            else -> Text(
                                processed.invalidReason ?: "Solo se permiten enlaces públicos https:// válidos.",
                                color = KoriPalette.ErrorRed,
                            )
                        }
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("admin_event_cta_target_input"),
                    shape = RoundedCornerShape(14.dp),
                    colors = adminInputColors(),
                )
                if (rawUrl.isNotBlank()) {
                    if (processed.isValid) {
                        ExternalLinkCard(
                            link = processed,
                            onClick = {},
                            enabled = false,
                        )
                    } else {
                        InvalidLinkNoticeChip(invalidLink = processed)
                    }
                }
            }
        }
    }
}

@Composable
private fun EditableButtonLabelField(
    label: String,
    defaultHint: String,
    onLabelChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = label,
        onValueChange = { if (it.length <= 28) onLabelChange(it) },
        label = { Text("Texto del botón (opcional)") },
        placeholder = { Text(defaultHint) },
        singleLine = true,
        supportingText = {
            Text(
                text = "Puedes cambiar el texto sin afectar el destino.",
                color = KoriPalette.TextMuted,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("admin_event_cta_label_input"),
        shape = RoundedCornerShape(14.dp),
        colors = adminInputColors(),
    )
}

/**
 * Live detector rendered right under the event description input in the admin composer.
 * Surfaces every recognized link card (WhatsApp, Telegram, Discord, YouTube, GitHub, web)
 * and warns administrators immediately if any pasted link is invalid or uses an unsafe scheme.
 */
@Composable
fun EmbeddedLinksPreviewSection(
    message: String,
    excludedUrls: Set<String> = emptySet(),
    modifier: Modifier = Modifier,
) {
    val processed = remember(message, excludedUrls) {
        EventContentProcessor.process(rawText = message, excludeCanonicalUrls = excludedUrls)
    }
    if (!processed.hasEmbeddedLinks && !processed.hasInvalidLinks) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (processed.hasEmbeddedLinks) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = KoriPalette.BadgeEmerald,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(0.dp))
                Text(
                    text = "Enlaces detectados automáticamente (${processed.links.size})",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = KoriPalette.BadgeEmerald,
                )
            }
            processed.links.forEach { link ->
                ExternalLinkCard(
                    link = link,
                    onClick = {},
                    enabled = false,
                )
            }
        }
        if (processed.hasInvalidLinks) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = KoriPalette.ErrorRed,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "Enlaces bloqueados por seguridad o formato (${processed.invalidLinks.size})",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = KoriPalette.ErrorRed,
                )
            }
            processed.invalidLinks.forEach { invalid ->
                InvalidLinkNoticeChip(invalidLink = invalid)
            }
        }
    }
}
