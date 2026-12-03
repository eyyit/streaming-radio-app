package com.impostorlabs.streamingradio.playback

import java.text.Normalizer
import java.util.Locale

/** Builds catalog queries and compares recording titles and performer credits. */
object CatalogSearchTerms {
    fun musicBrainzQueries(artist: String, title: String): List<String> {
        val suppliedArtist = artist.trim()
        val suppliedTitle = title.trim()
        val exactQuery = SearchQuery.recording(listOf(suppliedArtist), suppliedTitle)
        val parsedCredits = PerformerCredits.parse(suppliedArtist)
        if (parsedCredits.isEmpty()) return listOf(exactQuery)

        val cleanedTitle = TitleQualifiers.recordingName(suppliedTitle)
        val expandedQuery = SearchQuery.recording(parsedCredits, cleanedTitle)
        val allJointCredits = PerformerCredits.parseExpanded(suppliedArtist)
        val jointExpandedQuery = SearchQuery.recording(allJointCredits, cleanedTitle)
        return listOf(exactQuery, expandedQuery, jointExpandedQuery).distinct()
    }

    fun sameRecordingTitle(requested: String, candidate: String): Boolean =
        Comparison.sameName(
            TitleQualifiers.recordingName(requested),
            TitleQualifiers.recordingName(candidate)
        )

    internal fun sameArtistCredits(requested: String, candidates: List<String>): Boolean {
        if (requested.isBlank() || candidates.isEmpty() || candidates.any(String::isBlank)) {
            return false
        }
        if (Comparison.sameCredits(
                PerformerCredits.parse(requested),
                candidates.flatMap(PerformerCredits::parse)
            )
        ) {
            return true
        }
        return Comparison.sameCredits(
            PerformerCredits.parseExpanded(requested),
            candidates.flatMap(PerformerCredits::parseExpanded)
        )
    }

    internal fun sameArtist(requested: String, candidate: String): Boolean =
        sameArtistCredits(requested, listOf(candidate))

    internal fun normalizedWords(value: String): String = CanonicalText.words(value)

    internal fun identity(value: String): String = CanonicalText.key(value)

    internal fun isLiveRecording(title: String): Boolean = TitleQualifiers.hasLiveMarker(title)

    private object TitleQualifiers {
        private val bracketGroups = Regex("""\([^()]*\)|\[[^\[\]]*\]""")
        private val versionTerms = Regex(
            """\b(?:live|acoustic|remix|remixed|karaoke|instrumental|demo|unplugged|""" +
                """sped\s+up|slowed|nightcore)\b""",
            RegexOption.IGNORE_CASE
        )
        private val mixTerm = Regex("""\bmix\b""", RegexOption.IGNORE_CASE)
        private val neutralMix = Regex(
            """^(?:radio|original|album)\s+mix$""",
            RegexOption.IGNORE_CASE
        )
        private val punctuationGap = Regex("""\s+([:;,])""")
        private val liveWord = Regex("""\blive\b""")
        private val liveEnding = Regex(
            """(?:\s[-–—:]\s*|\s)live(?:\s+(?:at|in|from)\b.*)?$""",
            RegexOption.IGNORE_CASE
        )

        fun recordingName(title: String): String {
            var remaining = CanonicalText.spacing(title)
            var previous: String
            do {
                previous = remaining
                remaining = bracketGroups.replace(previous, ::retainVersionGroup)
            } while (remaining != previous)

            return punctuationGap.replace(CanonicalText.spacing(remaining), "$1")
        }

        fun hasLiveMarker(title: String): Boolean {
            val groupedLive = bracketGroups.findAll(title).any {
                liveWord.containsMatchIn(CanonicalText.words(it.value))
            }
            return groupedLive || liveEnding.containsMatchIn(title.trim())
        }

        private fun retainVersionGroup(match: MatchResult): String {
            val qualifier = match.value.drop(1).dropLast(1).trim()
            return if (describesVersion(qualifier)) match.value else " "
        }

        private fun describesVersion(qualifier: String): Boolean {
            val words = CanonicalText.words(qualifier)
            if (versionTerms.containsMatchIn(words)) return true
            return mixTerm.containsMatchIn(words) && !neutralMix.matches(words)
        }
    }

    private object PerformerCredits {
        private val guestMarker = Regex(
            """\s+(?:featuring|feat\.?|ft\.?|f/|with)\s+""",
            RegexOption.IGNORE_CASE
        )
        private val jointMarker = Regex("""\s+(?:&|x)\s+""", RegexOption.IGNORE_CASE)

        fun parse(credit: String): List<String> {
            val sections = guestMarker.split(CanonicalText.spacing(credit))
            val names = if (sections.size == 1) {
                jointNames(credit)
            } else {
                buildList {
                    // The leading credit remains a band name when guests follow it.
                    sections.first().takeIf(String::isNotBlank)?.let { add(it) }
                    sections.drop(1).forEach { addAll(jointNames(it)) }
                }
            }
            return names.map(::naturalName)
        }

        /** Splits joint collaborators in both lead and guest sections (e.g. "A & B feat. C & D"). */
        fun parseExpanded(credit: String): List<String> {
            val sections = guestMarker.split(CanonicalText.spacing(credit))
            val names = buildList {
                sections.forEach { addAll(jointNames(it)) }
            }
            return names.map(::naturalName)
        }

        private fun jointNames(credit: String): List<String> {
            val formatted = CanonicalText.spacing(credit)
            return when {
                formatted.isEmpty() -> emptyList()
                ',' in formatted -> listOf(formatted)
                else -> jointMarker.split(formatted)
                    .map(CanonicalText::spacing)
                    .filter(String::isNotEmpty)
            }
        }

        private fun naturalName(credit: String): String {
            val formatted = CanonicalText.spacing(credit)
            val comma = formatted.indexOf(',')
            if (comma < 0 || comma != formatted.lastIndexOf(',') || '&' in formatted) {
                return formatted
            }

            val family = CanonicalText.spacing(formatted.substring(0, comma))
            val given = CanonicalText.spacing(formatted.substring(comma + 1))
            if (family.isEmpty() || given.isEmpty()) return formatted
            return "$given $family"
        }
    }

    private object CanonicalText {
        private val spacingCharacters = Regex("""[\s\p{Z}]+""")
        private val combiningMarks = Regex("""\p{M}+""")
        private val nonWordCharacters = Regex("""[^\p{L}\p{N}]+""")

        fun spacing(value: String): String =
            spacingCharacters.replace(value, " ").trim()

        fun words(value: String): String {
            val decomposed = Normalizer.normalize(value, Normalizer.Form.NFKD)
            val folded = combiningMarks.replace(decomposed, "").lowercase(Locale.ROOT)
            return nonWordCharacters.replace(folded, " ").trim()
        }

        fun key(value: String): String = words(value).replace(" ", "")
    }

    private object Comparison {
        fun sameName(requested: String, candidate: String): Boolean {
            val requestedKey = CanonicalText.key(requested)
            return requestedKey.isNotEmpty() && requestedKey == CanonicalText.key(candidate)
        }

        fun sameCredits(requested: List<String>, candidates: List<String>): Boolean {
            val requestedKeys = creditKeys(requested)
            val candidateKeys = creditKeys(candidates)
            return requestedKeys.isNotEmpty() &&
                requestedKeys.none(String::isEmpty) &&
                candidateKeys.none(String::isEmpty) &&
                requestedKeys == candidateKeys
        }

        // Sorting ignores credit order while retaining repeated performers.
        private fun creditKeys(credits: List<String>): List<String> =
            credits.map(CanonicalText::key).sorted()
    }

    private object SearchQuery {
        fun recording(artists: List<String>, title: String): String {
            val fields = artists.map { quotedField("artist", it) } +
                quotedField("recording", title)
            return fields.joinToString(" AND ")
        }

        private fun quotedField(field: String, value: String): String = buildString {
            append(field)
            append(":\"")
            for (character in value) {
                if (character == '\\' || character == '"') append('\\')
                append(character)
            }
            append('"')
        }
    }
}
