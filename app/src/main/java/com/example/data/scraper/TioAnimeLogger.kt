package com.example.data.scraper

import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Logger técnico estructurado para el proveedor TioAnime.
 * Redacta query strings, fragmentos, tokens y nunca registra cookies,
 * credenciales ni cabeceras privadas.
 */
object TioAnimeLogger {
    private const val TAG = "GrafenoTioAnime"

    /** Sink reemplazable en pruebas unitarias para inspeccionar registros sin Logcat. */
    @Volatile
    var sink: ((level: Int, tag: String, message: String) -> Unit)? = null

    fun redactUrl(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return "<empty>"
        val parsed = trimmed.toHttpUrlOrNull() ?: return "<invalid-url>"
        val path = parsed.encodedPath.take(140)
        return "${parsed.scheme}://${parsed.host}$path"
    }

    fun d(operation: String, fields: Map<String, Any?> = emptyMap()) {
        emit(Log.DEBUG, format(operation, fields))
    }

    fun i(operation: String, fields: Map<String, Any?> = emptyMap()) {
        emit(Log.INFO, format(operation, fields))
    }

    fun w(operation: String, fields: Map<String, Any?> = emptyMap()) {
        emit(Log.WARN, format(operation, fields))
    }

    fun e(operation: String, fields: Map<String, Any?> = emptyMap(), throwable: Throwable? = null) {
        val base = format(operation, fields)
        val detail = throwable?.let { " err=${it::class.java.simpleName}" }.orEmpty()
        emit(Log.ERROR, "$base$detail")
    }

    private fun format(operation: String, fields: Map<String, Any?>): String {
        if (fields.isEmpty()) return "op=$operation"
        return buildString {
            append("op=").append(operation)
            fields.forEach { (key, value) ->
                val lower = key.lowercase()
                val safeValue = when {
                    lower.contains("cookie") ||
                        lower.contains("token") ||
                        lower.contains("authorization") ||
                        lower.contains("secret") ||
                        lower.contains("password") ||
                        lower.contains("credential") -> "<redacted>"
                    lower.contains("url") || lower.contains("poster") || lower.contains("redirect") -> {
                        val raw = value?.toString()
                        if (raw.isNullOrBlank()) "<none>" else redactUrl(raw)
                    }
                    else -> value?.toString()?.replace('\n', ' ')?.take(180) ?: "null"
                }
                append(' ').append(key).append('=').append(safeValue)
            }
        }
    }

    private fun emit(level: Int, message: String) {
        val customSink = sink
        if (customSink != null) {
            customSink(level, TAG, message)
            return
        }
        runCatching {
            when (level) {
                Log.DEBUG -> Log.d(TAG, message)
                Log.INFO -> Log.i(TAG, message)
                Log.WARN -> Log.w(TAG, message)
                else -> Log.e(TAG, message)
            }
        }
    }
}
