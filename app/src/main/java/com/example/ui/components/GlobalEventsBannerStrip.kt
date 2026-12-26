package com.example.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LocalOffer
import androidx.compose.material.icons.rounded.NewReleases
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Stars
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.core.network.UrlSecurity
import com.example.domain.events.EventAction
import com.example.domain.events.EventActionClickGuard
import com.example.domain.events.EventActionCodec
import com.example.domain.events.EventContentProcessor
import com.example.domain.events.EventPresentationKind
import com.example.domain.events.EventUpdateClassifier
import com.example.domain.model.EventDisplayLocation
import com.example.domain.model.GlobalEventAnnouncement
import com.example.ui.components.events.ExternalLinkCard
import com.example.ui.components.events.UnreadEventDot
import com.example.ui.theme.GlassCard
import com.example.ui.theme.KoriPalette
import com.example.ui.theme.LocalArcticTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun GlobalEventsBannerStrip(
    events: List<GlobalEventAnnouncement>,
    modifier: Modifier = Modifier,
    maxItems: Int = 2,
    isSignedIn: Boolean = true,
    location: EventDisplayLocation? = null,
    installedVersionName: String = BuildConfig.VERSION_NAME,
    installedVersionCode: Int = BuildConfig.VERSION_CODE,
    ignoreScheduleFilter: Boolean = false,
    onEventCtaClick: ((GlobalEventAnnouncement) -> Unit)? = null,
    onExternalLinkRejected: (() -> Unit)? = null,
    onOpenAllEvents: (() -> Unit)? = null,
    seenEventIds: Set<String> = emptySet(),
) {
    val allEligible = remember(
        events,
        isSignedIn,
        location,
        installedVersionName,
        installedVersionCode,
        ignoreScheduleFilter,
    ) {
        val filtered = if (ignoreScheduleFilter) {
            events
        } else {
            events.filter {
                it.isVisibleToUser(
                    isSignedIn = isSignedIn,
                    location = location,
                    installedVersionName = installedVersionName,
                    installedVersionCode = installedVersionCode,
                )
            }
        }
        EventUpdateClassifier.sortForDisplay(filtered)
    }

    val visibleEvents = remember(allEligible, maxItems) {
        allEligible.take(maxItems)
    }
    if (visibleEvents.isEmpty()) return

    val hiddenCount = (allEligible.size - visibleEvents.size).coerceAtLeast(0)
    val unreadCount = remember(allEligible, seenEventIds) {
        if (ignoreScheduleFilter) 0 else EventUpdateClassifier.countUnread(allEligible, seenEventIds)
    }
    val presetTheme = LocalArcticTheme.current
    val clickGuard = remember { EventActionClickGuard(minIntervalMs = 450L) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        visibleEvents.forEach { evt ->
            EventBannerCard(
                event = evt,
                isNew = !ignoreScheduleFilter &&
                    seenEventIds.isNotEmpty() &&
                    evt.eventId.isNotBlank() &&
                    evt.eventId !in seenEventIds,
                ignoreScheduleFilter = ignoreScheduleFilter,
                clickGuard = clickGuard,
                onEventCtaClick = onEventCtaClick,
                onExternalLinkRejected = onExternalLinkRejected,
            )
        }

        if (onOpenAllEvents != null && (hiddenCount > 0 || unreadCount > 0)) {
            Surface(
                modifier = Modifier
                    .align(Alignment.End)
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        if (clickGuard.allow("open_all_events")) {
                            onOpenAllEvents()
                        }
                    }
                    .testTag("global_events_view_all_button"),
                shape = RoundedCornerShape(12.dp),
                color = presetTheme.glassSurfaceElevated.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, presetTheme.glassBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (unreadCount > 0) {
                        UnreadEventDot()
                    }
                    Icon(
                        imageVector = Icons.Rounded.NewReleases,
                        contentDescription = null,
                        tint = presetTheme.primaryAccent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = if (hiddenCount > 0) {
                            "Ver todas las novedades (+$hiddenCount)"
                        } else {
                            "Centro de novedades"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = KoriPalette.TextPrimary,
                    )
                }
            }
        }
    }
}

/**
 * Adaptive, glassmorphic event card shared across banners, admin live preview,
 * and the Events & Updates modal sheet.
 *
 * Automatically detects and converts raw URLs (WhatsApp, Telegram, Discord, YouTube,
 * GitHub, websites) inside `event.message` into clean, integrated [ExternalLinkCard]
 * components while keeping the original message order, accents, emojis, and line breaks.
 */
@Composable
fun EventBannerCard(
    event: GlobalEventAnnouncement,
    modifier: Modifier = Modifier,
    isNew: Boolean = false,
    ignoreScheduleFilter: Boolean = false,
    clickGuard: EventActionClickGuard = remember { EventActionClickGuard(minIntervalMs = 450L) },
    onEventCtaClick: ((GlobalEventAnnouncement) -> Unit)? = null,
    onExternalLinkRejected: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val presetTheme = LocalArcticTheme.current
    var expanded by remember(event.eventId, event.message) { mutableStateOf(false) }

    val decodedAction = remember(event.ctaType, event.ctaTarget) {
        EventActionCodec.decodeFromGlobalEvent(event)
    }

    val safeGithubUrl = remember(event.githubUrl) {
        UrlSecurity.validatePublicHttpsUrl(event.githubUrl)
    }
    val safeSecondaryUrl = remember(event.secondaryCtaUrl) {
        UrlSecurity.validatePublicHttpsUrl(event.secondaryCtaUrl)
    }

    val excludedUrls = remember(decodedAction, safeGithubUrl, safeSecondaryUrl) {
        buildSet {
            if (decodedAction is EventAction.OpenExternalLink && decodedAction.link.safeUrl != null) {
                add(decodedAction.link.safeUrl)
            }
            if (safeGithubUrl != null) add(safeGithubUrl)
            if (safeSecondaryUrl != null) add(safeSecondaryUrl)
        }
    }

    val processedContent = remember(event.message, excludedUrls) {
        EventContentProcessor.process(event.message, excludeCanonicalUrls = excludedUrls)
    }

    val kind = remember(event, processedContent, decodedAction) {
        EventUpdateClassifier.presentationKindOf(event, processedContent, decodedAction)
    }

    val accent = when (kind) {
        EventPresentationKind.URGENT -> KoriPalette.ErrorRed
        EventPresentationKind.MAINTENANCE -> KoriPalette.BadgeAmber
        EventPresentationKind.APK_UPDATE -> KoriPalette.BadgeCyan
        EventPresentationKind.DROP -> parseHexColorOrFallback(event.accentColorHex, Color(0xFFA77BFF))
        else -> parseHexColorOrFallback(event.accentColorHex, presetTheme.primaryAccent)
    }

    val isApkUpdate = kind == EventPresentationKind.APK_UPDATE
    val hasUpdateButtons = isApkUpdate && (
        safeGithubUrl != null ||
            safeSecondaryUrl != null ||
            (ignoreScheduleFilter && (event.githubUrl.isNotBlank() || event.secondaryCtaUrl.isNotBlank()))
        )

    val externalCtaLink = (decodedAction as? EventAction.OpenExternalLink)?.link
    val internalOrAnimeAction = decodedAction?.takeUnless { it is EventAction.OpenExternalLink }
    val showExternalCtaCard = !hasUpdateButtons && externalCtaLink != null
    val showInternalCta = !hasUpdateButtons && internalOrAnimeAction != null && (onEventCtaClick != null || ignoreScheduleFilter)

    val displayMessage = if (processedContent.hasEmbeddedLinks) {
        processedContent.cleanedText
    } else {
        event.message.trim()
    }
    val hasLongMessage = displayMessage.length > 150 || displayMessage.count { it == '\n' } >= 3
    val badgeIcon = iconForPresentationKind(kind)
    val badgeText = remember(kind, event.badgeLabel) {
        when {
            isApkUpdate -> event.badgeLabel.ifBlank { "Actualización APK" }
            kind == EventPresentationKind.URGENT -> "Urgente"
            kind == EventPresentationKind.MAINTENANCE -> "Mantenimiento"
            kind == EventPresentationKind.DROP -> event.badgeLabel.ifBlank { "DROP" }
            kind == EventPresentationKind.CONTENT_UPDATE -> event.badgeLabel.ifBlank { "Novedad" }
            else -> event.badgeLabel.ifBlank { "Evento" }
        }
    }

    val timestampLabel = remember(event.updatedAtMs) {
        if (event.updatedAtMs > 0L) formatShortDate(event.updatedAtMs) else ""
    }
    val expiryLabel = remember(event.endsAtMs) {
        if (event.endsAtMs > 0L) "Hasta ${formatShortDate(event.endsAtMs)}" else ""
    }

    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = tween(180))
            .testTag("global_event_banner_${event.eventId}"),
        shape = RoundedCornerShape(18.dp),
        containerColor = presetTheme.glassSurfaceElevated.copy(alpha = 0.94f),
        borderColor = accent.copy(
            alpha = when (kind) {
                EventPresentationKind.URGENT -> 0.72f
                EventPresentationKind.APK_UPDATE -> 0.68f
                EventPresentationKind.DROP -> 0.62f
                else -> 0.45f
            },
        ),
        contentPadding = PaddingValues(0.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            accent.copy(
                                alpha = when (kind) {
                                    EventPresentationKind.URGENT -> 0.14f
                                    EventPresentationKind.DROP -> 0.12f
                                    EventPresentationKind.APK_UPDATE -> 0.10f
                                    else -> 0.06f
                                },
                            ),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Header row: badge, version/kind tag, unread dot, date or bonus points
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        if (isNew) {
                            UnreadEventDot()
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = accent.copy(alpha = 0.18f),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.42f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = badgeIcon,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = badgeText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = accent,
                                    maxLines = 1,
                                )
                            }
                        }

                        if (isApkUpdate && event.targetVersionName.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = KoriPalette.BadgeEmerald.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, KoriPalette.BadgeEmerald.copy(alpha = 0.40f)),
                            ) {
                                Text(
                                    text = "APK v${event.targetVersionName.removePrefix("v").removePrefix("V")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = KoriPalette.BadgeEmerald,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        } else if (kind == EventPresentationKind.CONTENT_UPDATE) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = presetTheme.glassSurface,
                                border = BorderStroke(1.dp, presetTheme.glassBorder),
                            ) {
                                Text(
                                    text = "En la app",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KoriPalette.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!isApkUpdate && event.bonusPointsHint > 0) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = KoriPalette.BadgeAmber.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, KoriPalette.BadgeAmber.copy(alpha = 0.35f)),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Stars,
                                        contentDescription = null,
                                        tint = KoriPalette.BadgeAmber,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = "+${event.bonusPointsHint} pts",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = KoriPalette.BadgeAmber,
                                    )
                                }
                            }
                        } else if (timestampLabel.isNotEmpty()) {
                            Text(
                                text = timestampLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = KoriPalette.TextMuted,
                                maxLines = 1,
                            )
                        }
                    }
                }

                // Title
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = KoriPalette.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                // Body message (cleaned of raw ugly URLs when embedded link cards are rendered below)
                if (displayMessage.isNotBlank()) {
                    Text(
                        text = displayMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = KoriPalette.TextSecondary,
                        maxLines = if (expanded || isApkUpdate) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hasLongMessage && !isApkUpdate) {
                        Row(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { expanded = !expanded }
                                .padding(vertical = 2.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = if (expanded) "Ver menos" else "Ver más",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = accent,
                            )
                            Icon(
                                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }

                // Availability / expiry meta line for promos, drops, or scheduled notices
                if (expiryLabel.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            tint = KoriPalette.TextMuted,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = expiryLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = KoriPalette.TextMuted,
                            maxLines = 1,
                        )
                    }
                }

                // Integrated External Link Card from CTA (e.g., WhatsApp / Telegram / Discord / Web)
                if (showExternalCtaCard && externalCtaLink != null) {
                    ExternalLinkCard(
                        link = externalCtaLink,
                        enabled = !ignoreScheduleFilter || externalCtaLink.isValid,
                        onClick = {
                            if (ignoreScheduleFilter) return@ExternalLinkCard
                            if (!clickGuard.allow("ext_cta_${event.eventId}")) return@ExternalLinkCard
                            val opened = UrlSecurity.openExternalHttpsUrl(context, externalCtaLink.safeUrl)
                            if (!opened) onExternalLinkRejected?.invoke()
                        },
                    )
                }

                // Automatically detected embedded links inside the description (deduplicated)
                if (processedContent.hasEmbeddedLinks) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        processedContent.links.forEachIndexed { idx, link ->
                            ExternalLinkCard(
                                link = link,
                                enabled = !ignoreScheduleFilter || link.isValid,
                                onClick = {
                                    if (ignoreScheduleFilter) return@ExternalLinkCard
                                    if (!clickGuard.allow("emb_${event.eventId}_$idx")) return@ExternalLinkCard
                                    val opened = UrlSecurity.openExternalHttpsUrl(context, link.safeUrl)
                                    if (!opened) onExternalLinkRejected?.invoke()
                                },
                            )
                        }
                    }
                }

                // APK Update download buttons (GitHub + mirror)
                if (hasUpdateButtons) {
                    val hasGithub = safeGithubUrl != null || (ignoreScheduleFilter && event.githubUrl.isNotBlank())
                    val hasSecondary = safeSecondaryUrl != null || (ignoreScheduleFilter && event.secondaryCtaUrl.isNotBlank())
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (hasGithub) {
                            Button(
                                onClick = {
                                    if (!ignoreScheduleFilter && clickGuard.allow("gh_${event.eventId}")) {
                                        val opened = UrlSecurity.openExternalHttpsUrl(context, safeGithubUrl)
                                        if (!opened) onExternalLinkRejected?.invoke()
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("global_event_github_${event.eventId}"),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = KoriPalette.TextPrimary,
                                    contentColor = presetTheme.glassSurfaceElevated,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_github_mark),
                                    contentDescription = "GitHub",
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "GITHUB",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                        if (hasSecondary) {
                            OutlinedButton(
                                onClick = {
                                    if (!ignoreScheduleFilter && clickGuard.allow("sec_${event.eventId}")) {
                                        val opened = UrlSecurity.openExternalHttpsUrl(context, safeSecondaryUrl)
                                        if (!opened) onExternalLinkRejected?.invoke()
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("global_event_secondary_${event.eventId}"),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.2.dp, accent.copy(alpha = 0.70f)),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = accent.copy(alpha = 0.14f),
                                    contentColor = accent,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                )
                                Text(
                                    text = event.secondaryCtaLabel.ifBlank { "Descargar" },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }

                // Internal navigation / Store / Drop / Anime action button
                if (showInternalCta && internalOrAnimeAction != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        val isDropAction = internalOrAnimeAction is EventAction.OpenStoreItem && internalOrAnimeAction.isDrop
                        val isStoreAction = internalOrAnimeAction is EventAction.OpenStoreItem ||
                            internalOrAnimeAction is EventAction.OpenStoreCategory
                        val ctaIcon = when {
                            isDropAction -> Icons.Rounded.AutoAwesome
                            isStoreAction -> Icons.Rounded.Storefront
                            else -> Icons.AutoMirrored.Rounded.ArrowForward
                        }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = accent.copy(alpha = 0.20f),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.50f)),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !ignoreScheduleFilter) {
                                    if (clickGuard.allow("int_cta_${event.eventId}")) {
                                        onEventCtaClick?.invoke(event)
                                    }
                                }
                                .testTag("global_event_cta_${event.eventId}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = internalOrAnimeAction.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = accent,
                                    maxLines = 1,
                                )
                                Icon(
                                    imageVector = ctaIcon,
                                    contentDescription = internalOrAnimeAction.label,
                                    tint = accent,
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun iconForPresentationKind(kind: EventPresentationKind): ImageVector = when (kind) {
    EventPresentationKind.APK_UPDATE -> Icons.Rounded.SystemUpdate
    EventPresentationKind.CONTENT_UPDATE -> Icons.Rounded.NewReleases
    EventPresentationKind.DROP -> Icons.Rounded.AutoAwesome
    EventPresentationKind.PROMO -> Icons.Rounded.LocalOffer
    EventPresentationKind.MAINTENANCE -> Icons.Rounded.Build
    EventPresentationKind.URGENT -> Icons.Rounded.PriorityHigh
    EventPresentationKind.EXTERNAL_LINK -> Icons.Rounded.Campaign
    EventPresentationKind.ACTION -> Icons.Rounded.Campaign
    EventPresentationKind.INFO -> Icons.Rounded.Info
}

private fun formatShortDate(ms: Long): String =
    runCatching {
        SimpleDateFormat("dd MMM", Locale.forLanguageTag("es")).format(Date(ms))
    }.getOrDefault("")
