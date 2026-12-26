package com.example.domain.model

import androidx.annotation.Keep

/**
 * Clasificación segura y sin datos sensibles de la causa por la que un proveedor
 * rechazó o no pudo entregar una respuesta utilizable.
 */
@Keep
enum class ProviderBlockReason(
    val shortLabel: String,
    val userTitle: String,
) {
    CLOUDFLARE_CHALLENGE(
        shortLabel = "Protección anti-bot",
        userTitle = "Bloqueado por protección anti-bot",
    ),
    WAF_OR_FORBIDDEN(
        shortLabel = "Acceso restringido",
        userTitle = "Acceso rechazado por el proveedor",
    ),
    RATE_LIMITED(
        shortLabel = "Límite de peticiones",
        userTitle = "Demasiadas peticiones recientes",
    ),
    UNEXPECTED_CONTENT_TYPE(
        shortLabel = "Formato inesperado",
        userTitle = "Respuesta con formato inesperado",
    ),
    SCHEMA_MISMATCH(
        shortLabel = "Estructura cambiada",
        userTitle = "Cambió la estructura del catálogo",
    ),
}

/**
 * Metadatos seguros de diagnóstico para UI y telemetría local.
 * No almacena cookies, tokens, IPs, Ray IDs ni cuerpos HTML crudos.
 */
data class ProviderFailureDiagnostics(
    val providerId: AnimeProviderId,
    val statusCode: Int? = null,
    val reason: ProviderBlockReason,
    val serverLabel: String? = null,
    val retryAfterSeconds: Int? = null,
) {
    fun technicalSummary(): String = buildList {
        add(providerId.displayName)
        if (statusCode != null && statusCode > 0) add("HTTP $statusCode")
        add(reason.shortLabel)
        if (!serverLabel.isNullOrBlank()) add(serverLabel)
    }.joinToString(" · ")

    fun userExplanation(): String = when (reason) {
        ProviderBlockReason.CLOUDFLARE_CHALLENGE ->
            "${providerId.displayName} exige verificación anti-bot en navegador y bloquea la consulta directa" +
                statusSuffix() +
                ". Puedes cambiar a otro proveedor disponible o abrirlo en tu navegador."
        ProviderBlockReason.WAF_OR_FORBIDDEN ->
            "${providerId.displayName} rechazó el acceso directo desde esta red o cliente" +
                statusSuffix() +
                ". Puede deberse a reglas de seguridad o al rango de IP. Prueba otro proveedor o abre el sitio en navegador."
        ProviderBlockReason.RATE_LIMITED -> {
            val waitHint = retryAfterSeconds?.takeIf { it > 0 }?.let { " Intenta de nuevo en ${it}s." }.orEmpty()
            "${providerId.displayName} limitó temporalmente las consultas" +
                statusSuffix() +
                ".$waitHint"
        }
        ProviderBlockReason.UNEXPECTED_CONTENT_TYPE ->
            "${providerId.displayName} devolvió una página distinta al formato esperado (posible filtro de seguridad o redirección interna)."
        ProviderBlockReason.SCHEMA_MISMATCH ->
            "La página de ${providerId.displayName} no contiene la estructura de catálogo esperada. Puede haber cambiado su diseño o mostrar una verificación previa."
    }

    private fun statusSuffix(): String =
        if (statusCode != null && statusCode > 0) " (HTTP $statusCode)" else ""
}
