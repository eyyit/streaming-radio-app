package com.impostorlabs.streamingradio.playback

import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Retains HTTP endpoint information while removing private address components. */
internal object DiagnosticUrls {
    private const val ADDRESS_LENGTH_LIMIT = 8192
    private const val ABSENT_ENDPOINT = "[no-uri]"
    private const val HIDDEN_ENDPOINT = "[redacted-uri]"

    private val addressInMessage = Regex("(?i)[a-z][a-z0-9+.-]*://[^\\s\"'<>]+")
    private val addressAtStart = Regex("(?i)^[a-z][a-z0-9+.-]*://")

    fun endpoint(raw: String?): String {
        if (raw == null) return ABSENT_ENDPOINT
        if (raw.length > ADDRESS_LENGTH_LIMIT) return HIDDEN_ENDPOINT

        return runCatching {
            extractHttpEndpoint(URI(raw))
        }.getOrDefault(HIDDEN_ENDPOINT)
    }

    fun text(value: String): String {
        val normalized = value.replace("\\/", "/")
        val standalone = normalized.trim()
        if (addressAtStart.containsMatchIn(standalone) &&
            (!standalone.any(Char::isWhitespace) || standalone.any(Char::isISOControl))
        ) {
            return endpoint(standalone)
        }

        return addressInMessage.replace(normalized) { address ->
            endpoint(address.value)
        }
    }

    /** Messages and nested causes are deliberately excluded from diagnostics. */
    fun failure(error: Throwable): String = error.javaClass.simpleName

    /** Updates nested values without replacing the caller's object. */
    fun redact(fields: JSONObject): JSONObject {
        val names = fields.keys().asSequence().toList()
        names.forEach { name ->
            fields.put(name, redactStructuredValue(fields.get(name)))
        }
        return fields
    }

    private fun extractHttpEndpoint(uri: URI): String {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        when (scheme) {
            "http", "https" -> Unit
            else -> return HIDDEN_ENDPOINT
        }

        val host = uri.host?.takeIf { it.isNotBlank() } ?: return HIDDEN_ENDPOINT
        val port = uri.port
        if (port != -1 && port !in 1..65535) return HIDDEN_ENDPOINT

        return buildString {
            append(scheme)
            append("://")
            append(host)
            if (port != -1) {
                append(':')
                append(port)
            }
            append("/[redacted]")
        }
    }

    private fun redactStructuredValue(entry: Any?): Any? = when (entry) {
        is String -> text(entry)
        is JSONObject -> redact(entry)
        is JSONArray -> redactArrayValues(entry)
        else -> entry
    }

    private fun redactArrayValues(array: JSONArray): JSONArray = array.apply {
        repeat(length()) { index ->
            put(index, redactStructuredValue(get(index)))
        }
    }
}
