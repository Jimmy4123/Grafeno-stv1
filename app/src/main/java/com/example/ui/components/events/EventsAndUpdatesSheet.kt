package com.example.ui.components.events

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.NewReleases
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.domain.events.EventUpdateClassifier
import com.example.domain.events.NewsCategory
import com.example.domain.events.isApkReleaseUpdate
import com.example.domain.model.GlobalEventAnnouncement
import com.example.ui.components.EventBannerCard
import com.example.ui.theme.KoriPalette
import com.example.ui.theme.LocalArcticTheme
import com.example.ui.theme.StyledSheetDragHandle

/**
 * Dedicated modal feed for browsing all published Grafeno ST announcements, content updates
 * ("Novedades"), drops, promotions, maintenance notices, and APK release updates cleanly.
 * Distinguishes binary APK updates from in-app news/content changes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventsAndUpdatesSheet(
    events: List<GlobalEventAnnouncement>,
    seenEventIds: Set<String>,
    isSignedIn: Boolean,
    onDismiss: () -> Unit,
    onMarkEventsSeen: (Collection<String>) -> Unit,
    onEventCtaClick: (GlobalEventAnnouncement) -> Unit,
    onExternalLinkRejected: () -> Unit = {},
    installedVersionName: String = BuildConfig.VERSION_NAME,
    installedVersionCode: Int = BuildConfig.VERSION_CODE,
) {
    val presetTheme = LocalArcticTheme.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedCategory by remember { mutableStateOf(NewsCategory.ALL) }

    val activeSortedEvents = remember(events, isSignedIn, installedVersionName, installedVersionCode) {
        val visible = events.filter {
            it.isVisibleToUser(
                isSignedIn = isSignedIn,
                location = null,
                installedVersionName = installedVersionName,
                installedVersionCode = installedVersionCode,
            )
        }
        EventUpdateClassifier.sortForDisplay(visible)
    }

    val filteredEvents = remember(activeSortedEvents, selectedCategory) {
        if (selectedCategory == NewsCategory.ALL) {
            activeSortedEvents
        } else {
            activeSortedEvents.filter { EventUpdateClassifier.newsCategoryOf(it) == selectedCategory }
        }
    }

    val unreadIds = remember(activeSortedEvents, seenEventIds) {
        activeSortedEvents
            .map { it.eventId }
            .filter { it.isNotBlank() && it !in seenEventIds }
            .toSet()
    }

    LaunchedEffect(unreadIds) {
        if (unreadIds.isNotEmpty()) {
            onMarkEventsSeen(unreadIds)
        }
    }

    val apkCount = remember(activeSortedEvents) { activeSortedEvents.count { it.isApkReleaseUpdate() } }
    val newsCount = remember(activeSortedEvents) { activeSortedEvents.count { !it.isApkReleaseUpdate() } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = presetTheme.glassSurfaceElevated,
        dragHandle = { StyledSheetDragHandle() },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .testTag("events_updates_sheet"),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(13.dp),
                    color = presetTheme.primaryAccent.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, presetTheme.primaryAccent.copy(alpha = 0.4f)),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.NewReleases,
                            contentDescription = null,
                            tint = presetTheme.primaryAccent,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Novedades y eventos",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = KoriPalette.TextPrimary,
                    )
                    Text(
                        text = buildString {
                            append("App v$installedVersionName")
                            append(" • $newsCount novedades")
                            if (apkCount > 0) append(" • $apkCount APK")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = KoriPalette.TextSecondary,
                    )
                }
                if (unreadIds.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = KoriPalette.BadgeCyan.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, KoriPalette.BadgeCyan.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "${unreadIds.size} nuevas",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = KoriPalette.BadgeCyan,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Category filter pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NewsCategory.entries.forEach { category ->
                    val count = if (category == NewsCategory.ALL) {
                        activeSortedEvents.size
                    } else {
                        activeSortedEvents.count { EventUpdateClassifier.newsCategoryOf(it) == category }
                    }
                    if (category != NewsCategory.ALL && count == 0) return@forEach
                    val selected = selectedCategory == category
                    val accent = when (category) {
                        NewsCategory.APP_APK -> KoriPalette.BadgeCyan
                        NewsCategory.DROPS_AND_PROMOS -> KoriPalette.BadgeAmber
                        NewsCategory.MAINTENANCE -> KoriPalette.ErrorRed
                        else -> presetTheme.primaryAccent
                    }
                    Surface(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { selectedCategory = category }
                            .testTag("news_filter_${category.name.lowercase()}"),
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) accent.copy(alpha = 0.20f) else presetTheme.glassSurface,
                        border = BorderStroke(1.dp, if (selected) accent else presetTheme.glassBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val icon = when (category) {
                                NewsCategory.APP_APK -> Icons.Rounded.SystemUpdate
                                NewsCategory.EVENTS -> Icons.Rounded.Campaign
                                else -> null
                            }
                            if (icon != null) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = if (selected) accent else KoriPalette.TextSecondary,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Text(
                                text = "${category.label} ($count)",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) accent else KoriPalette.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            if (filteredEvents.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircleOutline,
                        contentDescription = null,
                        tint = KoriPalette.TextMuted,
                        modifier = Modifier.size(36.dp),
                    )
                    Text(
                        text = "Todo al día",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = KoriPalette.TextPrimary,
                    )
                    Text(
                        text = "No hay eventos ni actualizaciones activas en esta categoría.",
                        style = MaterialTheme.typography.bodySmall,
                        color = KoriPalette.TextSecondary,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = filteredEvents, key = { it.eventId.ifBlank { "${it.title}_${it.updatedAtMs}" } }) { event ->
                        val isNew = event.eventId.isNotBlank() && event.eventId in unreadIds
                        EventBannerCard(
                            event = event,
                            isNew = isNew,
                            ignoreScheduleFilter = false,
                            onEventCtaClick = { clicked ->
                                onDismiss()
                                onEventCtaClick(clicked)
                            },
                            onExternalLinkRejected = onExternalLinkRejected,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact unread dot indicator reusable on event strip headers.
 */
@Composable
fun UnreadEventDot(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.size(7.dp),
        shape = CircleShape,
        color = KoriPalette.BadgeCyan,
    ) {}
}
