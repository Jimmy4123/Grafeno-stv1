package com.example.core.network

import android.content.Context
import com.example.core.concurrency.AppDispatchers
import com.example.domain.model.ProviderBlockReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class HttpRequestProfile {
    DOCUMENT_NAVIGATION,
    AJAX_JSON,
}

sealed class ScraperException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class Blocked(
        val statusCode: Int,
        message: String,
        val reason: ProviderBlockReason = ProviderBlockReason.WAF_OR_FORBIDDEN,
        val serverLabel: String? = null,
        val retryAfterSeconds: Int? = null,
    ) : ScraperException(message)

    class NotFound(message: String) : ScraperException(message)

    class Network(
        message: String,
        cause: Throwable? = null,
        val reason: ProviderBlockReason? = null,
    ) : ScraperException(message, cause)
}

data class HttpFetchResult(
    val url: String,
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String,
    val body: String,
    val latencyMs: Long = 0L,
)

data class HttpProbeResult(
    val url: String,
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String,
    val isReachable: Boolean,
    val latencyMs: Long,
)

class InMemoryCookieJar(
    private val maxHosts: Int = 128,
    private val maxCookiesPerHost: Int = 64,
) : CookieJar {
    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val host = url.host
        val now = System.currentTimeMillis()
        if (!store.containsKey(host) && store.size >= maxHosts) {
            pruneExpiredAndEmpty(now)
            if (!store.containsKey(host) && store.size >= maxHosts) {
                store.keys.firstOrNull()?.let { store.remove(it) }
            }
        }
        val existing = store.getOrPut(host) { mutableListOf() }
        synchronized(existing) {
            existing.removeAll { it.expiresAt <= now }
            cookies.forEach { fresh ->
                existing.removeAll { it.name == fresh.name }
                if (fresh.expiresAt > now) {
                    existing.add(fresh)
                }
            }
            if (existing.size > maxCookiesPerHost) {
                existing.subList(0, existing.size - maxCookiesPerHost).clear()
            }
            if (existing.isEmpty()) {
                store.remove(host, existing)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        val host = url.host
        val existing = store[host] ?: return emptyList()
        return synchronized(existing) {
            existing.removeAll { it.expiresAt <= now }
            if (existing.isEmpty()) {
                store.remove(host, existing)
                emptyList()
            } else {
                existing.filter { it.matches(url) }
            }
        }
    }

    private fun pruneExpiredAndEmpty(now: Long) {
        val iter = store.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            synchronized(entry.value) {
                entry.value.removeAll { it.expiresAt <= now }
                if (entry.value.isEmpty()) {
                    iter.remove()
                }
            }
        }
    }

    fun clear() {
        store.clear()
    }
}

class AnimeAv1HttpClient(context: Context) {
    private val appContext = context.applicationContext
    private val deviceProfile by lazy {
        com.example.core.device.DevicePerformance.profile(appContext)
    }
    private val httpCache: Cache by lazy {
        Cache(File(appContext.cacheDir, "animeav1_http_cache"), deviceProfile.okHttpCacheBytes)
    }
    private val cookieJar = InMemoryCookieJar()

    @Volatile
    var activeUserAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    @Volatile
    var activeReferer: String = "${UrlSecurity.DEFAULT_BASE_URL}/"

    private data class CachedDnsEntry(
        val addresses: List<InetAddress>,
        val cachedAtMs: Long,
    )

    private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()
    private val dnsCacheTtlMs = 60_000L

    private val publicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!UrlSecurity.isPublicHost(hostname)) {
                throw UnknownHostException("Host no público bloqueado: $hostname")
            }
            val key = hostname.lowercase()
            val now = System.currentTimeMillis()
            dnsCache[key]?.let { cached ->
                if (now - cached.cachedAtMs < dnsCacheTtlMs) {
                    return cached.addresses
                }
            }

            val resolved = Dns.SYSTEM.lookup(hostname)
            val safe = resolved.filter { UrlSecurity.isPublicResolvedAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Dirección IP no pública bloqueada para $hostname")
            }
            if (dnsCache.size >= 64) {
                dnsCache.entries.removeIf { now - it.value.cachedAtMs >= dnsCacheTtlMs }
            }
            dnsCache[key] = CachedDnsEntry(safe, now)
            return safe
        }
    }

    val okHttpClient: OkHttpClient by lazy {
        val boundedDispatcher = Dispatcher().apply {
            maxRequests = deviceProfile.okHttpMaxRequests
            maxRequestsPerHost = deviceProfile.okHttpMaxRequestsPerHost
        }
        OkHttpClient.Builder()
            .cache(httpCache)
            .cookieJar(cookieJar)
            .dns(publicDns)
            .dispatcher(boundedDispatcher)
            .connectionPool(ConnectionPool(10, 5, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                if (!UrlSecurity.isAllowedHttpUrl(req.url)) {
                    throw IOException("URL bloqueada por política HTTPS público.")
                }
                chain.proceed(req)
            }
            .addNetworkInterceptor { chain ->
                if (!UrlSecurity.isAllowedHttpUrl(chain.request().url)) {
                    throw IOException("Destino de redirección bloqueado por política HTTPS público.")
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    private val restrictedRedirectClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val mediaConnectionPool by lazy {
        ConnectionPool(6, 5, TimeUnit.MINUTES)
    }

    /**
     * Cliente OkHttp dedicado exclusivamente a reproducción de video (ExoPlayer).
     * - Sin caché HTTP de OkHttp (evita doble caché y corrupción de Range con SimpleCache).
     * - Sin callTimeout global (los streams MP4/HLS largos o lentos nunca se cortan a los 12s).
     * - Dispatcher y ConnectionPool aislados para que scraping, Coil o sondas no saturen el streaming.
     */
    val mediaStreamingOkHttpClient: OkHttpClient by lazy {
        val isLow = deviceProfile.tier == com.example.core.device.DeviceTier.LOW
        val mediaDispatcher = Dispatcher().apply {
            maxRequests = if (isLow) 8 else 16
            maxRequestsPerHost = if (isLow) 4 else 8
        }
        okHttpClient.newBuilder()
            .cache(null)
            .dispatcher(mediaDispatcher)
            .connectionPool(mediaConnectionPool)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .cache(null)
            .callTimeout(3_500L, TimeUnit.MILLISECONDS)
            .connectTimeout(3_000L, TimeUnit.MILLISECONDS)
            .readTimeout(3_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun prewarmHosts(urls: List<String>, warmSockets: Boolean = false) = withContext(AppDispatchers.io) {
        val validUrls = urls.mapNotNull { UrlSecurity.validatePublicHttpsUrl(it) }
        val hosts = validUrls
            .mapNotNull { runCatching { java.net.URI(it).host?.lowercase() }.getOrNull() }
            .distinct()
        hosts.forEach { host ->
            runCatching { publicDns.lookup(host) }
        }
        if (warmSockets) {
            val origins = validUrls
                .mapNotNull { UrlSecurity.normalizePublicBaseUrl(it) }
                .distinct()
                .take(3)
            origins.forEach { origin ->
                runCatching {
                    val req = Request.Builder()
                        .url("$origin/")
                        .header("User-Agent", activeUserAgent)
                        .header("Connection", "keep-alive")
                        .header("Range", "bytes=0-0")
                        .head()
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        runCatching { resp.body?.close() }
                    }
                }
            }
        }
    }

    suspend fun fetchText(
        url: String,
        referer: String? = null,
        bypassCache: Boolean = false,
        userAgent: String? = null,
        allowedRedirectHosts: Set<String>? = null,
        profile: HttpRequestProfile = HttpRequestProfile.DOCUMENT_NAVIGATION,
    ): HttpFetchResult = withContext(AppDispatchers.io) {
        executeFetchText(
            url = url,
            referer = referer,
            bypassCache = bypassCache,
            userAgent = userAgent?.takeIf { it.isNotBlank() } ?: activeUserAgent,
            allowedRedirectHosts = allowedRedirectHosts,
            profile = profile,
            validateUrl = { UrlSecurity.validatePublicHttpsUrl(it) },
            standardClient = okHttpClient,
            restrictedClient = restrictedRedirectClient,
        )
    }

    private fun Response.toFetchResult(url: String, startedAtMs: Long): HttpFetchResult =
        responseToFetchResult(this, url, startedAtMs)

    suspend fun probeUrl(
        url: String,
        headers: Map<String, String> = emptyMap(),
        useRangeHeader: Boolean = true,
    ): HttpProbeResult = withContext(AppDispatchers.io) {
        val safeUrl = UrlSecurity.validatePublicHttpsUrl(url)
            ?: return@withContext HttpProbeResult(
                url = url,
                finalUrl = url,
                statusCode = 400,
                contentType = "",
                isReachable = false,
                latencyMs = 1L,
            )
        val started = System.currentTimeMillis()
        runCatching {
            val req = Request.Builder()
                .url(safeUrl)
                .header("User-Agent", headers["User-Agent"] ?: activeUserAgent)
                .header("Connection", "keep-alive")
                .apply {
                    if (useRangeHeader) {
                        header("Range", "bytes=0-511")
                    }
                    headers.forEach { (k, v) ->
                        if (!k.equals("User-Agent", ignoreCase = true)) {
                            val sanitizedValue = if (k.equals("Referer", ignoreCase = true)) {
                                UrlSecurity.validatePublicHttpsUrl(v) ?: return@forEach
                            } else {
                                v
                            }
                            header(k, sanitizedValue)
                        }
                    }
                }
                .get()
                .build()

            probeClient.newCall(req).execute().use { response ->
                val code = response.code
                val contentType = response.header("Content-Type").orEmpty()
                // Read a small prefix so Range responses drain cleanly and return the socket to ConnectionPool
                runCatching { response.body?.source()?.request(512L) }
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                val ok = code in 200..399 || code == 416
                HttpProbeResult(
                    url = url,
                    finalUrl = response.request.url.toString(),
                    statusCode = code,
                    contentType = contentType,
                    isReachable = ok,
                    latencyMs = elapsed,
                )
            }
        }.getOrElse {
            HttpProbeResult(
                url = url,
                finalUrl = url,
                statusCode = 0,
                contentType = "",
                isReachable = false,
                latencyMs = (System.currentTimeMillis() - started).coerceAtLeast(1L),
            )
        }
    }

    private fun looksLikeBotChallenge(statusCode: Int, body: String): Boolean =
        isBotChallengeResponse(statusCode = statusCode, body = body, cfMitigated = null)

    fun measureTotalCacheBytes(appCacheDir: File): Long {
        fun folderSize(dir: File): Long {
            if (!dir.exists()) return 0L
            return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        return folderSize(appCacheDir)
    }

    private fun readBodyBounded(body: okhttp3.ResponseBody?, maxBytes: Long = 6L * 1024L * 1024L): String =
        readResponseBodyBounded(body, maxBytes)

    private companion object {
        val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }

    fun clearCaches() {
        runCatching { httpCache.evictAll() }
        cookieJar.clear()
        dnsCache.clear()
    }
}

internal data class RestrictedFetchResponse(
    val statusCode: Int,
    val location: String? = null,
    val result: HttpFetchResult? = null,
)

internal suspend fun fetchWithRestrictedRedirects(
    initialUrl: String,
    allowedHosts: Set<String>,
    validateUrl: (String) -> String?,
    maxRedirects: Int = 5,
    fetchOnce: suspend (String) -> RestrictedFetchResponse,
): HttpFetchResult {
    val normalizedHosts = allowedHosts.mapTo(mutableSetOf()) { it.lowercase() }
    var currentUrl = validateUrl(initialUrl)
        ?: throw ScraperException.Network("URL inicial fuera de HTTPS público.")

    repeat(maxRedirects + 1) { redirectCount ->
        val safeCurrent = validateUrl(currentUrl)
            ?: throw ScraperException.Network("Destino de redirección fuera de HTTPS público.")
        val currentHost = URI(safeCurrent).host?.lowercase()
            ?: throw ScraperException.Network("URL sin host válido.")
        if (currentHost !in normalizedHosts) {
            throw ScraperException.Network("Host inicial o destino de redirección fuera de la allowlist.")
        }

        val response = fetchOnce(safeCurrent)
        if (response.statusCode !in setOf(300, 301, 302, 303, 307, 308)) {
            return response.result
                ?: throw ScraperException.Network("Respuesta final sin contenido.")
        }
        if (redirectCount >= maxRedirects) {
            throw ScraperException.Network("Se excedió el límite de redirecciones permitido.")
        }
        val location = response.location
            ?: throw ScraperException.Network("Redirección sin encabezado Location.")
        val resolved = runCatching { URI(safeCurrent).resolve(location).toString() }.getOrNull()
            ?: throw ScraperException.Network("Destino de redirección inválido.")
        val safeTarget = validateUrl(resolved)
            ?: throw ScraperException.Network("Destino de redirección fuera de HTTPS público.")
        val targetHost = URI(safeTarget).host?.lowercase()
            ?: throw ScraperException.Network("Destino de redirección sin host válido.")
        if (targetHost !in normalizedHosts) {
            throw ScraperException.Network("Destino de redirección fuera de la allowlist.")
        }
        currentUrl = safeTarget
    }
    throw ScraperException.Network("No se pudo completar la cadena de redirecciones.")
}

private val REDIRECT_STATUS_CODES = setOf(300, 301, 302, 303, 307, 308)

private val KNOWN_SERVER_LABELS = listOf(
    "cloudflare" to "Cloudflare",
    "litespeed" to "LiteSpeed",
    "nginx" to "nginx",
    "apache" to "Apache",
    "caddy" to "Caddy",
    "ddos-guard" to "DDoS-Guard",
    "akamai" to "Akamai",
    "fastly" to "Fastly",
)

internal fun sanitizeServerLabel(rawServer: String?): String? {
    val normalized = rawServer?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return KNOWN_SERVER_LABELS.firstOrNull { (token, _) -> normalized.contains(token) }?.second
}

internal fun parseRetryAfterSeconds(rawRetryAfter: String?): Int? {
    val trimmed = rawRetryAfter?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toIntOrNull() ?: return null
    return seconds.coerceIn(1, 60)
}

internal fun normalizeRefererHeader(rawReferer: String?): String? {
    val candidate = rawReferer?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return candidate
    return if (uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null) {
        "$candidate/"
    } else {
        candidate
    }
}

internal fun isBotChallengeResponse(
    statusCode: Int,
    body: String,
    cfMitigated: String?,
): Boolean {
    if (cfMitigated?.contains("challenge", ignoreCase = true) == true) return true
    if (statusCode == 503 && body.contains("cf-browser-verification", ignoreCase = true)) return true
    if (body.contains("_cf_chl_opt", ignoreCase = true) ||
        body.contains("challenge-platform", ignoreCase = true)
    ) {
        return true
    }
    return (body.contains("Just a moment...", ignoreCase = true) &&
        body.contains("cloudflare", ignoreCase = true)) ||
        body.contains("Attention Required! | Cloudflare", ignoreCase = true) ||
        body.contains("enable javascript and cookies to continue", ignoreCase = true)
}

internal fun buildProfiledRequest(
    requestUrl: String,
    userAgent: String,
    referer: String?,
    bypassCache: Boolean,
    profile: HttpRequestProfile,
): Request {
    val normalizedReferer = normalizeRefererHeader(referer)
    val fetchSite = if (normalizedReferer == null) {
        "none"
    } else {
        val targetHost = runCatching { URI(requestUrl).host }.getOrNull()
        val refererHost = runCatching { URI(normalizedReferer).host }.getOrNull()
        if (targetHost != null && refererHost != null && targetHost.equals(refererHost, ignoreCase = true)) {
            "same-origin"
        } else {
            "cross-site"
        }
    }

    return Request.Builder()
        .url(requestUrl)
        .header("User-Agent", userAgent)
        .header("Accept-Language", "es-ES,es;q=0.9,en-US;q=0.8,en;q=0.7")
        .apply {
            when (profile) {
                HttpRequestProfile.DOCUMENT_NAVIGATION -> {
                    header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                    )
                    header("Upgrade-Insecure-Requests", "1")
                    header("Sec-Fetch-Dest", "document")
                    header("Sec-Fetch-Mode", "navigate")
                    header("Sec-Fetch-Site", fetchSite)
                    header("Sec-Fetch-User", "?1")
                }
                HttpRequestProfile.AJAX_JSON -> {
                    header("Accept", "application/json, text/javascript, */*; q=0.01")
                    header("X-Requested-With", "XMLHttpRequest")
                    header("Sec-Fetch-Dest", "empty")
                    header("Sec-Fetch-Mode", "cors")
                    header("Sec-Fetch-Site", fetchSite)
                }
            }
            normalizedReferer?.let { header("Referer", it) }
            if (bypassCache) header("Cache-Control", "no-cache")
        }
        .build()
}

internal fun readResponseBodyBounded(
    body: okhttp3.ResponseBody?,
    maxBytes: Long = 6L * 1024L * 1024L,
): String {
    if (body == null) return ""
    val declared = body.contentLength()
    if (declared > maxBytes) {
        throw ScraperException.Network("Respuesta demasiado grande ($declared bytes).")
    }
    val source = body.source()
    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val out = okio.Buffer()
    var total = 0L
    val chunk = ByteArray(16 * 1024)
    source.inputStream().use { input ->
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw ScraperException.Network("Respuesta excede el límite seguro de $maxBytes bytes.")
            }
            out.write(chunk, 0, read)
        }
    }
    return out.readString(charset)
}

internal fun responseToFetchResult(
    response: Response,
    url: String,
    startedAtMs: Long,
): HttpFetchResult {
    val code = response.code
    val contentType = response.header("Content-Type").orEmpty()
    val serverLabel = sanitizeServerLabel(response.header("Server"))
    val hasCfRay = !response.header("CF-Ray").isNullOrBlank()
    val cfMitigated = response.header("cf-mitigated")
    val retryAfterSeconds = parseRetryAfterSeconds(response.header("Retry-After"))
    val body = readResponseBodyBounded(response.body)
    val isChallenge = isBotChallengeResponse(code, body, cfMitigated)

    when {
        code == 404 || code == 410 -> throw ScraperException.NotFound(
            "Recurso no encontrado en $url (HTTP $code).",
        )
        code == 429 -> throw ScraperException.Blocked(
            statusCode = code,
            message = "Límite de peticiones alcanzado (HTTP 429).",
            reason = ProviderBlockReason.RATE_LIMITED,
            serverLabel = serverLabel,
            retryAfterSeconds = retryAfterSeconds,
        )
        code == 403 || isChallenge -> {
            val reason = if (isChallenge || (hasCfRay && serverLabel == "Cloudflare")) {
                ProviderBlockReason.CLOUDFLARE_CHALLENGE
            } else {
                ProviderBlockReason.WAF_OR_FORBIDDEN
            }
            val msg = if (reason == ProviderBlockReason.CLOUDFLARE_CHALLENGE) {
                "Acceso bloqueado por protección anti-bot/Cloudflare (HTTP $code)."
            } else {
                "Acceso rechazado por el proveedor (HTTP $code)."
            }
            throw ScraperException.Blocked(
                statusCode = code,
                message = msg,
                reason = reason,
                serverLabel = serverLabel ?: if (hasCfRay) "Cloudflare" else null,
                retryAfterSeconds = retryAfterSeconds,
            )
        }
        code == 408 || code >= 500 -> throw IOException("El servidor respondió HTTP $code.")
        !response.isSuccessful -> throw ScraperException.Network("Error HTTP $code al consultar $url")
    }
    return HttpFetchResult(
        url = url,
        finalUrl = response.request.url.toString(),
        statusCode = code,
        contentType = contentType,
        body = body,
        latencyMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(1L),
    )
}

internal suspend fun executeFetchText(
    url: String,
    referer: String? = null,
    bypassCache: Boolean = false,
    userAgent: String,
    allowedRedirectHosts: Set<String>? = null,
    profile: HttpRequestProfile = HttpRequestProfile.DOCUMENT_NAVIGATION,
    validateUrl: (String) -> String?,
    standardClient: OkHttpClient,
    restrictedClient: OkHttpClient,
    delayMs: suspend (Long) -> Unit = { delay(it) },
): HttpFetchResult {
    val safeUrl = validateUrl(url)
        ?: throw ScraperException.Network("URL rechazada por política HTTPS público.")
    val safeReferer = referer?.let(validateUrl)
    val normalizedAllowedHosts = allowedRedirectHosts
        ?.mapTo(mutableSetOf()) { it.trim().lowercase() }
    if (normalizedAllowedHosts != null) {
        val initialHost = URI(safeUrl).host?.lowercase()
            ?: throw ScraperException.Network("URL inicial sin host válido.")
        if (initialHost !in normalizedAllowedHosts) {
            throw ScraperException.Network("Host inicial fuera de los dominios permitidos.")
        }
    }

    var lastError: Throwable? = null
    repeat(2) { attempt ->
        val started = System.currentTimeMillis()
        try {
            val requestForUrl: (String) -> Request = { requestUrl ->
                buildProfiledRequest(
                    requestUrl = requestUrl,
                    userAgent = userAgent,
                    referer = safeReferer,
                    bypassCache = bypassCache,
                    profile = profile,
                )
            }
            return if (normalizedAllowedHosts != null) {
                fetchWithRestrictedRedirects(
                    initialUrl = safeUrl,
                    allowedHosts = normalizedAllowedHosts,
                    validateUrl = validateUrl,
                ) { nextUrl ->
                    restrictedClient.newCall(requestForUrl(nextUrl)).awaitResponseCancellable().use { response ->
                        if (response.code in REDIRECT_STATUS_CODES) {
                            RestrictedFetchResponse(
                                statusCode = response.code,
                                location = response.header("Location"),
                            )
                        } else {
                            RestrictedFetchResponse(
                                statusCode = response.code,
                                result = responseToFetchResult(response, url, started),
                            )
                        }
                    }
                }
            } else {
                standardClient.newCall(requestForUrl(safeUrl)).awaitResponseCancellable().use { response ->
                    responseToFetchResult(response, url, started)
                }
            }
        } catch (e: ScraperException.Blocked) {
            // Never retry HTTP 403 / anti-bot challenges; retry 429 once only with short Retry-After <= 2s
            val shortWaitSec = e.retryAfterSeconds
            if (e.reason == ProviderBlockReason.RATE_LIMITED && attempt == 0 && shortWaitSec != null && shortWaitSec <= 2) {
                lastError = e
                delayMs((shortWaitSec * 1000L).coerceIn(350L, 2_000L))
            } else {
                throw e
            }
        } catch (e: ScraperException) {
            throw e
        } catch (e: IOException) {
            val networkError = ScraperException.Network(
                "Error de red: ${e.message ?: "sin conexión"}",
                e,
            )
            lastError = networkError
            if (attempt == 0) {
                delayMs(350L)
            } else {
                throw networkError
            }
        }
    }
    throw lastError ?: ScraperException.Network("No se pudo completar la petición.")
}

private suspend fun Call.awaitResponseCancellable(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

