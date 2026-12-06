package com.impostorlabs.streamingradio.playback

import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

object ReleaseCatalog {
    const val MAX_ARTWORK_PROBES = 8

    sealed class Result {
        data class Found(
            val candidate: TrackArtworkResolver.RecordingMeta
        ) : Result()

        object NotFound : Result()
    }

    private data class Edition(
        val id: String?,
        val title: String?,
        val status: String?,
        val secondaryTypes: List<String>,
        val years: List<Int>
    )

    private data class Release(
        val edition: Edition,
        val group: Edition?
    )

    private data class DecodedRecording(
        val title: String,
        val artists: List<String>,
        val lengthMs: Long?,
        val years: List<Int>,
        val releases: List<Release>,
        val groups: List<Edition>
    )

    private data class EligibleRecording(
        val recording: DecodedRecording,
        val releases: List<Release>,
        val groups: List<Edition>,
        val earliestYear: Int?
    )

    private enum class CoverKind(val path: String) {
        RELEASE("release"),
        GROUP("release-group")
    }

    private data class ArtworkCandidate(
        val url: String,
        val album: String?
    )

    private enum class ProbeOutcome {
        SKIPPED,
        MISSING,
        VERIFIED,
        EXHAUSTED
    }

    private val concertDate = Regex(
        """^\s*\d{4}[-/.]\d{1,2}[-/.]\d{1,2}(?:\b|[ :])"""
    )
    private val leadingYear = Regex("""^(\d{4})(?:$|-)""")
    private val liveVenue = Regex(
        """\blive\s+(?:at|in|from)\b""",
        RegexOption.IGNORE_CASE
    )
    private val demotedSecondaryTypes = setOf(
        "compilation",
        "soundtrack",
        "remix",
        "dj-mix",
        "mixtape/street",
        "spokenword",
        "interview",
        "audiobook"
    )

    private class SearchResponse(body: String) {
        // A broken response is a lookup failure, not evidence that no image exists.
        private val rows = JSONObject(body).getJSONArray("recordings")

        val size: Int
            get() = rows.length()

        fun recordingAt(index: Int): DecodedRecording? =
            rows.optJSONObject(index)?.let { decodeRecording(it) }
    }

    private class ArtworkVerifier(
        private var remaining: Int,
        private val exclusions: Set<String>,
        private val probe: suspend (String) -> Boolean
    ) {
        private val attempted = HashSet<String>()

        suspend fun verify(candidate: ArtworkCandidate): ProbeOutcome {
            val address = candidate.url
            if (address in exclusions || !attempted.add(address)) {
                return ProbeOutcome.SKIPPED
            }
            if (remaining == 0) return ProbeOutcome.EXHAUSTED

            currentCoroutineContext().ensureActive()
            remaining--
            val accepted = probe(address)
            currentCoroutineContext().ensureActive()

            return if (accepted) ProbeOutcome.VERIFIED else ProbeOutcome.MISSING
        }
    }

    suspend fun select(
        body: String,
        performer: String,
        title: String,
        excludedUrls: Set<String> = emptySet(),
        probeBudget: Int = MAX_ARTWORK_PROBES,
        fuzzy: Boolean = false,
        probeArtwork: suspend (String) -> Boolean
    ): Result {
        val allowance = probeBudget.coerceIn(0, MAX_ARTWORK_PROBES)
        if (allowance == 0) return Result.NotFound

        val response = SearchResponse(body)
        val acceptsLive = CatalogSearchTerms.isLiveRecording(title) ||
            liveVenue.containsMatchIn(title)
        val verifier = ArtworkVerifier(allowance, excludedUrls, probeArtwork)

        val eligibleRecordings = buildList {
            for (index in 0 until response.size) {
                currentCoroutineContext().ensureActive()
                val decoded = response.recordingAt(index) ?: continue
                val eligible = eligibleRecording(decoded, performer, title, acceptsLive, fuzzy)
                    ?: continue
                add(eligible)
            }
        }

        // Probe studio albums/singles/EPs across all matching recordings before
        // falling back to Various Artists compilations, soundtracks, or remixes.
        val secondaryPass = mutableListOf<Pair<EligibleRecording, ArtworkCandidate>>()
        for (eligible in eligibleRecordings) {
            val (primary, secondary) = partitionedCandidates(eligible)
            for (candidate in primary) {
                when (verifier.verify(candidate)) {
                    ProbeOutcome.VERIFIED -> return Result.Found(
                        recordingMetadata(eligible, candidate)
                    )
                    ProbeOutcome.EXHAUSTED -> return Result.NotFound
                    ProbeOutcome.SKIPPED, ProbeOutcome.MISSING -> Unit
                }
            }
            for (candidate in secondary) {
                secondaryPass.add(eligible to candidate)
            }
        }

        for ((eligible, candidate) in secondaryPass) {
            when (verifier.verify(candidate)) {
                ProbeOutcome.VERIFIED -> return Result.Found(
                    recordingMetadata(eligible, candidate)
                )
                ProbeOutcome.EXHAUSTED -> return Result.NotFound
                ProbeOutcome.SKIPPED, ProbeOutcome.MISSING -> Unit
            }
        }

        return Result.NotFound
    }

    private fun decodeRecording(value: JSONObject): DecodedRecording? {
        val title = value.stringField("title") ?: return null
        val artists = decodeCredits(value.optJSONArray("artist-credit")) ?: return null

        return DecodedRecording(
            title = title,
            artists = artists,
            lengthMs = value.optLong("length", -1L).takeIf { it > 0L },
            years = decodeYears(value),
            releases = jsonObjects(value.optJSONArray("releases")).map { release ->
                Release(
                    edition = decodeEdition(release),
                    group = release.optJSONObject("release-group")?.let(::decodeEdition)
                )
            },
            groups = jsonObjects(value.optJSONArray("release-groups"))
                .map(::decodeEdition)
        )
    }

    private fun decodeEdition(value: JSONObject): Edition {
        val types = value.optJSONArray("secondary-types")
        return Edition(
            id = value.stringField("id"),
            title = value.stringField("title"),
            status = value.stringField("status"),
            secondaryTypes = if (types == null) {
                emptyList()
            } else {
                List(types.length()) { types.optString(it) }
            },
            years = decodeYears(value)
        )
    }

    private fun decodeCredits(credits: JSONArray?): List<String>? {
        if (credits == null || credits.length() == 0) return null

        val result = ArrayList<String>(credits.length())
        for (index in 0 until credits.length()) {
            val entry = credits.optJSONObject(index) ?: return null
            val name = entry.stringField("name")
                ?: entry.optJSONObject("artist")?.stringField("name")
                ?: return null
            result.add(name)
        }
        return result
    }

    private fun eligibleRecording(
        recording: DecodedRecording,
        performer: String,
        title: String,
        acceptsLive: Boolean,
        fuzzy: Boolean = false
    ): EligibleRecording? {
        val titleMatches = if (fuzzy) {
            CatalogSearchTerms.fuzzyRecordingTitleMatch(title, recording.title)
        } else {
            CatalogSearchTerms.sameRecordingTitle(title, recording.title)
        }
        if (!titleMatches) return null
        val artistMatches = if (fuzzy) {
            CatalogSearchTerms.fuzzyArtistMatch(performer, recording.artists)
        } else {
            CatalogSearchTerms.sameArtistCredits(performer, recording.artists)
        }
        if (!artistMatches) return null

        val releases = recording.releases.filter { release ->
            suitableEdition(release.edition, acceptsLive) &&
                (release.group?.let { suitableEdition(it, acceptsLive) } != false)
        }
        val groups = recording.groups.filter { suitableEdition(it, acceptsLive) }
        val years = buildList {
            addAll(recording.years)
            releases.forEach { release ->
                addAll(release.edition.years)
                release.group?.let { addAll(it.years) }
            }
            groups.forEach { addAll(it.years) }
        }

        return EligibleRecording(recording, releases, groups, years.minOrNull())
    }

    private fun suitableEdition(edition: Edition, acceptsLive: Boolean): Boolean {
        if (edition.status.equals("bootleg", ignoreCase = true)) return false
        if (acceptsLive) return true

        val title = edition.title.orEmpty()
        val liveTitle = title.equals("live", ignoreCase = true) ||
            concertDate.containsMatchIn(title) ||
            CatalogSearchTerms.isLiveRecording(title)
        val liveType = edition.secondaryTypes.any { it.equals("live", ignoreCase = true) }
        return !liveTitle && !liveType
    }

    private fun isDemotedEdition(edition: Edition): Boolean =
        edition.secondaryTypes.any { it.trim().lowercase(Locale.ROOT) in demotedSecondaryTypes }

    private fun partitionedCandidates(
        recording: EligibleRecording
    ): Pair<List<ArtworkCandidate>, List<ArtworkCandidate>> {
        val primary = mutableListOf<ArtworkCandidate>()
        val secondary = mutableListOf<ArtworkCandidate>()
        fun appendTo(target: MutableList<ArtworkCandidate>, kind: CoverKind, id: String?, album: String?) {
            if (id != null) target.add(ArtworkCandidate(imageAddress(kind, id), album))
        }

        // Preserve search order within each tier, with each release followed by its group.
        recording.releases.forEach { release ->
            val edition = release.edition
            val group = release.group
            val demoted = isDemotedEdition(edition) || (group != null && isDemotedEdition(group))
            val target = if (demoted) secondary else primary
            val album = edition.title ?: group?.title
            appendTo(target, CoverKind.RELEASE, edition.id, album)
            appendTo(target, CoverKind.GROUP, group?.id, group?.title ?: album)
        }
        recording.groups.forEach { group ->
            val target = if (isDemotedEdition(group)) secondary else primary
            appendTo(target, CoverKind.GROUP, group.id, group.title)
        }
        return primary to secondary
    }

    private fun recordingMetadata(
        eligible: EligibleRecording,
        artwork: ArtworkCandidate
    ): TrackArtworkResolver.RecordingMeta {
        val recording = eligible.recording
        return TrackArtworkResolver.RecordingMeta(
            coverUrl = artwork.url,
            recordingTitle = recording.title,
            artistCredit = recording.artists.joinToString(" & ", transform = ::displayCredit),
            releaseTitle = artwork.album,
            releaseYear = eligible.earliestYear,
            lengthMs = recording.lengthMs
        )
    }

    private fun displayCredit(name: String): String {
        val comma = name.indexOf(',')
        if (comma < 0 || comma != name.lastIndexOf(',') || '&' in name) return name

        val family = name.substring(0, comma).trim()
        val given = name.substring(comma + 1).trim()
        return if (family.isNotEmpty() && given.isNotEmpty()) "$given $family" else name
    }

    private fun decodeYears(value: JSONObject): List<Int> = buildList {
        decodeYear(value.stringField("date"))?.let { add(it) }
        decodeYear(value.stringField("first-release-date"))?.let { add(it) }
        jsonObjects(value.optJSONArray("release-events")).forEach { event ->
            decodeYear(event.stringField("date"))?.let { add(it) }
        }
    }

    private fun decodeYear(value: String?): Int? {
        if (value == null) return null
        val digits = leadingYear.find(value)?.groupValues?.get(1) ?: return null
        return digits.toIntOrNull()?.takeIf { it in 1900..2100 }
    }

    private fun imageAddress(kind: CoverKind, id: String): String {
        val segment = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
        // Request the archive's front-1200 rendition (falls back to original if smaller).
        // A URL alone never verifies an image; the caller's probe must accept this exact address.
        return "https://coverartarchive.org/${kind.path}/$segment/front-1200"
    }

    private fun jsonObjects(array: JSONArray?): List<JSONObject> =
        if (array == null) {
            emptyList()
        } else {
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        }

    private fun JSONObject.stringField(key: String): String? =
        (opt(key) as? String)?.trim()?.takeUnless { it.isEmpty() }
}
