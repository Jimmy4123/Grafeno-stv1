package com.example.ui.screens.search

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.core.network.UrlSecurity
import com.example.domain.model.AnimeProviderId
import com.example.domain.model.CatalogFilterQuery
import com.example.domain.model.CatalogPage
import com.example.ui.theme.KoriPalette
import com.example.ui.theme.LocalAppDesign
import com.example.ui.theme.StyledButton
import com.example.ui.theme.StyledOutlinedButton
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

private class VerificationWebViewLifecycle {
    val isDisposed = AtomicBoolean(false)
    val isRenderGone = AtomicBoolean(false)
    val cleanupDone = AtomicBoolean(false)
    val destroyScheduled = AtomicBoolean(false)
}

private fun cleanupAndScheduleDestroyVerificationWebView(
    targetWebView: WebView,
    lifecycle: VerificationWebViewLifecycle,
    mainHandler: Handler,
) {
    lifecycle.isDisposed.set(true)
    if (lifecycle.cleanupDone.compareAndSet(false, true)) {
        val renderGone = lifecycle.isRenderGone.get()
        runCatching {
            targetWebView.onPause()
            targetWebView.stopLoading()
            targetWebView.webChromeClient = null
            targetWebView.webViewClient = WebViewClient()
            if (!renderGone && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                targetWebView.loadUrl("about:blank")
            }
            if (!renderGone) {
                targetWebView.clearHistory()
            }
            (targetWebView.parent as? ViewGroup)?.removeView(targetWebView)
            targetWebView.removeAllViews()
        }
    }
    if (lifecycle.destroyScheduled.compareAndSet(false, true)) {
        mainHandler.post {
            runCatching {
                (targetWebView.parent as? ViewGroup)?.removeView(targetWebView)
                targetWebView.destroy()
            }
        }
    }
}

/**
 * Vista WebView aislada para que el usuario resuelva manualmente una verificación
 * anti-bot del proveedor sin puente JavaScript, sin scripts de evasión y sin
 * acceso a los datos internos de la aplicación.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ProviderVerificationWebViewDialog(
    providerId: AnimeProviderId,
    initialUrl: String,
    filter: CatalogFilterQuery,
    onCatalogLoaded: (CatalogPage) -> Unit,
    onRetryHttp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val design = LocalAppDesign.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val safeInitialUrl = remember(initialUrl, providerId) {
        initialUrl.takeIf { ProviderVerificationPolicy.shouldAllowTopLevelNavigation(it, providerId) }
            ?: ProviderVerificationPolicy.verificationUrlFor(providerId, filter)
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var activeLifecycleRef by remember { mutableStateOf<VerificationWebViewLifecycle?>(null) }
    var webViewEpoch by remember { mutableIntStateOf(0) }
    var useSoftwareLayer by remember { mutableStateOf(false) }
    var autoRecoverAttempts by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var renderCrashed by remember { mutableStateOf(false) }
    val isDialogDisposed = remember { AtomicBoolean(false) }

    DisposableEffect(Unit) {
        onDispose {
            isDialogDisposed.set(true)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            dismissOnBackPress = true,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .testTag("verification_webview_dialog"),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("verification_webview_close"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Cerrar verificación",
                            tint = KoriPalette.TextPrimary,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                    ) {
                        Text(
                            text = "Verificación en ${providerId.displayName}",
                            style = MaterialTheme.typography.titleSmall,
                            color = KoriPalette.TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = design.primaryAccent,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = providerId.baseUrl.removePrefix("https://"),
                                style = MaterialTheme.typography.labelSmall,
                                color = KoriPalette.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            statusMessage = null
                            if (renderCrashed || activeLifecycleRef?.isRenderGone?.get() == true) {
                                useSoftwareLayer = true
                                renderCrashed = false
                                isLoading = true
                                webViewEpoch++
                            } else {
                                webViewRef?.reload()
                            }
                        },
                        modifier = Modifier.testTag("verification_webview_refresh"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Recargar página de verificación",
                            tint = KoriPalette.TextPrimary,
                        )
                    }
                    IconButton(
                        onClick = {
                            safeInitialUrl?.let { UrlSecurity.openExternalHttpsUrl(context, it) }
                        },
                        modifier = Modifier.testTag("verification_webview_external"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInBrowser,
                            contentDescription = "Abrir en navegador externo",
                            tint = KoriPalette.TextPrimary,
                        )
                    }
                }

                // Privacy & isolation notice
                Surface(
                    color = design.primaryAccent.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, design.primaryAccent.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = design.shapes.badge,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = design.primaryAccent,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Completa la prueba del sitio. Esta vista está aislada y no accede a tu cuenta ni a los datos de la app.",
                            style = MaterialTheme.typography.labelSmall,
                            color = KoriPalette.TextPrimary,
                        )
                    }
                }

                if (isLoading && !renderCrashed) {
                    LinearProgressIndicator(
                        progress = { (progress / 100f).coerceIn(0.08f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                        color = design.primaryAccent,
                    )
                }

                // Sandboxed WebView body
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                ) {
                    if (safeInitialUrl == null || renderCrashed) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = if (renderCrashed) {
                                    "El renderizador WebView de este dispositivo se detuvo. Puedes reintentar en modo seguro o abrir la verificación en tu navegador."
                                } else {
                                    "La dirección de verificación no es HTTPS pública válida."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = KoriPalette.TextSecondary,
                                textAlign = TextAlign.Center,
                            )
                            if (renderCrashed && safeInitialUrl != null) {
                                StyledButton(
                                    onClick = {
                                        UrlSecurity.openExternalHttpsUrl(context, safeInitialUrl)
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("verification_webview_open_external_fallback"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInBrowser,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Abrir en navegador")
                                }
                                StyledOutlinedButton(
                                    onClick = {
                                        statusMessage = null
                                        useSoftwareLayer = true
                                        renderCrashed = false
                                        isLoading = true
                                        webViewEpoch++
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("verification_webview_safe_retry"),
                                ) {
                                    Text(
                                        text = "Reintentar en modo seguro",
                                        color = KoriPalette.TextPrimary,
                                    )
                                }
                            }
                        }
                    } else {
                        key(webViewEpoch) {
                            val lifecycle = remember(webViewEpoch) { VerificationWebViewLifecycle() }
                            DisposableEffect(webViewEpoch) {
                                activeLifecycleRef = lifecycle
                                onDispose {
                                    webViewRef?.let { wv ->
                                        cleanupAndScheduleDestroyVerificationWebView(wv, lifecycle, mainHandler)
                                    }
                                    if (activeLifecycleRef === lifecycle) {
                                        activeLifecycleRef = null
                                        webViewRef = null
                                    }
                                }
                            }
                            AndroidView(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("verification_webview_surface"),
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        layoutParams = ViewGroup.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                        )
                                        if (useSoftwareLayer) {
                                            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                                        }
                                        settings.apply {
                                            javaScriptEnabled = true
                                            domStorageEnabled = true
                                            databaseEnabled = false
                                            allowFileAccess = false
                                            allowContentAccess = false
                                            @Suppress("DEPRECATION")
                                            allowFileAccessFromFileURLs = false
                                            @Suppress("DEPRECATION")
                                            allowUniversalAccessFromFileURLs = false
                                            @Suppress("DEPRECATION")
                                            saveFormData = false
                                            setGeolocationEnabled(false)
                                            setSupportMultipleWindows(false)
                                            javaScriptCanOpenWindowsAutomatically = false
                                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                            useWideViewPort = true
                                            loadWithOverviewMode = true
                                        }
                                        val targetWebView = this
                                        CookieManager.getInstance().apply {
                                            setAcceptCookie(true)
                                            setAcceptThirdPartyCookies(targetWebView, true)
                                        }
                                        webChromeClient = object : WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                if (lifecycle.isDisposed.get() || lifecycle.isRenderGone.get()) return
                                                progress = newProgress
                                                isLoading = newProgress in 1..99
                                            }
                                        }
                                        webViewClient = object : WebViewClient() {
                                            override fun shouldOverrideUrlLoading(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): Boolean {
                                                if (lifecycle.isDisposed.get() || lifecycle.isRenderGone.get()) return true
                                                val target = request?.url?.toString() ?: return true
                                                val allowed = ProviderVerificationPolicy.shouldAllowTopLevelNavigation(
                                                    candidateUrl = target,
                                                    provider = providerId,
                                                )
                                                if (!allowed) {
                                                    statusMessage = "Se bloqueó una redirección fuera de ${providerId.displayName}."
                                                }
                                                return !allowed
                                            }

                                            override fun shouldInterceptRequest(
                                                view: WebView?,
                                                request: WebResourceRequest?,
                                            ): WebResourceResponse? {
                                                if (lifecycle.isDisposed.get() || lifecycle.isRenderGone.get()) return null
                                                val target = request?.url?.toString() ?: return null
                                                if (ProviderVerificationPolicy.shouldAllowSubResource(target, providerId)) {
                                                    return null
                                                }
                                                return WebResourceResponse(
                                                    "text/plain",
                                                    "UTF-8",
                                                    403,
                                                    "Blocked",
                                                    emptyMap(),
                                                    ByteArrayInputStream(ByteArray(0)),
                                                )
                                            }

                                            override fun onPageStarted(
                                                view: WebView?,
                                                url: String?,
                                                favicon: Bitmap?,
                                            ) {
                                                if (lifecycle.isDisposed.get() || lifecycle.isRenderGone.get()) return
                                                isLoading = true
                                            }

                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                if (lifecycle.isDisposed.get() || lifecycle.isRenderGone.get()) return
                                                isLoading = false
                                                progress = 100
                                            }

                                            override fun onRenderProcessGone(
                                                view: WebView?,
                                                detail: RenderProcessGoneDetail?,
                                            ): Boolean {
                                                lifecycle.isRenderGone.set(true)
                                                lifecycle.isDisposed.set(true)
                                                // Defer Compose state change until after Chromium unwinds this native callback.
                                                mainHandler.post {
                                                    if (view != null) {
                                                        cleanupAndScheduleDestroyVerificationWebView(
                                                            view,
                                                            lifecycle,
                                                            mainHandler,
                                                        )
                                                    }
                                                    if (isDialogDisposed.get()) return@post
                                                    if (autoRecoverAttempts < 1) {
                                                        autoRecoverAttempts++
                                                        useSoftwareLayer = true
                                                        statusMessage = "Reintentando verificación en modo compatible…"
                                                        isLoading = true
                                                        webViewEpoch++
                                                    } else {
                                                        renderCrashed = true
                                                        isLoading = false
                                                    }
                                                }
                                                return true
                                            }
                                        }
                                        loadUrl(safeInitialUrl)
                                        webViewRef = this
                                    }
                                },
                            )
                        }
                    }
                }

                // Bottom action controls
                Surface(
                    tonalElevation = 3.dp,
                    color = design.colors.surfaceElevated,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(PaddingValues(horizontal = 16.dp, vertical = 12.dp)),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        statusMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.labelMedium,
                                color = KoriPalette.BadgeAmber,
                                modifier = Modifier.testTag("verification_webview_status"),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            StyledButton(
                                onClick = {
                                    val wv = webViewRef
                                    val lc = activeLifecycleRef
                                    if (wv == null || lc == null || lc.isDisposed.get() || lc.isRenderGone.get() || renderCrashed) {
                                        statusMessage = "La vista aún no está lista. Reintenta o abre en navegador."
                                        return@StyledButton
                                    }
                                    wv.evaluateJavascript(
                                        "(function(){return document.documentElement?document.documentElement.outerHTML:'';})();",
                                    ) { raw ->
                                        if (isDialogDisposed.get() || lc.isDisposed.get() || lc.isRenderGone.get()) return@evaluateJavascript
                                        val html = ProviderVerificationPolicy.decodeEvaluateJavascriptString(raw)
                                            .orEmpty()
                                        when (
                                            val result = ProviderVerificationPolicy.parseCapturedPage(
                                                provider = providerId,
                                                html = html,
                                                page = filter.page.coerceAtLeast(1),
                                                filter = filter,
                                            )
                                        ) {
                                            is CapturedPageResult.Parsed -> onCatalogLoaded(result.page)
                                            CapturedPageResult.StillChallenged -> {
                                                statusMessage = "Aún falta completar la verificación anti-bot en la página."
                                            }
                                            is CapturedPageResult.Invalid -> {
                                                statusMessage = result.message
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("verification_webview_apply"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Cargar catálogo",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            StyledOutlinedButton(
                                onClick = onRetryHttp,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("verification_webview_retry_http"),
                            ) {
                                Text(
                                    text = "Reintentar",
                                    color = KoriPalette.TextPrimary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
