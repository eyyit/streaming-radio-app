package com.impostorlabs.streamingradio.playback

import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class TrackArtworkResolverTest {
    @Before
    fun setUp() {
        TrackArtworkResolver.clearCacheForTest()
    }

    @After
    fun tearDown() {
        TrackArtworkResolver.clearCacheForTest()
    }

    private fun info(
        artist: String? = "Silver Lantern",
        title: String? = "Coastal Glow",
        art: String? = "https://art.example/other.jpg"
    ) = TrackArtworkResolver.RecordingMeta(
        coverUrl = art,
        recordingTitle = title,
        artistCredit = artist,
        releaseTitle = "Harbor Lights",
        releaseYear = 1987,
        lengthMs = 225_000L
    )

    private fun releaseUrl(id: String) =
        "https://coverartarchive.org/release/$id/front-1200"

    private fun groupUrl(id: String) =
        "https://coverartarchive.org/release-group/$id/front-1200"

    private fun searchBody(releases: String): String =
        """{"recordings":[{
            "title":"Coastal Glow",
            "artist-credit":[{"name":"Silver Lantern"}],
            "releases":[$releases]
        }]}"""

    private fun cacheEntry(index: Int) = info(
        artist = "Vellum Kites",
        title = "Copper Orchard $index",
        art = "https://art.example/orchard-$index.jpg"
    )

    private fun seedEntry(index: Int, meta: TrackArtworkResolver.RecordingMeta?) {
        TrackArtworkResolver.seedCacheForTest(
            TrackArtworkResolver.cacheKey("Vellum Kites", "Copper Orchard $index"),
            meta
        )
    }

    private inline fun inLocale(locale: Locale, block: () -> Unit) {
        val original = Locale.getDefault()
        val originalDisplay = Locale.getDefault(Locale.Category.DISPLAY)
        val originalFormat = Locale.getDefault(Locale.Category.FORMAT)
        try {
            Locale.setDefault(locale)
            block()
        } finally {
            Locale.setDefault(original)
            Locale.setDefault(Locale.Category.DISPLAY, originalDisplay)
            Locale.setDefault(Locale.Category.FORMAT, originalFormat)
        }
    }

    private fun cachedValues(): List<TrackArtworkResolver.RecordingMeta?> {
        // Inspect eviction without looking up an absent key and starting HTTP work.
        // Find storage by type so private field names remain free to change.
        val resolverType = TrackArtworkResolver::class.java
        val directMap = resolverType.declaredFields.singleOrNull {
            Map::class.java.isAssignableFrom(it.type)
        }
        val entries = if (directMap != null) {
            directMap.isAccessible = true
            directMap.get(TrackArtworkResolver) as Map<*, *>
        } else {
            val holderField = resolverType.declaredFields.single { field ->
                field.type.enclosingClass == resolverType &&
                    field.type.declaredFields.any {
                        Map::class.java.isAssignableFrom(it.type)
                    }
            }
            holderField.isAccessible = true
            val holder = holderField.get(TrackArtworkResolver)
            val mapField = holderField.type.declaredFields.single {
                Map::class.java.isAssignableFrom(it.type)
            }
            mapField.isAccessible = true
            mapField.get(holder) as Map<*, *>
        }
        return entries.values.map { it as TrackArtworkResolver.RecordingMeta? }
    }

    @Test
    fun matchingAlternativeReturnsEqualMetadataWithNormalizedOuterWhitespace() {
        val candidate = info(
            artist = " Silver Lantern ",
            title = " Coastal Glow ",
            art = " https://art.example/other.jpg "
        )
        val result = TrackArtworkResolver.matchingAlternative(
            "Silver Lantern",
            "Coastal Glow",
            candidate,
            setOf("https://art.example/current.jpg")
        )

        assertEquals(info(), result)
        assertEquals(" Silver Lantern ", candidate.artistCredit)
        assertEquals(" Coastal Glow ", candidate.recordingTitle)
    }

    @Test
    fun mismatchedOrMissingRecordingFieldsAreRejected() {
        listOf(
            info(artist = "Another Artist"),
            info(title = "Another Song"),
            info(artist = null),
            info(artist = " "),
            info(title = null),
            info(title = "\t")
        ).forEach { candidate ->
            assertNull(
                candidate.toString(),
                TrackArtworkResolver.matchingAlternative(
                    "Silver Lantern", "Coastal Glow", candidate, emptySet()
                )
            )
        }
    }

    @Test
    fun excludedMissingOrUnsafeArtworkUrlsAreRejected() {
        listOf<String?>(
            null,
            "",
            " ",
            "http://art.example/cover.jpg",
            "file:///cover.jpg",
            "https:///cover.jpg",
            "https://user:pass@art.example/cover.jpg",
            "https://art.example/cover.jpg#fragment",
            "https://art.example:0/cover.jpg",
            "https://art.example:65536/cover.jpg",
            "https://art.example/bad path.jpg"
        ).forEach { url ->
            assertNull(
                url.orEmpty(),
                TrackArtworkResolver.matchingAlternative(
                    "Silver Lantern", "Coastal Glow", info(art = url), emptySet()
                )
            )
        }

        assertNull(
            TrackArtworkResolver.matchingAlternative(
                "Silver Lantern",
                "Coastal Glow",
                info(art = " https://art.example/other.jpg "),
                setOf("https://art.example/other.jpg")
            )
        )
    }

    @Test
    fun harmlessMixQualifierMatchesButDifferentVersionsAndSwappedFieldsDoNot() {
        val candidate = info(title = "Coastal Glow (Radio Mix)")
        assertEquals(
            candidate,
            TrackArtworkResolver.matchingAlternative(
                "Silver Lantern", "Coastal Glow", candidate, emptySet()
            )
        )

        listOf("(Live)", "(Acoustic)", "(Remix)", "(Instrumental)").forEach { version ->
            assertNull(
                TrackArtworkResolver.matchingAlternative(
                    "Silver Lantern",
                    "Coastal Glow",
                    info(title = "Coastal Glow $version"),
                    emptySet()
                )
            )
        }
        assertNull(
            TrackArtworkResolver.matchingAlternative(
                "Coastal Glow", "Silver Lantern", info(), emptySet()
            )
        )
    }

    @Test
    fun featuredArtistMatchingRequiresAllCredits() {
        val candidate = info(
            artist = "Mica Vale & Tern Mosaic & Opal Circuit",
            title = "Lanterns Past Noon"
        )

        assertEquals(
            candidate,
            TrackArtworkResolver.matchingAlternative(
                "Mica Vale f/ Tern Mosaic & Opal Circuit",
                "Lanterns Past Noon",
                candidate,
                emptySet()
            )
        )
        assertNull(
            TrackArtworkResolver.matchingAlternative(
                "Mica Vale f/ Tern Mosaic & Opal Circuit",
                "Lanterns Past Noon",
                candidate.copy(artistCredit = "Mica Vale & Tern Mosaic & Reed Prism"),
                emptySet()
            )
        )
    }

    @Test
    fun composerNamesAndOptionalTranslationsNormalizeConservatively() {
        val candidate = info(
            artist = "Mira Quill",
            title = "The Clockwork Estuary Overture"
        )
        val requestedTitle = "The Clockwork Estuary (L Estuaire Mecanique): Overture"

        assertEquals(
            candidate,
            TrackArtworkResolver.matchingAlternative(
                "Quill, Mira", requestedTitle, candidate, emptySet()
            )
        )
        assertNull(
            TrackArtworkResolver.matchingAlternative(
                "Quill, Mira",
                requestedTitle,
                candidate.copy(recordingTitle = "The Clockwork Estuary (Live): Overture"),
                emptySet()
            )
        )
    }

    @Test
    fun cacheKeyTrimsAndLowercasesIndependentlyOfDefaultLocale() {
        for (tag in listOf("en-US", "tr-TR", "az-AZ", "lt-LT")) {
            inLocale(Locale.forLanguageTag(tag)) {
                assertEquals(
                    tag,
                    "indigo|night",
                    TrackArtworkResolver.cacheKey(" \tINDIGO \n", " NIGHT\r ")
                )
                assertEquals(
                    tag,
                    "i\u0307ndigo|i\u0301",
                    TrackArtworkResolver.cacheKey("\u0130NDIGO", "I\u0301")
                )
            }
        }
    }

    @Test
    fun cachedRecordingSurvivesADefaultLocaleChange() = runBlocking {
        val candidate = info(artist = "Indigo Kites", title = "Ivory Night")
        inLocale(Locale.US) {
            TrackArtworkResolver.seedCacheForTest(
                TrackArtworkResolver.cacheKey("INDIGO KITES", "IVORY NIGHT"),
                candidate
            )
        }

        for (tag in listOf("tr-TR", "az-AZ", "lt-LT")) {
            inLocale(Locale.forLanguageTag(tag)) {
                assertEquals(
                    TrackArtworkResolver.ArtworkLookupOutcome.Found(candidate),
                    TrackArtworkResolver.lookupRecording(" INDIGO KITES ", " IVORY NIGHT ")
                )
                assertEquals(
                    TrackArtworkResolver.ArtworkLookupOutcome.Found(candidate),
                    TrackArtworkResolver.lookupRecording("indigo kites", "ivory night")
                )
            }
        }

        assertEquals(1, cachedValues().size)
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun cacheKeysKeepLiteralSeparatorsAndEscapeSequencesDistinct() = runBlocking {
        val identities = listOf(
            "Mica|Vale" to "Copper%Orchard",
            "Mica" to "Vale|Copper%Orchard",
            "Mica%7CVale" to "Copper%Orchard",
            "Mica|Vale" to "Copper%25Orchard"
        )
        val keys = identities.map { (artist, title) ->
            TrackArtworkResolver.cacheKey(artist, title)
        }
        assertEquals(identities.size, keys.toSet().size)
        assertEquals("mica%7Cvale|copper%25orchard", keys.first())

        val candidates = identities.mapIndexed { index, (artist, title) ->
            info(artist, title, "https://art.example/escaped-$index.jpg")
        }
        keys.forEachIndexed { index, key ->
            TrackArtworkResolver.seedCacheForTest(key, candidates[index])
        }
        identities.forEachIndexed { index, (artist, title) ->
            assertEquals(
                TrackArtworkResolver.ArtworkLookupOutcome.Found(candidates[index]),
                TrackArtworkResolver.lookupRecording(artist, title)
            )
        }

        assertEquals(identities.size, cachedValues().size)
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun cacheEvictsTheOldestEntryAtCapacityIncludingCachedMisses() {
        for (oldest in listOf(cacheEntry(0), null)) {
            TrackArtworkResolver.clearCacheForTest()
            seedEntry(0, oldest)
            for (index in 1 until 256) {
                seedEntry(index, cacheEntry(index))
            }

            val full = cachedValues()
            assertEquals(256, full.size)
            assertTrue(oldest in full)
            assertEquals(
                (listOf(oldest) + (1 until 256).map(::cacheEntry)).toSet(),
                full.toSet()
            )

            for (index in 256..260) {
                seedEntry(index, cacheEntry(index))
                val retained = cachedValues()
                assertEquals(256, retained.size)
                assertEquals(
                    ((index - 255)..index).map(::cacheEntry).toSet(),
                    retained.toSet()
                )
                assertFalse(oldest in retained)
            }
            assertEquals(0, TrackArtworkResolver.lookupCalls.get())
        }
    }

    @Test
    fun cacheHitsRefreshRecencyForBothRecordingsAndMisses() = runBlocking {
        for (oldest in listOf(cacheEntry(0), null)) {
            TrackArtworkResolver.clearCacheForTest()
            seedEntry(0, oldest)
            for (index in 1 until 256) {
                seedEntry(index, cacheEntry(index))
            }

            val expected = if (oldest == null) {
                TrackArtworkResolver.ArtworkLookupOutcome.NotFound
            } else {
                TrackArtworkResolver.ArtworkLookupOutcome.Found(oldest)
            }
            assertEquals(
                expected,
                TrackArtworkResolver.lookupRecording("Vellum Kites", "Copper Orchard 0")
            )
            seedEntry(256, cacheEntry(256))

            val retained = cachedValues()
            assertEquals(256, retained.size)
            assertEquals(
                (listOf(oldest) + (2..256).map(::cacheEntry)).toSet(),
                retained.toSet()
            )
            assertFalse(cacheEntry(1) in retained)
            assertEquals(0, TrackArtworkResolver.lookupCalls.get())
        }
    }

    @Test
    fun replacingACacheEntryRefreshesRecencyWithoutConsumingAnotherSlot() = runBlocking {
        repeat(256) { index -> seedEntry(index, cacheEntry(index)) }
        val replacement = cacheEntry(0).copy(
            coverUrl = "https://art.example/revised-orchard.jpg"
        )
        seedEntry(0, replacement)

        assertEquals(256, cachedValues().size)
        assertFalse(cacheEntry(0) in cachedValues())
        seedEntry(256, cacheEntry(256))

        val retained = cachedValues()
        assertEquals(256, retained.size)
        assertEquals(
            (listOf(replacement) + (2..256).map(::cacheEntry)).toSet(),
            retained.toSet()
        )
        assertEquals(
            TrackArtworkResolver.ArtworkLookupOutcome.Found(replacement),
            TrackArtworkResolver.lookupRecording("Vellum Kites", "Copper Orchard 0")
        )
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun clearingCacheRemovesRecordingsAndMissesAndAllowsFreshSeeding() = runBlocking {
        seedEntry(0, cacheEntry(0))
        seedEntry(1, null)
        assertEquals(2, cachedValues().size)

        TrackArtworkResolver.clearCacheForTest()
        assertTrue(cachedValues().isEmpty())
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())

        seedEntry(0, cacheEntry(0))
        assertEquals(
            TrackArtworkResolver.ArtworkLookupOutcome.Found(cacheEntry(0)),
            TrackArtworkResolver.lookupRecording("Vellum Kites", "Copper Orchard 0")
        )
        assertEquals(listOf(cacheEntry(0)), cachedValues())
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun blankLookupInputsReturnNotFoundWithoutNetworkQueries() = runBlocking {
        listOf("" to "Coastal Glow", "Silver Lantern" to " ", " " to "\t")
            .forEach { (artist, title) ->
                assertEquals(
                    TrackArtworkResolver.ArtworkLookupOutcome.NotFound,
                    TrackArtworkResolver.lookupRecording(artist, title)
                )
            }
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun seededRecordingIsReturnedRepeatedlyWithoutNetworkQueries() = runBlocking {
        val candidate = info(art = " https://art.example/other.jpg ")
        TrackArtworkResolver.seedCacheForTest(
            TrackArtworkResolver.cacheKey("Silver Lantern", "Coastal Glow"),
            candidate
        )

        repeat(2) {
            assertEquals(
                TrackArtworkResolver.ArtworkLookupOutcome.Found(info()),
                TrackArtworkResolver.lookupRecording(
                    " SILVER LANTERN ",
                    " COASTAL GLOW ",
                    excludedUrls = setOf("https://art.example/current.jpg")
                )
            )
        }
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun seededMissIsReturnedWithoutNetworkQueries() = runBlocking {
        TrackArtworkResolver.seedCacheForTest(
            TrackArtworkResolver.cacheKey("Silver Lantern", "Coastal Glow"),
            null
        )

        repeat(2) {
            assertEquals(
                TrackArtworkResolver.ArtworkLookupOutcome.NotFound,
                TrackArtworkResolver.lookupRecording("Silver Lantern", "Coastal Glow")
            )
        }
        assertEquals(0, TrackArtworkResolver.lookupCalls.get())
    }

    @Test
    fun missingFirstCoverAllowsTheNextReleaseToBeSelected() = runBlocking {
        val body = searchBody(
            """{"id":"first","title":"No Art"},
               {"id":"second","title":"Harbor Lights"}"""
        )
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { url ->
            checked += url
            url == releaseUrl("second")
        }

        assertEquals(listOf(releaseUrl("first"), releaseUrl("second")), checked)
        assertEquals(
            TrackArtworkResolver.RecordingMeta(
                coverUrl = releaseUrl("second"),
                recordingTitle = "Coastal Glow",
                artistCredit = "Silver Lantern",
                releaseTitle = "Harbor Lights"
            ),
            (result as ReleaseCatalog.Result.Found).candidate
        )
    }

    @Test
    fun releaseGroupCoverFollowsItsReleaseCover() = runBlocking {
        val body = searchBody(
            """{"id":"release-one","title":"Release Title",
                "release-group":{"id":"group-one","title":"Group Title"}}"""
        )
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { url ->
            checked += url
            url == groupUrl("group-one")
        }

        assertEquals(listOf(releaseUrl("release-one"), groupUrl("group-one")), checked)
        val candidate = (result as ReleaseCatalog.Result.Found).candidate
        assertEquals(groupUrl("group-one"), candidate.coverUrl)
        assertEquals("Group Title", candidate.releaseTitle)
    }

    @Test
    fun searchContinuesToLaterMatchingRecordingsWithinTheProbeBudget() = runBlocking {
        val body = """{"recordings":[
            {"title":"Coastal Glow","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"missing-one"},{"id":"missing-two"}]},
            {"title":"Coastal Glow","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"later"}]}
        ]}"""
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
            checked += it
            it == releaseUrl("later")
        }

        assertEquals(
            listOf(releaseUrl("missing-one"), releaseUrl("missing-two"), releaseUrl("later")),
            checked
        )
        assertEquals(releaseUrl("later"), (result as ReleaseCatalog.Result.Found).candidate.coverUrl)
    }

    @Test
    fun wrongTitleArtistAndLiveVersionAreSkippedBeforeProbing() = runBlocking {
        val body = """{"recordings":[
            {"title":"Another Song","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"wrong-title"}]},
            {"title":"Coastal Glow","artist-credit":[{"name":"Another Artist"}],
             "releases":[{"id":"wrong-artist"}]},
            {"title":"Coastal Glow (Live)","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"wrong-version"}]},
            {"title":"Coastal Glow","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"right"}]}
        ]}"""
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(
            body, "Silver Lantern", "Coastal Glow", probeBudget = 1
        ) {
            checked += it
            true
        }

        assertEquals(listOf(releaseUrl("right")), checked)
        assertEquals(releaseUrl("right"), (result as ReleaseCatalog.Result.Found).candidate.coverUrl)
    }

    @Test
    fun releaseAndGroupTargetsAreDeduplicatedAndExclusionsDoNotConsumeBudget() = runBlocking {
        val body = searchBody(
            """{"id":"a","release-group":{"id":"same"}},
               {"id":"b","release-group":{"id":"same"}},
               {"id":"c","release-group":{"id":"other"}}"""
        )
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(
            body = body,
            performer = "Silver Lantern",
            title = "Coastal Glow",
            excludedUrls = setOf(releaseUrl("a"), groupUrl("other")),
            probeBudget = 3
        ) {
            checked += it
            false
        }

        assertEquals(ReleaseCatalog.Result.NotFound, result)
        assertEquals(
            listOf(groupUrl("same"), releaseUrl("b"), releaseUrl("c")),
            checked
        )
        assertFalse(releaseUrl("a") in checked)
        assertFalse(groupUrl("other") in checked)
    }

    @Test
    fun explicitProbeBudgetIsClampedToTheGlobalMaximum() = runBlocking {
        val releases = (1..12).joinToString(",") { """{"id":"r$it"}""" }
        val body = searchBody(releases)
        val cases = listOf(
            Int.MIN_VALUE to 0,
            -1 to 0,
            0 to 0,
            1 to 1,
            3 to 3,
            7 to 7,
            8 to 8,
            9 to 8,
            99 to 8,
            Int.MAX_VALUE to 8
        )

        for ((budget, count) in cases) {
            val checked = mutableListOf<String>()
            val result = ReleaseCatalog.select(
                body = body,
                performer = "Silver Lantern",
                title = "Coastal Glow",
                probeBudget = budget
            ) {
                checked += it
                false
            }

            assertEquals("Budget $budget", ReleaseCatalog.Result.NotFound, result)
            assertEquals("Budget $budget", count, checked.size)
            assertEquals(
                "Budget $budget",
                (1..count).map { releaseUrl("r$it") },
                checked
            )
        }
        assertEquals(8, ReleaseCatalog.MAX_ARTWORK_PROBES)
    }

    @Test
    fun successOnTheLastAllowedProbeIsAcceptedButTheNextTargetIsNeverChecked() = runBlocking {
        val body = searchBody(
            (1..10).joinToString(",") { """{"id":"edge-$it"}""" }
        )

        for ((requested, allowed) in listOf(1 to 1, 3 to 3, 8 to 8, Int.MAX_VALUE to 8)) {
            for (availableAt in listOf(allowed, allowed + 1)) {
                val checked = mutableListOf<String>()
                val result = ReleaseCatalog.select(
                    body = body,
                    performer = "Silver Lantern",
                    title = "Coastal Glow",
                    probeBudget = requested
                ) { address ->
                    checked += address
                    address == releaseUrl("edge-$availableAt")
                }

                assertEquals(
                    (1..allowed).map { releaseUrl("edge-$it") },
                    checked
                )
                if (availableAt == allowed) {
                    assertEquals(
                        releaseUrl("edge-$allowed"),
                        (result as ReleaseCatalog.Result.Found).candidate.coverUrl
                    )
                } else {
                    assertEquals(ReleaseCatalog.Result.NotFound, result)
                }
            }
        }
    }

    @Test
    fun probeAllowanceIsSharedAcrossRecordingsReleasesAndGroups() = runBlocking {
        val recordings = (1..6).joinToString(",") {
            """{
                "title":"Coastal Glow",
                "artist-credit":[{"name":"Silver Lantern"}],
                "releases":[{"id":"r$it","release-group":{"id":"g$it"}}]
            }"""
        }
        val body = """{"recordings":[$recordings]}"""
        val orderedTargets = (1..6).flatMap {
            listOf(releaseUrl("r$it"), groupUrl("g$it"))
        }

        for ((budget, count) in listOf(1 to 1, 3 to 3, Int.MAX_VALUE to 8)) {
            val checked = mutableListOf<String>()
            val result = ReleaseCatalog.select(
                body, "Silver Lantern", "Coastal Glow", probeBudget = budget
            ) {
                checked += it
                false
            }

            assertEquals(ReleaseCatalog.Result.NotFound, result)
            assertEquals(orderedTargets.take(count), checked)
        }

        val defaultChecks = mutableListOf<String>()
        assertEquals(
            ReleaseCatalog.Result.NotFound,
            ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
                defaultChecks += it
                false
            }
        )
        assertEquals(orderedTargets.take(8), defaultChecks)
    }

    @Test
    fun repeatedTargetsAcrossRecordingsDoNotSpendAnotherProbe() = runBlocking {
        val body = """{"recordings":[
            {"title":"Coastal Glow","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[{"id":"excluded","release-group":{"id":"shared"}}]},
            {"title":"Coastal Glow","artist-credit":[{"name":"Silver Lantern"}],
             "releases":[
                {"id":"excluded","release-group":{"id":"shared"}},
                {"id":"selected"}
             ]}
        ]}"""
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(
            body = body,
            performer = "Silver Lantern",
            title = "Coastal Glow",
            excludedUrls = setOf(releaseUrl("excluded")),
            probeBudget = 2
        ) {
            checked += it
            it == releaseUrl("selected")
        }

        assertEquals(listOf(groupUrl("shared"), releaseUrl("selected")), checked)
        assertEquals(
            releaseUrl("selected"),
            (result as ReleaseCatalog.Result.Found).candidate.coverUrl
        )
    }

    @Test
    fun studioSearchSkipsBootlegsLiveAlbumsAndLiveReleaseGroups() = runBlocking {
        val body = searchBody(
            """{"id":"bootleg","status":"Bootleg"},
               {"id":"dated","title":"2009-10-24: Concert"},
               {"id":"live-album","title":"Live"},
               {"id":"live-group","release-group":{"id":"lg","secondary-types":["Live"]}},
               {"id":"studio","title":"Harbor Lights"}"""
        )
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
            checked += it
            true
        }

        assertEquals(listOf(releaseUrl("studio")), checked)
        assertEquals(releaseUrl("studio"), (result as ReleaseCatalog.Result.Found).candidate.coverUrl)
    }

    @Test
    fun requestedLiveRecordingAllowsLiveReleasesButStillRejectsBootlegs() = runBlocking {
        val body = """{"recordings":[{
            "title":"Coastal Glow (Live)",
            "artist-credit":[{"name":"Silver Lantern"}],
            "releases":[
                {"id":"bootleg","status":"Bootleg","title":"Live"},
                {"id":"official","title":"Live","secondary-types":["Live"]}
            ]
        }]}"""
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow (Live)") {
            checked += it
            true
        }

        assertEquals(listOf(releaseUrl("official")), checked)
        assertEquals(releaseUrl("official"), (result as ReleaseCatalog.Result.Found).candidate.coverUrl)
    }

    @Test
    fun selectedMetadataIncludesEarliestValidYearAndPositiveRecordingLength() = runBlocking {
        val body = """{"recordings":[{
            "title":"Coastal Glow",
            "length":225000,
            "first-release-date":"1988-01-01",
            "artist-credit":[{"artist":{"name":"Silver Lantern"}}],
            "releases":[
                {"id":"bootleg","status":"Bootleg","date":"1900"},
                {"id":"selected","title":"Harbor Lights","date":"1990-04",
                 "release-events":[{"date":"1989"},{"date":"1899"},{"date":"2101"}],
                 "release-group":{"id":"group","first-release-date":"1987-04-13"}}
            ]
        }]}"""
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { true }

        assertEquals(
            info(art = releaseUrl("selected")),
            (result as ReleaseCatalog.Result.Found).candidate
        )
    }

    @Test
    fun topLevelReleaseGroupsSupplyArtworkWithoutInventingDatesOrLength() = runBlocking {
        val body = """{"recordings":[{
            "title":"Coastal Glow",
            "length":0,
            "first-release-date":"unknown",
            "artist-credit":[{"name":"Silver Lantern"}],
            "release-groups":[{"id":"group","title":"Group Album","first-release-date":"1800"}]
        }]}"""
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { true }
        val candidate = (result as ReleaseCatalog.Result.Found).candidate

        assertEquals(groupUrl("group"), candidate.coverUrl)
        assertEquals("Group Album", candidate.releaseTitle)
        assertNull(candidate.releaseYear)
        assertNull(candidate.lengthMs)
    }

    @Test
    fun selectionRequiresEveryFeaturedArtistAndProducesReadableCredits() = runBlocking {
        val body = """{"recordings":[{
            "title":"Lanterns Past Noon",
            "artist-credit":[
                {"name":"Mica Vale"},{"name":"Tern Mosaic"},{"name":"Opal Circuit"}
            ],
            "releases":[{"id":"selected","title":"Paper Constellations"}]
        }]}"""
        val result = ReleaseCatalog.select(
            body, "Mica Vale f/ Tern Mosaic & Opal Circuit", "Lanterns Past Noon"
        ) { true }
        val candidate = (result as ReleaseCatalog.Result.Found).candidate

        assertEquals("Mica Vale & Tern Mosaic & Opal Circuit", candidate.artistCredit)
        assertEquals(
            candidate,
            TrackArtworkResolver.matchingAlternative(
                "Mica Vale f/ Tern Mosaic & Opal Circuit",
                "Lanterns Past Noon",
                candidate,
                emptySet()
            )
        )

        val checked = mutableListOf<String>()
        val wrongArtist = ReleaseCatalog.select(
            body.replace("Opal Circuit", "Reed Prism"),
            "Mica Vale f/ Tern Mosaic & Opal Circuit",
            "Lanterns Past Noon"
        ) {
            checked += it
            true
        }
        assertEquals(ReleaseCatalog.Result.NotFound, wrongArtist)
        assertTrue(checked.isEmpty())
    }

    @Test
    fun missingOrMalformedArtistCreditsNeverTriggerArtworkProbes() = runBlocking {
        val body = """{"recordings":[
            {"title":"Coastal Glow","releases":[{"id":"missing"}]},
            {"title":"Coastal Glow","artist-credit":[],"releases":[{"id":"empty"}]},
            {"title":"Coastal Glow","artist-credit":[{}],"releases":[{"id":"unnamed"}]},
            {"title":"Coastal Glow","artist-credit":["Silver Lantern"],
             "releases":[{"id":"invalid"}]}
        ]}"""

        assertEquals(
            ReleaseCatalog.Result.NotFound,
            ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
                throw AssertionError("Invalid credits must not be probed")
            }
        )
    }

    @Test
    fun malformedSearchResponsesPropagateInsteadOfBecomingCompletedMisses() = runBlocking {
        listOf("not json", "{}", """{"recordings":{}}""").forEach { body ->
            try {
                ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
                    throw AssertionError("Malformed search data must not be probed")
                }
                throw AssertionError("Expected malformed search data to fail")
            } catch (_: JSONException) {
                // A decoding failure is distinct from a completed search with no match.
            }
        }
    }

    @Test
    fun probeFailurePropagatesImmediatelyWithoutTryingAnotherTarget() = runBlocking {
        val failure = IOException("temporary artwork failure")
        val checked = mutableListOf<String>()
        val body = searchBody(
            """{"id":"first","release-group":{"id":"group"}},{"id":"second"}"""
        )

        try {
            ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
                checked += it
                throw failure
            }
            throw AssertionError("Expected probe failure")
        } catch (caught: IOException) {
            assertSame(failure, caught)
        }
        assertEquals(listOf(releaseUrl("first")), checked)
    }

    @Test
    fun probeCancellationPropagatesWithoutTryingAnotherTarget() = runBlocking {
        val cancelled = CancellationException("cancelled")
        val checked = mutableListOf<String>()
        val body = searchBody("""{"id":"first"},{"id":"second"}""")

        try {
            ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") {
                checked += it
                throw cancelled
            }
            throw AssertionError("Expected cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancelled, caught)
        }
        assertEquals(listOf(releaseUrl("first")), checked)
    }

    @Test
    fun studioAlbumsAreProbedBeforeCompilationsAndSoundtracksAcrossRecordings() = runBlocking {
        val body = """{"recordings":[
            {
                "title":"Coastal Glow",
                "artist-credit":[{"name":"Silver Lantern"}],
                "releases":[
                    {"id":"comp-rel","title":"Best Hits Vol. 1",
                     "release-group":{"id":"comp-grp","title":"Best Hits Vol. 1","secondary-types":["Compilation"]}}
                ]
            },
            {
                "title":"Coastal Glow",
                "artist-credit":[{"name":"Silver Lantern"}],
                "releases":[
                    {"id":"ost-rel","title":"Movie Soundtrack",
                     "release-group":{"id":"ost-grp","title":"Movie Soundtrack","secondary-types":["Soundtrack"]}},
                    {"id":"studio-rel","title":"Harbor Lights",
                     "release-group":{"id":"studio-grp","title":"Harbor Lights"}}
                ]
            }
        ]}"""
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { url ->
            checked += url
            true
        }

        assertEquals(listOf(releaseUrl("studio-rel")), checked)
        val candidate = (result as ReleaseCatalog.Result.Found).candidate
        assertEquals(releaseUrl("studio-rel"), candidate.coverUrl)
        assertEquals("Harbor Lights", candidate.releaseTitle)
    }

    @Test
    fun compilationFallbackStillResolvesWhenNoStudioAlbumHasArtwork() = runBlocking {
        val body = searchBody(
            """{"id":"comp-rel","title":"Best Hits",
                "release-group":{"id":"comp-grp","title":"Best Hits","secondary-types":["Compilation"]}},
               {"id":"studio-rel","title":"Harbor Lights",
                "release-group":{"id":"studio-grp","title":"Harbor Lights"}}"""
        )
        val checked = mutableListOf<String>()
        val result = ReleaseCatalog.select(body, "Silver Lantern", "Coastal Glow") { url ->
            checked += url
            url == releaseUrl("comp-rel")
        }

        assertEquals(
            listOf(releaseUrl("studio-rel"), groupUrl("studio-grp"), releaseUrl("comp-rel")),
            checked
        )
        assertEquals(releaseUrl("comp-rel"), (result as ReleaseCatalog.Result.Found).candidate.coverUrl)
    }

    @Test
    fun jointLeadPerformersWithFeaturedGuestsMatchMultiCreditRecordings() {
        val candidate = info(
            artist = "Armand Hammer & The Alchemist & Silka & Cleo Reed",
            title = "Calypso Gene"
        )
        assertEquals(
            candidate,
            TrackArtworkResolver.matchingAlternative(
                "ARMAND HAMMER & THE ALCHEMIST FEAT. SILKA & CLEO REED",
                "CALYPSO GENE",
                candidate,
                emptySet()
            )
        )
        assertNull(
            "Missing featured guests must still be rejected",
            TrackArtworkResolver.matchingAlternative(
                "ARMAND HAMMER & THE ALCHEMIST FEAT. SILKA & CLEO REED",
                "CALYPSO GENE",
                candidate.copy(artistCredit = "Armand Hammer & The Alchemist"),
                emptySet()
            )
        )
        assertTrue(
            CatalogSearchTerms.musicBrainzQueries(
                "ARMAND HAMMER & THE ALCHEMIST FEAT. SILKA & CLEO REED",
                "CALYPSO GENE"
            ).any { it.contains("artist:\"ARMAND HAMMER\"") && it.contains("artist:\"THE ALCHEMIST\"") }
        )
    }

    @Test
    fun fuzzyFallbackMatchesDashSuffixesLeadingTheTyposAndLeadArtistWhileRejectingVersionMismatches() = runBlocking {
        assertTrue(CatalogSearchTerms.fuzzyRecordingTitleMatch("Midnight City - Radio Edit", "Midnight City"))
        assertTrue(CatalogSearchTerms.fuzzyRecordingTitleMatch("Bohemian Rhapsody - Remastered 2011", "Bohemian Rhapsody"))
        assertTrue(CatalogSearchTerms.fuzzyRecordingTitleMatch("Coastal Gloww", "Coastal Glow"))
        assertFalse(CatalogSearchTerms.fuzzyRecordingTitleMatch("Midnight City", "Midnight City (Live)"))
        assertFalse(CatalogSearchTerms.fuzzyRecordingTitleMatch("Midnight City", "Midnight City (Karaoke)"))

        assertTrue(CatalogSearchTerms.fuzzyArtistMatch("The Beatles", listOf("Beatles")))
        assertTrue(CatalogSearchTerms.fuzzyArtistMatch("Florence + The Machine", listOf("Florence and the Machine")))
        assertTrue(CatalogSearchTerms.fuzzyArtistMatch("Daft Punk feat. Pharrell Williams", listOf("Daft Punk")))
        assertFalse(CatalogSearchTerms.fuzzyArtistMatch("Daft Punk", listOf("Radiohead")))

        val body = """{"recordings":[{
            "title":"Midnight City",
            "artist-credit":[{"name":"M83"}],
            "releases":[{"id":"m83-rel","title":"Hurry Up, We're Dreaming"}]
        }]}"""
        val strictResult = ReleaseCatalog.select(body, "M83", "Midnight City - Radio Edit") { true }
        assertEquals(ReleaseCatalog.Result.NotFound, strictResult)

        val fuzzyResult = ReleaseCatalog.select(body, "M83", "Midnight City - Radio Edit", fuzzy = true) { true }
        assertEquals(
            releaseUrl("m83-rel"),
            (fuzzyResult as ReleaseCatalog.Result.Found).candidate.coverUrl
        )
    }

    @Test
    fun deezerFallbackPrefersHighResCoverXlStrictThenFuzzyAndRejectsPlaceholders() {
        val body = """{"data":[
            {
                "title":"Midnight City (Live)",
                "title_short":"Midnight City",
                "duration":250,
                "artist":{"name":"M83"},
                "album":{"title":"Live Album","cover_xl":"https://cdn-images.dzcdn.net/images/cover/live123/1000x1000-000000-80-0-0.jpg"}
            },
            {
                "title":"Midnight City",
                "title_short":"Midnight City",
                "duration":243,
                "artist":{"name":"M83"},
                "album":{"title":"Hurry Up, We're Dreaming","cover_xl":"https://cdn-images.dzcdn.net/images/cover/abc123/1000x1000-000000-80-0-0.jpg","cover_big":"https://cdn-images.dzcdn.net/images/cover/abc123/500x500-000000-80-0-0.jpg"}
            }
        ]}"""

        val exact = TrackArtworkResolver.selectDeezerCandidate(body, "M83", "Midnight City")
        assertEquals(
            "https://cdn-images.dzcdn.net/images/cover/abc123/1000x1000-000000-80-0-0.jpg",
            exact?.coverUrl
        )
        assertEquals("Hurry Up, We're Dreaming", exact?.releaseTitle)
        assertEquals(243_000L, exact?.lengthMs)

        val fuzzy = TrackArtworkResolver.selectDeezerCandidate(body, "M83", "Midnight City - Radio Edit")
        assertEquals(
            "https://cdn-images.dzcdn.net/images/cover/abc123/1000x1000-000000-80-0-0.jpg",
            fuzzy?.coverUrl
        )

        val placeholderBody = """{"data":[{
            "title":"Midnight City",
            "artist":{"name":"M83"},
            "album":{"title":"Blank","cover_xl":"https://cdn-images.dzcdn.net/images/cover//1000x1000-000000-80-0-0.jpg"}
        }]}"""
        assertNull(TrackArtworkResolver.selectDeezerCandidate(placeholderBody, "M83", "Midnight City"))
    }

    @Test
    fun acceptLookupCandidateKeepsHipHopFuzzyMatchesThatStrictFilterRejects() {
        val candidate = info(
            artist = "Future",
            title = "Like That",
            art = "https://cdn-images.dzcdn.net/images/cover/future123/1000x1000-000000-80-0-0.jpg"
        )
        assertNull(
            TrackArtworkResolver.matchingAlternative(
                "Future, Metro Boomin, Kendrick Lamar",
                "Like That - Dirty",
                candidate,
                emptySet()
            )
        )
        assertEquals(
            candidate,
            TrackArtworkResolver.acceptLookupCandidate(
                "Future, Metro Boomin, Kendrick Lamar",
                "Like That - Dirty",
                candidate,
                emptySet()
            )
        )
        assertTrue(CatalogSearchTerms.fuzzyArtistMatch("Drake / 21 Savage", listOf("Drake")))
        assertTrue(CatalogSearchTerms.fuzzyArtistMatch("Kendrick Lamar w/ SZA", listOf("Kendrick Lamar")))

        // Real Rap & Hip-Hop multi-artist comma credits must NEVER reverse into "Last, First" or leave all guests in query.
        assertEquals("Outkast" to "N2U", CatalogSearchTerms.cleanSearchQueryText("Outkast, Khujo Goodie", "N2U"))
        assertEquals("Juicy J" to "Bandz A Make Her Dance", CatalogSearchTerms.cleanSearchQueryText("Juicy J, Lil' Wayne, 2 Chainz", "Bandz A Make Her Dance"))
        assertEquals("Big K.R.I.T." to "Country Sh*t (Remix)", CatalogSearchTerms.cleanSearchQueryText("Big K.R.I.T., Ludacris, Bun B", "Country Sh*t (Remix)"))
        assertEquals("BLAC HAZE" to "I Give A Shout", CatalogSearchTerms.cleanSearchQueryText("BLAC HAZE, Lord Tariq, Peter Gunz, Ted Outler", "I Give A Shout"))

        val outkastBody = """{"data":[{"title":"N2U (feat. Khujo Goodie)","artist":{"name":"OutKast"},"album":{"title":"Idlewild","cover_xl":"https://cdn-images.dzcdn.net/images/cover/ba44732c8a40b0830944801cc7339631/1000x1000-000000-80-0-0.jpg"}}]}"""
        assertEquals(
            "https://cdn-images.dzcdn.net/images/cover/ba44732c8a40b0830944801cc7339631/1000x1000-000000-80-0-0.jpg",
            TrackArtworkResolver.selectDeezerCandidate(outkastBody, "Outkast, Khujo Goodie", "N2U")?.coverUrl
        )
        val eightBallBody = """{"data":[{"title":"Life Goes on (Live)","artist":{"name":"8Ball & MJG"},"album":{"title":"Live","cover_xl":"https://cdn-images.dzcdn.net/images/cover/live1/1000x1000-000000-80-0-0.jpg"}},{"title":"Life Goes On","artist":{"name":"8Ball"},"album":{"title":"Lost","cover_xl":"https://cdn-images.dzcdn.net/images/cover/studio1/1000x1000-000000-80-0-0.jpg"}}]}"""
        assertEquals(
            "https://cdn-images.dzcdn.net/images/cover/studio1/1000x1000-000000-80-0-0.jpg",
            TrackArtworkResolver.selectDeezerCandidate(eightBallBody, "8Ball & MJG", "Life Goes On")?.coverUrl
        )
    }
}
