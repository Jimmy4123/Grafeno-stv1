package com.example.domain.events

import com.example.core.network.UrlSecurity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Supported external link platforms recognized by Grafeno ST's content processor.
 */
enum class LinkPlatform(
    val displayName: String,
    val defaultActionLabel: String,
    val defaultSubtitle: String,
    val accentHex: String,
) {
    WHATSAPP(
        displayName = "WhatsApp",
        defaultActionLabel = "Abrir WhatsApp",
        defaultSubtitle = "Enlace oficial de WhatsApp",
        accentHex = "#25D366",
    ),
    TELEGRAM(
        displayName = "Telegram",
        defaultActionLabel = "Abrir canal",
        defaultSubtitle = "Canal o grupo de Telegram",
        accentHex = "#2AABEE",
    ),
    DISCORD(
        displayName = "Discord",
        defaultActionLabel = "Unirse al servidor",
        defaultSubtitle = "Invitación oficial de Discord",
        accentHex = "#5865F2",
    ),
    YOUTUBE(
        displayName = "YouTube",
        defaultActionLabel = "Ver en YouTube",
        defaultSubtitle = "Contenido de video en YouTube",
        accentHex = "#FF4E45",
    ),
    GITHUB(
        displayName = "GitHub",
        defaultActionLabel = "Ver en GitHub",
        defaultSubtitle = "Repositorio o lanzamiento oficial",
        accentHex = "#E2E8F0",
    ),
    WEBSITE(
        displayName = "Sitio web",
        defaultActionLabel = "Visitar sitio",
        defaultSubtitle = "Enlace web externo",
        accentHex = "#33C9FF",
    ),
    GENERIC_EXTERNAL(
        displayName = "Enlace externo",
        defaultActionLabel = "Abrir enlace",
        defaultSubtitle = "Se abrirá fuera de Grafeno ST",
        accentHex = "#94A3B8",
    ),
}

/**
 * Structured representation of a detected URL. [safeUrl] is non-null ONLY when the URL
 * passes strict public HTTPS validation and is safe to open externally.
 */
data class ProcessedLink(
    val rawUrl: String,
    val safeUrl: String?,
    val platform: LinkPlatform,
    val domain: String,
    val displayTitle: String,
    val displayDescription: String,
    val actionLabel: String,
    val isValid: Boolean,
    val invalidReason: String? = null,
    val canonicalKey: String = rawUrl.trim().lowercase(),
) {
    val isExternalWarningVisible: Boolean get() = isValid && safeUrl != null
}

sealed interface EventContentSegment {
    data class TextSegment(val text: String) : EventContentSegment
    data class LinkSegment(val link: ProcessedLink) : EventContentSegment
}

data class ProcessedEventContent(
    val originalText: String,
    val segments: List<EventContentSegment>,
    val links: List<ProcessedLink>,
    val invalidLinks: List<ProcessedLink>,
    val cleanedText: String,
) {
    val hasEmbeddedLinks: Boolean get() = links.isNotEmpty()
    val hasInvalidLinks: Boolean get() = invalidLinks.isNotEmpty()
}

/**
 * Pure Kotlin, thread-safe processor that detects, validates, classifies, and deduplicates
 * URLs embedded inside event/announcement descriptions without breaking emojis, accents,
 * special characters, or line breaks.
 *
 * Security guarantee:
 * - Only public HTTPS URLs produce a non-null [ProcessedLink.safeUrl].
 * - Unsafe schemes (`javascript:`, `intent:`, `file:`, `content:`, `data:`, `blob:`, `http://`)
 *   and private/loopback/local hosts are flagged as invalid and never executable.
 * - Free-text URLs never map to internal Grafeno ST navigation routes.
 */
object EventContentProcessor {

    // Matches standard URLs and dangerous schemes explicitly so unsafe links are caught and never ignored/executed.
    private val urlTokenRegex = Regex(
        pattern = """(?i)\b(?:https?://|javascript:|intent:|file:|content:|data:|blob:)[^\s<>"'\u0000-\u001F]+|(?<![/@\w])(?:www\.)?(?:chat\.whatsapp\.com|whatsapp\.com/channel|wa\.me|t\.me|telegram\.me|discord\.gg|discord\.com/invite|youtu\.be|youtube\.com|github\.com)/[^\s<>"'\u0000-\u001F]*""",
    )

    private val trailingPunctuationChars = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '»', '”')

    fun process(rawText: String, excludeCanonicalUrls: Set<String> = emptySet()): ProcessedEventContent {
        if (rawText.isBlank()) {
            return ProcessedEventContent(
                originalText = rawText,
                segments = emptyList(),
                links = emptyList(),
                invalidLinks = emptyList(),
                cleanedText = "",
            )
        }

        val normalizedExcluded = excludeCanonicalUrls.mapNotNull(::canonicalizeForDedup).toSet()
        val segments = mutableListOf<EventContentSegment>()
        val validLinks = mutableListOf<ProcessedLink>()
        val invalidLinks = mutableListOf<ProcessedLink>()
        val seenKeys = mutableSetOf<String>()
        val cleanedBuilder = StringBuilder()

        var cursor = 0
        for (match in urlTokenRegex.findAll(rawText)) {
            val matchStart = match.range.first
            val rawMatched = match.value
            val (trimmedUrl, trailingPunctuation) = splitTrailingPunctuation(rawMatched)
            val matchEnd = matchStart + trimmedUrl.length

            if (matchStart > cursor) {
                val preceding = rawText.substring(cursor, matchStart)
                appendTextSegment(segments, preceding)
                cleanedBuilder.append(preceding)
            }

            val processed = classifyAndValidate(trimmedUrl)
            val isDuplicate = !seenKeys.add(processed.canonicalKey)
            val isExcluded = processed.canonicalKey in normalizedExcluded

            if (processed.isValid) {
                if (!isDuplicate && !isExcluded) {
                    validLinks += processed
                    segments += EventContentSegment.LinkSegment(processed)
                }
            } else {
                if (!isDuplicate) {
                    invalidLinks += processed
                }
                // Preserve plain non-executable indicator in cleaned text so admins/users notice the problem.
                val label = "[enlace no válido]"
                if (cleanedBuilder.isNotEmpty() && !cleanedBuilder.last().isWhitespace()) {
                    cleanedBuilder.append(' ')
                }
                cleanedBuilder.append(label)
            }

            if (trailingPunctuation.isNotEmpty()) {
                appendTextSegment(segments, trailingPunctuation)
                // Avoid leaving dangling punctuation at the end of a removed standalone URL line
                val lastChar = cleanedBuilder.lastOrNull()
                if (lastChar != null && !lastChar.isWhitespace() && lastChar != '\n') {
                    cleanedBuilder.append(trailingPunctuation)
                }
            }
            cursor = matchEnd + trailingPunctuation.length
        }

        if (cursor < rawText.length) {
            val tail = rawText.substring(cursor)
            appendTextSegment(segments, tail)
            cleanedBuilder.append(tail)
        }

        val cleanedText = normalizeCleanedText(cleanedBuilder.toString())
        return ProcessedEventContent(
            originalText = rawText,
            segments = segments,
            links = validLinks,
            invalidLinks = invalidLinks,
            cleanedText = cleanedText,
        )
    }

    /**
     * Classifies and strictly validates a single URL string (used both for embedded text URLs
     * and for admin-configured external CTA fields).
     */
    fun classifyAndValidate(rawInput: String): ProcessedLink {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return invalidLink(trimmed, "El enlace está vacío.")
        }
        if (trimmed.any { it.isISOControl() }) {
            return invalidLink(trimmed, "El enlace contiene caracteres de control no permitidos.")
        }

        val lower = trimmed.lowercase()
        when {
            lower.startsWith("javascript:") -> return invalidLink(trimmed, "Esquema javascript: bloqueado por seguridad.")
            lower.startsWith("intent:") -> return invalidLink(trimmed, "Esquema intent: bloqueado por seguridad.")
            lower.startsWith("file:") -> return invalidLink(trimmed, "Esquema file: bloqueado por seguridad.")
            lower.startsWith("content:") -> return invalidLink(trimmed, "Esquema content: bloqueado por seguridad.")
            lower.startsWith("data:") -> return invalidLink(trimmed, "Esquema data: bloqueado por seguridad.")
            lower.startsWith("blob:") -> return invalidLink(trimmed, "Esquema blob: bloqueado por seguridad.")
            lower.startsWith("http://") -> return invalidLink(trimmed, "Por seguridad solo se permiten enlaces HTTPS.")
        }

        val candidateWithScheme = if (lower.startsWith("https://")) trimmed else "https://$trimmed"
        val safeUrl = UrlSecurity.validatePublicHttpsUrl(candidateWithScheme)
            ?: return invalidLink(trimmed, "URL pública HTTPS inválida o no permitida.")

        val parsed = safeUrl.toHttpUrlOrNull()
            ?: return invalidLink(trimmed, "No se pudo interpretar la dirección web.")

        val host = parsed.host.lowercase().removePrefix("www.")
        val path = parsed.encodedPath.lowercase()
        val canonicalKey = canonicalizeForDedup(safeUrl) ?: safeUrl.lowercase()

        val (platform, title, description, actionLabel) = resolvePlatformMetadata(host, path, parsed.pathSegments)

        return ProcessedLink(
            rawUrl = trimmed,
            safeUrl = safeUrl,
            platform = platform,
            domain = host,
            displayTitle = title,
            displayDescription = description,
            actionLabel = actionLabel,
            isValid = true,
            invalidReason = null,
            canonicalKey = canonicalKey,
        )
    }

    /**
     * Normalizes a URL for deduplication by ignoring fragments and common tracking query params
     * while preserving identity-defining path segments and meaningful parameters.
     */
    fun canonicalizeForDedup(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        val candidate = if (lower.startsWith("https://") || lower.startsWith("http://")) trimmed else "https://$trimmed"
        val parsed = candidate.toHttpUrlOrNull() ?: return lower.trimEnd('/')
        val host = parsed.host.lowercase().removePrefix("www.")
        val path = parsed.encodedPath.trimEnd('/')
        val meaningfulQuery = parsed.queryParameterNames
            .filterNot { isTrackingQueryParam(it) }
            .sorted()
            .mapNotNull { key ->
                val values = parsed.queryParameterValues(key).filterNotNull().sorted()
                if (values.isEmpty()) null else "$key=${values.joinToString(",")}"
            }
            .joinToString("&")
        return buildString {
            append(parsed.scheme.lowercase()).append("://").append(host).append(path)
            if (meaningfulQuery.isNotEmpty()) append('?').append(meaningfulQuery)
        }
    }

    private fun isTrackingQueryParam(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("utm_") || lower in setOf(
            "fbclid", "gclid", "igshid", "mc_cid", "mc_eid", "ref", "source", "s", "si", "feature",
        )
    }

    private data class PlatformMetadata(
        val platform: LinkPlatform,
        val title: String,
        val description: String,
        val actionLabel: String,
    )

    private fun resolvePlatformMetadata(
        host: String,
        path: String,
        segments: List<String>,
    ): PlatformMetadata {
        val cleanSegments = segments.filter { it.isNotBlank() }
        return when {
            host == "chat.whatsapp.com" -> PlatformMetadata(
                platform = LinkPlatform.WHATSAPP,
                title = "Comunidad de Grafeno ST",
                description = "Únete al grupo oficial de novedades",
                actionLabel = "Abrir grupo",
            )
            (host == "whatsapp.com" || host.endsWith(".whatsapp.com")) && path.startsWith("/channel/") -> PlatformMetadata(
                platform = LinkPlatform.WHATSAPP,
                title = "Canal de WhatsApp",
                description = "Sigue los anuncios oficiales",
                actionLabel = "Abrir canal",
            )
            host == "wa.me" || host == "api.whatsapp.com" || host.endsWith(".whatsapp.com") -> PlatformMetadata(
                platform = LinkPlatform.WHATSAPP,
                title = "Contacto por WhatsApp",
                description = "Conversación directa externa",
                actionLabel = "Abrir WhatsApp",
            )
            host == "t.me" || host == "telegram.me" || host == "telegram.dog" -> {
                val handle = cleanSegments.firstOrNull()?.takeIf { !it.startsWith("+") && it != "joinchat" }
                val isInvite = cleanSegments.firstOrNull()?.startsWith("+") == true || path.startsWith("/joinchat/")
                PlatformMetadata(
                    platform = LinkPlatform.TELEGRAM,
                    title = when {
                        handle != null -> "@$handle en Telegram"
                        isInvite -> "Grupo de Telegram"
                        else -> "Canal de novedades"
                    },
                    description = if (isInvite) "Invitación al grupo de la comunidad" else "Sigue las novedades en Telegram",
                    actionLabel = if (isInvite) "Unirse" else "Abrir canal",
                )
            }
            host == "discord.gg" || (host.endsWith("discord.com") && path.startsWith("/invite/")) -> PlatformMetadata(
                platform = LinkPlatform.DISCORD,
                title = "Servidor de Discord",
                description = "Comunidad oficial en Discord",
                actionLabel = "Unirse",
            )
            host == "discord.com" || host == "discordapp.com" -> PlatformMetadata(
                platform = LinkPlatform.DISCORD,
                title = "Discord",
                description = "Abrir comunidad en Discord",
                actionLabel = "Abrir Discord",
            )
            host == "youtu.be" || host == "youtube.com" || host == "m.youtube.com" -> {
                val isChannel = path.startsWith("/@") || path.startsWith("/channel/") || path.startsWith("/c/")
                val channelName = if (path.startsWith("/@")) cleanSegments.firstOrNull() else null
                PlatformMetadata(
                    platform = LinkPlatform.YOUTUBE,
                    title = channelName ?: if (isChannel) "Canal de YouTube" else "Video en YouTube",
                    description = if (isChannel) "Contenido oficial en YouTube" else "Abrir reproducción en YouTube",
                    actionLabel = if (isChannel) "Ver canal" else "Ver video",
                )
            }
            host == "github.com" -> {
                val repoTitle = if (cleanSegments.size >= 2) {
                    "${cleanSegments[0]}/${cleanSegments[1]}"
                } else {
                    "GitHub"
                }
                val isRelease = "releases" in cleanSegments
                PlatformMetadata(
                    platform = LinkPlatform.GITHUB,
                    title = repoTitle.take(48),
                    description = if (isRelease) "Descarga oficial desde GitHub Releases" else "Repositorio oficial en GitHub",
                    actionLabel = if (isRelease) "Ver versión" else "Abrir GitHub",
                )
            }
            else -> {
                val friendlyName = humanizeDomain(host)
                PlatformMetadata(
                    platform = LinkPlatform.WEBSITE,
                    title = friendlyName,
                    description = host,
                    actionLabel = "Visitar sitio",
                )
            }
        }
    }

    private fun humanizeDomain(host: String): String {
        val base = host.substringBefore('.')
            .replace('-', ' ')
            .replace('_', ' ')
            .trim()
        if (base.isEmpty()) return host
        return base.split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase() else ch.toString() }
            }
            .take(36)
    }

    private fun invalidLink(rawUrl: String, reason: String): ProcessedLink {
        val hostCandidate = rawUrl.substringAfter("://", rawUrl)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .take(40)
            .ifBlank { "enlace" }
        return ProcessedLink(
            rawUrl = rawUrl,
            safeUrl = null,
            platform = LinkPlatform.GENERIC_EXTERNAL,
            domain = hostCandidate,
            displayTitle = "Enlace no válido",
            displayDescription = reason,
            actionLabel = "Bloqueado",
            isValid = false,
            invalidReason = reason,
            canonicalKey = "invalid:${rawUrl.trim().lowercase()}",
        )
    }

    private fun splitTrailingPunctuation(raw: String): Pair<String, String> {
        var end = raw.length
        while (end > 0) {
            val ch = raw[end - 1]
            val shouldStrip = if (ch == ')') {
                // Keep balanced closing parens in Wikipedia-style URLs
                val opens = raw.substring(0, end).count { it == '(' }
                val closes = raw.substring(0, end).count { it == ')' }
                closes > opens
            } else {
                ch in trailingPunctuationChars
            }
            if (!shouldStrip) break
            end--
        }
        return raw.substring(0, end) to raw.substring(end)
    }

    private fun appendTextSegment(segments: MutableList<EventContentSegment>, text: String) {
        if (text.isEmpty()) return
        val last = segments.lastOrNull()
        if (last is EventContentSegment.TextSegment) {
            segments[segments.lastIndex] = EventContentSegment.TextSegment(last.text + text)
        } else {
            segments += EventContentSegment.TextSegment(text)
        }
    }

    private fun normalizeCleanedText(raw: String): String {
        val lines = raw.lines()
            .map { line -> line.trimEnd() }
            .fold(mutableListOf<String>()) { acc, line ->
                val isBlank = line.isBlank()
                if (isBlank && (acc.isEmpty() || acc.last().isBlank())) {
                    acc
                } else {
                    acc.apply { add(line) }
                }
            }
        while (lines.isNotEmpty() && lines.last().isBlank()) {
            lines.removeAt(lines.lastIndex)
        }
        return lines.joinToString("\n").trim()
    }
}
