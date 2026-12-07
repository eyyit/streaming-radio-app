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

    /** Relaxed Lucene queries used only as a second pass when exact MusicBrainz search finds no artwork. */
    fun musicBrainzFuzzyQueries(artist: String, title: String): List<String> {
        val cleanedTitle = TitleQualifiers.stripDashNeutralSuffix(TitleQualifiers.recordingName(title))
        val leadArtist = PerformerCredits.firstSegment(artist)
        val strippedArtist = stripLeadingThe(leadArtist)
        val titleWords = CanonicalText.words(cleanedTitle)
        val artistWords = CanonicalText.words(strippedArtist)
        if (titleWords.isBlank() || artistWords.isBlank()) return emptyList()
        val exactSet = musicBrainzQueries(artist, title).toSet()
        val candidates = buildList {
            if (cleanedTitle != title.trim() || strippedArtist != artist.trim()) {
                add(SearchQuery.recording(listOf(strippedArtist), cleanedTitle))
            }
            add("artist:(${SearchQuery.escapeTokens(artistWords)}) AND recording:(${SearchQuery.escapeTokens(titleWords)})")
        }
        return candidates.distinct().filterNot { it in exactSet }
    }

    fun sameRecordingTitle(requested: String, candidate: String): Boolean =
        Comparison.sameName(
            TitleQualifiers.recordingName(requested),
            TitleQualifiers.recordingName(candidate)
        )

    /** Guarded fuzzy title match for second-pass fallback: strips neutral dash suffixes, tolerates minor typos/truncation, and still rejects version mismatches. */
    fun fuzzyRecordingTitleMatch(requested: String, candidate: String): Boolean {
        if (sameRecordingTitle(requested, candidate)) return true
        val reqClean = TitleQualifiers.stripDashNeutralSuffix(TitleQualifiers.recordingName(requested))
        val candClean = TitleQualifiers.stripDashNeutralSuffix(TitleQualifiers.recordingName(candidate))
        if (TitleQualifiers.hasVersionQualifier(candClean) && !TitleQualifiers.hasVersionQualifier(reqClean)) {
            return false
        }
        val reqKey = CanonicalText.key(reqClean)
        val candKey = CanonicalText.key(candClean)
        if (reqKey.isEmpty() || candKey.isEmpty()) return false
        if (reqKey == candKey) return true
        val shorter = minOf(reqKey.length, candKey.length)
        if (shorter >= 10 && (reqKey.startsWith(candKey) || candKey.startsWith(reqKey))) {
            return true
        }
        if (shorter >= 5 && Comparison.similarity(reqKey, candKey) >= 0.84) {
            return true
        }
        return false
    }

    internal fun fuzzyArtistMatch(requested: String, candidates: List<String>): Boolean {
        if (sameArtistCredits(requested, candidates)) return true
        if (requested.isBlank() || candidates.isEmpty() || candidates.any(String::isBlank)) {
            return false
        }
        val reqFull = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(requested)))
        val candJoined = candidates.joinToString(" & ")
        val candFull = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(candJoined)))
        if (reqFull.isNotEmpty() && candFull.isNotEmpty()) {
            if (reqFull == candFull) return true
            if (minOf(reqFull.length, candFull.length) >= 5 && Comparison.similarity(reqFull, candFull) >= 0.85) {
                return true
            }
        }
        val reqLead = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(PerformerCredits.leadName(requested))))
        val candLead = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(PerformerCredits.leadName(candidates.first()))))
        if (reqLead.isNotEmpty() && candLead.isNotEmpty()) {
            if (reqLead == candLead) return true
            if (minOf(reqLead.length, candLead.length) >= 5 && Comparison.similarity(reqLead, candLead) >= 0.85) {
                return true
            }
        }
        // Handle comma/slash-separated multi-artist credits (common on hip-hop/rap radio, e.g. "Future, Metro Boomin, Kendrick Lamar").
        val reqFirst = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(PerformerCredits.firstSegment(requested))))
        val candFirst = CanonicalText.key(normalizeArtistConjunctions(stripLeadingThe(PerformerCredits.firstSegment(candidates.first()))))
        if (reqFirst.isEmpty() || candFirst.isEmpty()) return false
        if (reqFirst == candFirst) return true
        return minOf(reqFirst.length, candFirst.length) >= 5 && Comparison.similarity(reqFirst, candFirst) >= 0.85
    }

    internal fun cleanSearchQueryText(artist: String, title: String): Pair<String, String> {
        val cleanedArtist = stripLeadingThe(PerformerCredits.firstSegment(artist))
        val cleanedTitle = TitleQualifiers.stripDashNeutralSuffix(TitleQualifiers.recordingName(title))
        return cleanedArtist to cleanedTitle
    }

    private fun stripLeadingThe(value: String): String =
        value.trim().replaceFirst(Regex("""^the\s+""", RegexOption.IGNORE_CASE), "").trim()

    private fun normalizeArtistConjunctions(value: String): String =
        value.replace(Regex("""\s+(?:&|\+|and)\s+""", RegexOption.IGNORE_CASE), " and ")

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
        private val dashNeutralSuffix = Regex(
            """\s+[-–—]\s+(?:(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?|radio\s+edit|radio\s+mix|radio|single\s+version|album\s+version|original\s+mix|clean(?:\s+version)?|dirty(?:\s+version)?|censored|uncensored|explicit(?:\s+version)?|main(?:\s+version)?|edit)\s*$""",
            RegexOption.IGNORE_CASE
        )

        fun stripDashNeutralSuffix(title: String): String {
            var current = CanonicalText.spacing(title)
            var previous: String
            do {
                previous = current
                current = dashNeutralSuffix.replace(previous, "").trim()
            } while (current != previous)
            return current
        }

        fun hasVersionQualifier(title: String): Boolean {
            val words = CanonicalText.words(title)
            if (versionTerms.containsMatchIn(words)) return true
            return mixTerm.containsMatchIn(words) && !neutralMix.containsMatchIn(words)
        }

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

        private val multiArtistDelimiter = Regex(
            """(?:\s+(?:featuring|feat\.?|ft\.?|f/|w/|with|&|x|\+|vs\.?)\s+|,\s*|\s*/\s*)""",
            RegexOption.IGNORE_CASE
        )

        fun firstSegment(credit: String): String =
            multiArtistDelimiter.split(CanonicalText.spacing(credit))
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?: CanonicalText.spacing(credit)

        fun leadName(credit: String): String {
            val parsed = parse(credit)
            return parsed.firstOrNull()?.takeIf(String::isNotBlank) ?: CanonicalText.spacing(credit)
        }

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

        fun similarity(a: String, b: String): Double {
            if (a == b) return 1.0
            val maxLen = maxOf(a.length, b.length)
            if (maxLen == 0) return 1.0
            val dist = levenshtein(a, b)
            return 1.0 - (dist.toDouble() / maxLen.toDouble())
        }

        private fun levenshtein(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                val ca = a[i - 1]
                for (j in 1..b.length) {
                    val cost = if (ca == b[j - 1]) 0 else 1
                    curr[j] = minOf(
                        prev[j] + 1,
                        curr[j - 1] + 1,
                        prev[j - 1] + cost
                    )
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }
    }

    private object SearchQuery {
        private val luceneSpecial = Regex("""([+\-&|!(){}\[\]^"~*?:\\/])""")

        fun escapeTokens(words: String): String =
            luceneSpecial.replace(words.trim(), """\$1""")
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
