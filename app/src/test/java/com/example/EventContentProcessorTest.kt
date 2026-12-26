package com.example

import com.example.domain.events.EventContentProcessor
import com.example.domain.events.EventContentSegment
import com.example.domain.events.LinkPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventContentProcessorTest {

    @Test
    fun detectsWhatsappGroupChannelAndDirectLinks() {
        val group = EventContentProcessor.classifyAndValidate("https://chat.whatsapp.com/ABC123def456")
        assertTrue(group.isValid)
        assertEquals(LinkPlatform.WHATSAPP, group.platform)
        assertEquals("Comunidad de Grafeno ST", group.displayTitle)
        assertEquals("Abrir grupo", group.actionLabel)
        assertNotNull(group.safeUrl)

        val channel = EventContentProcessor.classifyAndValidate("https://whatsapp.com/channel/0029VaGrafeno")
        assertTrue(channel.isValid)
        assertEquals(LinkPlatform.WHATSAPP, channel.platform)
        assertEquals("Canal de WhatsApp", channel.displayTitle)
        assertEquals("Abrir canal", channel.actionLabel)

        val direct = EventContentProcessor.classifyAndValidate("https://wa.me/5215512345678")
        assertTrue(direct.isValid)
        assertEquals(LinkPlatform.WHATSAPP, direct.platform)
    }

    @Test
    fun detectsTelegramDiscordYoutubeGithubAndWebsite() {
        val tgChannel = EventContentProcessor.classifyAndValidate("https://t.me/grafenost_news")
        assertTrue(tgChannel.isValid)
        assertEquals(LinkPlatform.TELEGRAM, tgChannel.platform)
        assertEquals("@grafenost_news en Telegram", tgChannel.displayTitle)

        val tgInvite = EventContentProcessor.classifyAndValidate("https://t.me/+AbCdEfGh")
        assertTrue(tgInvite.isValid)
        assertEquals(LinkPlatform.TELEGRAM, tgInvite.platform)
        assertEquals("Grupo de Telegram", tgInvite.displayTitle)

        val discord = EventContentProcessor.classifyAndValidate("https://discord.gg/grafeno")
        assertTrue(discord.isValid)
        assertEquals(LinkPlatform.DISCORD, discord.platform)
        assertEquals("Servidor de Discord", discord.displayTitle)

        val ytVideo = EventContentProcessor.classifyAndValidate("https://youtu.be/dQw4w9WgXcQ?si=track123")
        assertTrue(ytVideo.isValid)
        assertEquals(LinkPlatform.YOUTUBE, ytVideo.platform)
        assertEquals("Video en YouTube", ytVideo.displayTitle)

        val ytChannel = EventContentProcessor.classifyAndValidate("https://www.youtube.com/@GrafenoST")
        assertTrue(ytChannel.isValid)
        assertEquals(LinkPlatform.YOUTUBE, ytChannel.platform)
        assertEquals("@GrafenoST", ytChannel.displayTitle)

        val ghRelease = EventContentProcessor.classifyAndValidate("https://github.com/grafenost/app/releases/latest")
        assertTrue(ghRelease.isValid)
        assertEquals(LinkPlatform.GITHUB, ghRelease.platform)
        assertEquals("grafenost/app", ghRelease.displayTitle)
        assertEquals("Ver versión", ghRelease.actionLabel)

        val web = EventContentProcessor.classifyAndValidate("https://grafeno-studio.org/novedades")
        assertTrue(web.isValid)
        assertEquals(LinkPlatform.WEBSITE, web.platform)
        assertEquals("Grafeno Studio", web.displayTitle)
        assertEquals("grafeno-studio.org", web.domain)
        assertEquals("Visitar sitio", web.actionLabel)
    }

    @Test
    fun extractsMultipleLinksDeduplicatesTrackingParamsAndPreservesTextOrderAndEmojis() {
        val raw = """
            ¡Hola comunidad! 🎉 Únete hoy:
            https://chat.whatsapp.com/ABC123?utm_source=app&fbclid=999
            También síguenos en https://t.me/grafenost_news.
            Repetido sin tracking: https://chat.whatsapp.com/ABC123
            ¡Nos vemos allá! 💜
        """.trimIndent()

        val processed = EventContentProcessor.process(raw)
        assertEquals(2, processed.links.size)
        assertEquals(LinkPlatform.WHATSAPP, processed.links[0].platform)
        assertEquals(LinkPlatform.TELEGRAM, processed.links[1].platform)
        assertFalse(processed.hasInvalidLinks)

        // Ensure original text order, accents, and emojis survive in cleaned text
        assertTrue(processed.cleanedText.contains("¡Hola comunidad! 🎉 Únete hoy:"))
        assertTrue(processed.cleanedText.contains("También síguenos en"))
        assertTrue(processed.cleanedText.contains("¡Nos vemos allá! 💜"))
        assertFalse(processed.cleanedText.contains("chat.whatsapp.com/ABC123"))
        assertFalse(processed.cleanedText.contains("t.me/grafenost_news"))

        // Verify segment ordering alternates text -> link -> text -> link -> text
        val linkSegments = processed.segments.filterIsInstance<EventContentSegment.LinkSegment>()
        assertEquals(2, linkSegments.size)
        assertEquals(LinkPlatform.WHATSAPP, linkSegments[0].link.platform)
        assertEquals(LinkPlatform.TELEGRAM, linkSegments[1].link.platform)
    }

    @Test
    fun excludesUrlAlreadyRenderedAsPrimaryCta() {
        val url = "https://chat.whatsapp.com/GrafenoOfficial"
        val processed = EventContentProcessor.process(
            rawText = "Únete al grupo oficial:\n$url",
            excludeCanonicalUrls = setOf("$url?utm_medium=banner"),
        )
        assertTrue(processed.links.isEmpty())
        assertTrue(processed.cleanedText.contains("Únete al grupo oficial:"))
    }

    @Test
    fun rejectsUnsafeSchemesHttpPrivateIpsAndMalformedUrls() {
        val dangerous = listOf(
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///etc/passwd",
            "content://com.android.contacts/data",
            "data:text/html,<script>alert(1)</script>",
            "blob:https://example.com/1234",
            "http://chat.whatsapp.com/ABC123",
            "https://127.0.0.1/admin",
            "https://192.168.1.10/router",
            "https://localhost/debug",
        )
        dangerous.forEach { bad ->
            val result = EventContentProcessor.classifyAndValidate(bad)
            assertFalse("Expected invalid for $bad", result.isValid)
            assertNull("Expected null safeUrl for $bad", result.safeUrl)
            assertNotNull("Expected reason for $bad", result.invalidReason)
        }

        val mixedMessage = "Visita javascript:alert(1) o http://insecure.example.com/test y https://discord.gg/ok"
        val processed = EventContentProcessor.process(mixedMessage)
        assertEquals(1, processed.links.size)
        assertEquals(LinkPlatform.DISCORD, processed.links[0].platform)
        assertEquals(2, processed.invalidLinks.size)
        assertTrue(processed.cleanedText.contains("[enlace no válido]"))
    }
}
