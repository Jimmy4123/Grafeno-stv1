package com.example.ui.components.events

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Chat
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.domain.events.LinkPlatform
import com.example.domain.events.ProcessedLink
import com.example.ui.components.parseHexColorOrFallback
import com.example.ui.theme.KoriPalette
import com.example.ui.theme.LocalArcticTheme

/**
 * Integrated, glassmorphic link card styled specifically for Grafeno ST.
 * Replaces raw pasted URLs (WhatsApp, Telegram, Discord, YouTube, GitHub, websites)
 * with a clean, hierarchical destination card while keeping the original safe URL internal.
 */
@Composable
fun ExternalLinkCard(
    link: ProcessedLink,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    customActionLabel: String? = null,
    enabled: Boolean = true,
) {
    val presetTheme = LocalArcticTheme.current
    val brandAccent = if (link.isValid) {
        parseHexColorOrFallback(link.platform.accentHex, presetTheme.primaryAccent)
    } else {
        KoriPalette.ErrorRed
    }
    val actionText = customActionLabel?.trim()?.takeIf { it.isNotEmpty() } ?: link.actionLabel
    val iconShape = RoundedCornerShape(12.dp)
    val cardShape = RoundedCornerShape(14.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(cardShape)
            .clickable(enabled = enabled && link.isValid, onClick = onClick)
            .semantics {
                contentDescription = if (link.isValid) {
                    "${link.displayTitle}. ${link.displayDescription}. $actionText"
                } else {
                    "Enlace no válido: ${link.displayDescription}"
                }
            }
            .testTag("external_link_card_${link.platform.name.lowercase()}"),
        shape = cardShape,
        color = Color.Transparent,
        border = BorderStroke(
            width = 1.dp,
            color = brandAccent.copy(alpha = if (link.isValid) 0.42f else 0.55f),
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            brandAccent.copy(alpha = if (link.isValid) 0.14f else 0.12f),
                            presetTheme.glassSurfaceElevated.copy(alpha = 0.86f),
                        ),
                    ),
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = iconShape,
                    color = brandAccent.copy(alpha = 0.18f),
                    border = BorderStroke(1.dp, brandAccent.copy(alpha = 0.45f)),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        PlatformBrandIcon(
                            platform = link.platform,
                            isValid = link.isValid,
                            tint = brandAccent,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = link.displayTitle,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = KoriPalette.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (link.isValid) {
                            Box(
                                modifier = Modifier
                                    .size(4.dp)
                                    .clip(CircleShape)
                                    .background(brandAccent.copy(alpha = 0.7f)),
                            )
                            Text(
                                text = link.platform.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                color = brandAccent,
                                maxLines = 1,
                            )
                        }
                    }

                    Text(
                        text = link.displayDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (link.isValid) KoriPalette.TextSecondary else KoriPalette.ErrorRed,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (link.isValid && !link.displayDescription.equals(link.domain, ignoreCase = true)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                tint = KoriPalette.TextMuted,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = link.domain,
                                style = MaterialTheme.typography.labelSmall,
                                color = KoriPalette.TextMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (link.isValid) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = brandAccent.copy(alpha = 0.20f),
                        border = BorderStroke(1.dp, brandAccent.copy(alpha = 0.50f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = actionText,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = KoriPalette.TextPrimary,
                                maxLines = 1,
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                tint = brandAccent,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = KoriPalette.ErrorRed.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, KoriPalette.ErrorRed.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "Inválido",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = KoriPalette.ErrorRed,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlatformBrandIcon(
    platform: LinkPlatform,
    isValid: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    if (!isValid) {
        Icon(
            imageVector = Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = tint,
            modifier = modifier,
        )
        return
    }
    if (platform == LinkPlatform.GITHUB) {
        Icon(
            painter = painterResource(R.drawable.ic_github_mark),
            contentDescription = null,
            tint = tint,
            modifier = modifier,
        )
        return
    }
    val vector: ImageVector = when (platform) {
        LinkPlatform.WHATSAPP -> Icons.Rounded.Chat
        LinkPlatform.TELEGRAM -> Icons.Rounded.Send
        LinkPlatform.DISCORD -> Icons.Rounded.Forum
        LinkPlatform.YOUTUBE -> Icons.Rounded.PlayCircle
        LinkPlatform.WEBSITE -> Icons.Rounded.Language
        LinkPlatform.GENERIC_EXTERNAL -> Icons.Rounded.Link
        LinkPlatform.GITHUB -> Icons.Rounded.Link
    }
    Icon(
        imageVector = vector,
        contentDescription = null,
        tint = tint,
        modifier = modifier,
    )
}

/**
 * Compact badge shown inside the Admin Event Composer when invalid or unsafe URLs
 * are detected inside the event description.
 */
@Composable
fun InvalidLinkNoticeChip(
    invalidLink: ProcessedLink,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = KoriPalette.ErrorRed.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, KoriPalette.ErrorRed.copy(alpha = 0.40f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = KoriPalette.ErrorRed,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = invalidLink.displayDescription,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = KoriPalette.ErrorRed,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = invalidLink.rawUrl.take(56),
                    style = MaterialTheme.typography.labelSmall,
                    color = KoriPalette.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
