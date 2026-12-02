package com.impostorlabs.streamingradio.playback

import com.impostorlabs.streamingradio.net.SafeHttp
import java.io.IOException

/** Reads song and image references from a bounded ICY metadata block. */
internal object IcyArtworkParser {
    private const val BLOCK_BYTE_LIMIT = 4080
    private const val IMAGE_REFERENCE_BYTE_LIMIT = 2048

    /**
     * Absent: hasField is false.
     * Malformed: hasField is true and the corresponding value is null.
     * Explicitly empty: hasField is true and the corresponding value is "".
     */
    data class Update(
        val title: String?,
        val artworkUrl: String?,
        val hasTitle: Boolean,
        val hasArtwork: Boolean
    )

    fun parse(raw: String): Update {
        if (raw.length > BLOCK_BYTE_LIMIT ||
            raw.toByteArray(Charsets.UTF_8).size > BLOCK_BYTE_LIMIT
        ) {
            return Update(null, null, false, false)
        }

        val event = BroadcastEvent()
        val fields = FieldReader(raw.trimEnd { it == '\u0000' || it.isWhitespace() })
        while (true) {
            val field = fields.next() ?: break
            event.include(field)
        }
        return event.toUpdate()
    }

    private class BroadcastEvent {
        private var songSupplied = false
        private var songText: String? = null
        private var imageSupplied = false
        private var imageReference: String? = null

        fun include(field: BroadcastField) {
            when {
                field.name.equals("StreamTitle", ignoreCase = true) -> {
                    songSupplied = true
                    songText = field.text?.trim()
                }
                field.name.equals("StreamArtwork", ignoreCase = true) -> {
                    imageSupplied = true
                    // Each occurrence replaces the preceding occurrence, including
                    // malformed values. An earlier clear must not survive a later
                    // malformed field and masquerade as that field's value.
                    imageReference = when (val reference = field.text) {
                        null -> null
                        "" -> ""
                        else -> validArtworkUrl(reference)
                    }
                }
            }
        }

        fun toUpdate(): Update = Update(
            title = songText,
            artworkUrl = imageReference,
            hasTitle = songSupplied,
            hasArtwork = imageSupplied,
        )
    }

    /** A null text denotes malformed syntax; an empty text is an explicit value. */
    private data class BroadcastField(val name: String, val text: String?)

    /**
     * One scanner owns field boundaries for both known and unknown fields.
     * Semicolons within quotes or behind an escape never start another field.
     */
    private class FieldReader(private val source: String) {
        private var position = 0

        fun next(): BroadcastField? {
            while (position < source.length) {
                skipSeparators()
                if (position == source.length) return null

                val nameStart = position
                while (position < source.length &&
                    (source[position].isLetterOrDigit() || source[position] == '_')
                ) {
                    position++
                }

                val name = source.substring(nameStart, position)
                position = afterWhitespace(position)
                if (name.isEmpty() || position == source.length || source[position] != '=') {
                    skipMalformedField()
                    continue
                }

                position = afterWhitespace(position + 1)
                return BroadcastField(name, readQuotedText())
            }
            return null
        }

        private fun readQuotedText(): String? {
            if (position == source.length) return null

            val delimiter = source[position]
            if (delimiter != '\'' && delimiter != '"') {
                skipMalformedField()
                return null
            }

            position++
            val text = StringBuilder()
            while (position < source.length) {
                val character = source[position++]
                when {
                    character == '\u0000' -> {
                        position = source.length
                        return null
                    }
                    character == '\\' -> {
                        if (position == source.length) return null
                        val escaped = source[position++]
                        if (escaped == '\u0000') {
                            position = source.length
                            return null
                        }
                        when (escaped) {
                            '\\', '\'', '"', ';' -> text.append(escaped)
                            else -> text.append('\\').append(escaped)
                        }
                    }
                    character == delimiter -> {
                        val following = afterWhitespace(position)
                        if (following == source.length || source[following] == ';') {
                            position = following
                            return text.toString()
                        }
                        // Preserve legacy unescaped apostrophes within text,
                        // such as "Guns N' Roses". They are not field boundaries.
                        text.append(character)
                    }
                    else -> text.append(character)
                }
            }
            return null
        }

        private fun skipSeparators() {
            while (position < source.length &&
                (source[position] == ';' || source[position].isWhitespace())
            ) {
                position++
            }
        }

        private fun afterWhitespace(start: Int): Int {
            var next = start
            while (next < source.length && source[next].isWhitespace()) next++
            return next
        }

        /**
         * Recover only at an unquoted, unescaped delimiter. Quoted pseudo-fields
         * inside malformed or unknown values must not become real metadata.
         */
        private fun skipMalformedField() {
            var quote: Char? = null
            while (position < source.length) {
                val character = source[position++]
                when {
                    character == '\u0000' -> {
                        position = source.length
                        return
                    }
                    character == '\\' -> {
                        if (position < source.length) position++
                    }
                    quote != null -> {
                        if (character == quote) quote = null
                    }
                    character == '\'' || character == '"' -> quote = character
                    character == ';' -> return
                }
            }
        }
    }

    internal fun validArtworkUrl(value: String): String? {
        if (value.isEmpty() ||
            value.length > IMAGE_REFERENCE_BYTE_LIMIT ||
            value.toByteArray(Charsets.UTF_8).size > IMAGE_REFERENCE_BYTE_LIMIT ||
            value.any { it.isWhitespace() || it.isISOControl() }
        ) {
            return null
        }

        return try {
            // Metadata parsing validates syntax only. The download transport
            // separately enforces HTTPS and the resolved destination policy.
            SafeHttp.checkedUrl(value, allowHttp = true)
            value
        } catch (_: IOException) {
            null
        }
    }
}
