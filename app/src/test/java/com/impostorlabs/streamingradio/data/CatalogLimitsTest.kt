package com.impostorlabs.streamingradio.data

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.CharacterCodingException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogLimitsTest {
    private fun rejects(block: () -> Unit) {
        try {
            block()
            fail("Expected rejection, never truncation")
        } catch (_: IllegalArgumentException) {
            // Admission failures must leave the caller's saved state intact.
        }
    }

    private fun rows(count: Int) =
        (1..count).joinToString("\n") { "https://radio.example/$it" }

    private fun station(index: Int) = RadioStation(
        channelId = "s$index",
        title = "Station",
        streamUri = "https://radio.example/$index",
        category = "Group"
    )

    private fun legacyRecord() = JSONObject(
        """
        {
            "id":"old-channel",
            "name":"Old Signal",
            "streamUrl":"https://old.example/live",
            "group":"Old Group",
            "genre":"Old Genre",
            "source":"DIRECTORY",
            "streams":[
                {"url":"https://old.example/alternate","bitrate":256,"label":"Old feed"}
            ],
            "logoUrl":"https://old.example/logo.png",
            "logoRes":"old_icon",
            "logoResource":"old_icon"
        }
        """.trimIndent()
    )

    private fun modernRecord() = legacyRecord()
        .put("channelId", "modern-channel")
        .put("title", "Glass Harbor Radio")
        .put("streamUri", "https://radio.example/live")

    private fun assertDecoded(
        records: JSONArray,
        expected: List<RadioStation>
    ) {
        assertEquals(expected, StationJson.decode(records))
        assertEquals(expected, StationJson.decode(records.toString()))
    }

    @Test
    fun modernStationKeysWinOverConflictingLegacyValues() {
        val record = modernRecord()
            .put("channelId", " modern-channel ")
            .put("title", " Glass Harbor Radio ")
            .put("streamUri", " https://radio.example/live ")
            .put("category", " Instrumental ")
            .put("sourceKind", " user_list ")
            .put("artworkLink", " https://art.example/channel.png ")
            .put("bundledIcon", " harbor_icon ")
            .put(
                "alternateFeeds",
                JSONArray().put(
                    JSONObject()
                        .put("endpointUrl", " https://radio.example/high ")
                        .put("bitrateKbps", 192)
                        .put("descriptor", " Clear audio ")
                        .put("url", "https://old.example/feed")
                        .put("bitrate", 64)
                        .put("label", "Old label")
                )
            )
        val expected = RadioStation(
            channelId = "modern-channel",
            title = "Glass Harbor Radio",
            streamUri = "https://radio.example/live",
            category = "Instrumental",
            sourceKind = CatalogSourceKind.USER_LIST,
            alternateFeeds = listOf(
                AudioFeed(
                    endpointUrl = "https://radio.example/high",
                    bitrateKbps = 192,
                    descriptor = "Clear audio"
                )
            ),
            artworkLink = "https://art.example/channel.png",
            bundledIcon = "harbor_icon"
        )

        assertDecoded(JSONArray().put(record), listOf(expected))
        assertEquals(expected.alternateFeeds, expected.availableFeeds())
    }

    @Test
    fun legacyKeysCannotSupplyMissingOrInvalidRequiredModernFields() {
        assertDecoded(JSONArray().put(legacyRecord()), emptyList())

        val invalidValues = listOf(
            JSONObject.NULL,
            "",
            " \t\n",
            17,
            true,
            JSONObject(),
            JSONArray()
        )
        for (key in listOf("channelId", "title", "streamUri")) {
            val missing = modernRecord().apply { remove(key) }
            assertDecoded(JSONArray().put(missing), emptyList())

            for (value in invalidValues) {
                assertDecoded(
                    JSONArray().put(modernRecord().put(key, value)),
                    emptyList()
                )
            }
        }

        for (address in listOf("file:///radio", "https:///live", "not a URL")) {
            assertDecoded(
                JSONArray().put(modernRecord().put("streamUri", address)),
                emptyList()
            )
        }
    }

    @Test
    fun ignoredLegacyOptionalKeysLeaveModernDefaultsAndDerivedFeeds() {
        val expected = RadioStation(
            channelId = "modern-channel",
            title = "Glass Harbor Radio",
            streamUri = "https://radio.example/live",
            category = ""
        )
        assertDecoded(JSONArray().put(modernRecord()), listOf(expected))

        val malformedOptionalValues = modernRecord()
            .put("category", 25)
            .put("sourceKind", JSONArray().put("DIRECTORY"))
            .put("artworkLink", true)
            .put("bundledIcon", JSONObject())
            .put("alternateFeeds", "not an array")
        assertDecoded(JSONArray().put(malformedOptionalValues), listOf(expected))

        for (source in listOf(JSONObject.NULL, "", "unknown-source")) {
            assertDecoded(
                JSONArray().put(modernRecord().put("sourceKind", source)),
                listOf(expected)
            )
        }

        val decoded = StationJson.decode(JSONArray().put(modernRecord())).single()
        assertTrue(decoded.alternateFeeds.isEmpty())
        assertEquals(
            listOf(AudioFeed(endpointUrl = decoded.streamUri, descriptor = "")),
            decoded.availableFeeds()
        )
    }

    @Test
    fun alternateFeedsUseModernFieldsAndDiscardOnlyInvalidEntries() {
        val feeds = JSONArray()
            .put(JSONObject.NULL)
            .put("not an object")
            .put(JSONObject("""{"url":"https://old.example/only","bitrate":320}"""))
            .put(
                JSONObject()
                    .put("endpointUrl", JSONObject.NULL)
                    .put("url", "https://old.example/fallback")
            )
            .put(JSONObject().put("endpointUrl", "file:///audio"))
            .put(
                JSONObject()
                    .put("endpointUrl", " https://radio.example/first ")
                    .put("bitrateKbps", -1)
                    .put("descriptor", " First feed ")
                    .put("bitrate", 320)
            )
            .put(
                JSONObject()
                    .put("endpointUrl", "https://radio.example/second")
                    .put("bitrate", 256)
                    .put("label", "Old descriptor")
            )
            .put(
                JSONObject()
                    .put("endpointUrl", "https://radio.example/third")
                    .put("bitrateKbps", 128)
                    .put("descriptor", false)
            )
        val decoded = StationJson.decode(
            JSONArray().put(modernRecord().put("alternateFeeds", feeds))
        ).single()

        assertEquals(
            listOf(
                AudioFeed("https://radio.example/first", 0, "First feed"),
                AudioFeed("https://radio.example/second", 0, ""),
                AudioFeed("https://radio.example/third", 128, "")
            ),
            decoded.alternateFeeds
        )
        assertEquals(decoded.alternateFeeds, decoded.availableFeeds())
    }

    @Test
    fun damagedStationRowsDoNotDiscardValidNeighborsOrChangeTheirOrder() {
        val first = station(7)
        val last = station(3)
        val records = JSONArray()
            .put(JSONObject.NULL)
            .put(false)
            .put(42)
            .put("station")
            .put(JSONArray())
            .put(legacyRecord())
            .put(StationJson.encode(listOf(first)).getJSONObject(0))
            .put(modernRecord().put("title", JSONObject.NULL))
            .put(StationJson.encode(listOf(last)).getJSONObject(0))

        assertDecoded(records, listOf(first, last))

        for (body in listOf("", "null", "{}", "[", "\"stations\"")) {
            assertTrue(body, StationJson.decode(body).isEmpty())
        }
        assertDecoded(JSONArray(), emptyList())
    }

    @Test
    fun stationEncodingContainsOnlyModernKeysAndRoundTripsDeclaredFeeds() {
        val expected = station(9).copy(
            sourceKind = CatalogSourceKind.DIRECTORY,
            alternateFeeds = listOf(
                AudioFeed("https://radio.example/alternate", 128, "Main audio")
            ),
            artworkLink = "https://art.example/station.png",
            bundledIcon = "station_icon"
        )
        val encoded = StationJson.encode(listOf(expected))
        val record = encoded.getJSONObject(0)

        assertEquals(
            setOf(
                "channelId",
                "title",
                "streamUri",
                "category",
                "sourceKind",
                "alternateFeeds",
                "artworkLink",
                "bundledIcon"
            ),
            record.keys().asSequence().toSet()
        )
        assertEquals(
            setOf("endpointUrl", "bitrateKbps", "descriptor"),
            record.getJSONArray("alternateFeeds")
                .getJSONObject(0)
                .keys()
                .asSequence()
                .toSet()
        )
        assertDecoded(encoded, listOf(expected))

        val withoutArtwork = station(10)
        val minimal = StationJson.encode(listOf(withoutArtwork))
        val minimalRecord = minimal.getJSONObject(0)
        assertTrue(minimalRecord.has("artworkLink"))
        assertTrue(minimalRecord.isNull("artworkLink"))
        assertTrue(minimalRecord.has("bundledIcon"))
        assertTrue(minimalRecord.isNull("bundledIcon"))
        assertEquals(0, minimalRecord.getJSONArray("alternateFeeds").length())
        assertDecoded(minimal, listOf(withoutArtwork))
    }

    @Test
    fun acceptsExactStationLimitAndRejectsNextEntryEvenIfDuplicate() {
        val body = rows(CatalogLimits.MAX_STATIONS_PER_SOURCE)
        assertEquals(500, PlaylistM3uCodec.parse(body, "test").size)
        rejects {
            PlaylistM3uCodec.parse(body + "\nhttps://radio.example/501", "test")
        }
        rejects {
            PlaylistM3uCodec.parse(body + "\nhttps://radio.example/1", "test")
        }

        val repeated = List(CatalogLimits.MAX_STATIONS_PER_SOURCE) {
            "https://radio.example/shared"
        }.joinToString("\n")
        assertEquals(1, PlaylistM3uCodec.parse(repeated, "test").size)
        rejects {
            PlaylistM3uCodec.parse(repeated + "\nhttps://radio.example/shared", "test")
        }
    }

    @Test
    fun fieldBoundariesAreEnforcedForNamesGroupsIdsAndArtwork() {
        val attributes = listOf(
            "tvg-name" to CatalogLimits.MAX_NAME,
            "group-title" to CatalogLimits.MAX_GROUP,
            "tvg-id" to CatalogLimits.MAX_ID,
            "tvg-logo" to CatalogLimits.MAX_URL
        )
        attributes.forEach { (key, maximum) ->
            fun body(size: Int) =
                "#EXTINF:-1 $key=\"${"a".repeat(size)}\",\nhttps://radio.example/live"

            assertEquals(1, PlaylistM3uCodec.parse(body(maximum), "test").size)
            rejects { PlaylistM3uCodec.parse(body(maximum + 1), "test") }
        }

        fun named(size: Int) =
            "#EXTINF:-1,${"n".repeat(size)}\nhttps://radio.example/live"

        assertEquals(
            1,
            PlaylistM3uCodec.parse(named(CatalogLimits.MAX_NAME), "test").size
        )
        rejects {
            PlaylistM3uCodec.parse(named(CatalogLimits.MAX_NAME + 1), "test")
        }

        val exactSection = "# SECTION: ${"g".repeat(CatalogLimits.MAX_GROUP)}"
        assertEquals(
            1,
            PlaylistM3uCodec.parse(
                "$exactSection\nhttps://radio.example/live",
                "test"
            ).size
        )
        rejects {
            PlaylistM3uCodec.parse(
                "${exactSection}g\nhttps://radio.example/live",
                "test"
            )
        }
    }

    @Test
    fun streamAndSourceUrlBoundariesDoNotTruncateTokens() {
        val prefix = "https://radio.example/live?token="
        val url = prefix + "a".repeat(CatalogLimits.MAX_URL - prefix.length)
        assertEquals(url, PlaylistM3uCodec.parse(url, url).single().streamUri)
        rejects { PlaylistM3uCodec.parse(url + "a", "test") }
        rejects { PlaylistM3uCodec.parse("https://radio.example/live", url + "a") }
    }

    @Test
    fun lineAndUtf8ByteLimitsApplyToCachedAndDownloadedInput() {
        val line = "#" + "a".repeat(CatalogLimits.MAX_LINE - 1)
        assertTrue(PlaylistM3uCodec.parse(line, "test").isEmpty())
        rejects { PlaylistM3uCodec.parse(line + "a", "test") }

        val exact = ByteArray(CatalogLimits.MAX_BYTES) { 'a'.code.toByte() }
        CatalogLimits.body(String(exact, Charsets.UTF_8))
        assertEquals(
            CatalogLimits.MAX_BYTES,
            CatalogLimits.readBody(ByteArrayInputStream(exact)).length
        )
        rejects {
            CatalogLimits.readBody(ByteArrayInputStream(exact + byteArrayOf(1)))
        }
        rejects { CatalogLimits.body("a".repeat(CatalogLimits.MAX_BYTES + 1)) }

        for (unit in listOf("é", "\uD83D\uDE80")) {
            val width = unit.toByteArray(Charsets.UTF_8).size
            val boundary = unit.repeat(CatalogLimits.MAX_BYTES / width)
            CatalogLimits.body(boundary)
            assertEquals(
                boundary,
                CatalogLimits.readBody(
                    ByteArrayInputStream(boundary.toByteArray(Charsets.UTF_8))
                )
            )
            rejects { CatalogLimits.body(boundary + "a") }
            rejects {
                CatalogLimits.readBody(
                    ByteArrayInputStream((boundary + "a").toByteArray(Charsets.UTF_8))
                )
            }
        }
    }

    @Test
    fun fragmentedReadsPreserveUtf8CharactersAndEmptyBodies() {
        val expected = "Glass café \uD83D\uDE80\n"
        val fragmented = object : ByteArrayInputStream(
            expected.toByteArray(Charsets.UTF_8)
        ) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 1))
        }

        assertEquals(expected, CatalogLimits.readBody(fragmented))
        assertEquals("", CatalogLimits.readBody(ByteArrayInputStream(byteArrayOf())))
        CatalogLimits.body("")
        CatalogLimits.field(null, 0, "Optional")
        CatalogLimits.field("", 0, "Empty")
        rejects { CatalogLimits.field("x", 0, "Nonempty") }
    }

    @Test
    fun malformedUtf8CannotReachPersistenceOrReplaceThePreviousCatalog() {
        val corruptSequences = listOf(
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xc3.toByte(), 0x28),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x9a.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xff.toByte())
        )
        val prefix = "#EXTM3U\n#EXTINF:-1,Station ".toByteArray(Charsets.UTF_8)
        val suffix = "\nhttps://radio.example/new\n".toByteArray(Charsets.UTF_8)

        for (sequence in corruptSequences) {
            for (bytes in listOf(sequence, prefix + sequence + suffix)) {
                val previous = mapOf("source" to listOf(station(1)))
                var saved = previous
                var writes = 0
                val input = object : ByteArrayInputStream(bytes) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, minOf(len, 1))
                }

                try {
                    val body = CatalogLimits.readBody(input)
                    val parsed = PlaylistM3uCodec.parse(body, "source")
                    saved = CatalogLimits.commitReplacement(saved, "source", parsed) {
                        writes++
                    }
                    fail("Malformed UTF-8 must be rejected")
                } catch (_: CharacterCodingException) {
                    // Decoding must fail before parsing or persistence.
                }

                assertSame(previous, saved)
                assertEquals(0, writes)
            }
        }
    }

    @Test
    fun strictUtf8PreservesValidReplacementCharactersAndChunkBoundaries() {
        val expected = "a".repeat(8_191) + "é 東京 \uD83D\uDE80 \uFFFD\n"
        assertEquals(
            expected,
            CatalogLimits.readBody(
                ByteArrayInputStream(expected.toByteArray(Charsets.UTF_8))
            )
        )

        val input = object : ByteArrayInputStream("café".toByteArray(Charsets.UTF_8)) {
            private var returnZero = true

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (returnZero) {
                    returnZero = false
                    return 0
                }
                return super.read(b, off, minOf(len, 1))
            }
        }
        assertEquals("café", CatalogLimits.readBody(input))
    }

    @Test
    fun sourceCountAndSourceFieldsHaveExactBoundaries() {
        val sources = (1..CatalogLimits.MAX_SOURCES).map {
            PlaylistSource("p$it", "https://source/$it", "Source")
        }
        CatalogLimits.sources(emptyList())
        CatalogLimits.sources(sources)
        rejects {
            CatalogLimits.sources(
                sources + PlaylistSource("extra", "https://source/extra", "Extra")
            )
        }

        val exact = PlaylistSource(
            "i".repeat(CatalogLimits.MAX_ID),
            "u".repeat(CatalogLimits.MAX_URL),
            "n".repeat(CatalogLimits.MAX_NAME)
        )
        CatalogLimits.sources(listOf(exact))
        rejects { CatalogLimits.sources(listOf(exact.copy(id = exact.id + "i"))) }
        rejects { CatalogLimits.sources(listOf(exact.copy(url = exact.url + "u"))) }
        rejects { CatalogLimits.sources(listOf(exact.copy(name = exact.name + "n"))) }
    }

    @Test
    fun aggregateCountsSourceRowsIncludingSharedStreams() {
        val shared = List(500) { station(it) }
        CatalogLimits.catalog(emptyList())
        CatalogLimits.catalog(List(4) { shared })
        rejects {
            CatalogLimits.catalog(List(4) { shared } + listOf(listOf(station(0))))
        }
    }

    @Test
    fun aggregateSizeCannotWrapAroundAnIntegerBoundary() {
        val enormous = object : AbstractList<RadioStation>() {
            override val size: Int = Int.MAX_VALUE

            override fun get(index: Int): RadioStation =
                throw AssertionError("Admission should count rows without reading them")
        }

        rejects { CatalogLimits.catalog(listOf(enormous, enormous)) }
    }

    @Test
    fun rejectedRefreshCannotWriteOrReplaceLastGoodAndValidReplacementRetainsOrder() {
        val previous = listOf(station(2), station(1))
        var saved = mapOf(
            "changed" to previous,
            "a" to List(500) { station(it) },
            "b" to List(500) { station(it) },
            "c" to List(500) { station(it) },
            "d" to List(498) { station(it) }
        )
        val original = saved
        var writes = 0

        rejects {
            saved = CatalogLimits.commitReplacement(
                saved,
                "changed",
                List(3) { station(it) }
            ) {
                writes++
            }
        }
        assertSame(original, saved)
        assertSame(previous, saved["changed"])
        assertEquals(0, writes)

        val replacement = listOf(station(4), station(3))
        saved = CatalogLimits.commitReplacement(saved, "changed", replacement) {
            writes++
        }
        assertEquals(listOf("s4", "s3"), saved["changed"]!!.map { it.channelId })
        assertEquals(1, writes)
        assertSame(previous, original["changed"])
        assertSame(original["a"], saved["a"])
    }

    @Test
    fun replacementReleasesCapacityWithoutMutatingTheOriginalCatalog() {
        val batch = List(CatalogLimits.MAX_STATIONS_PER_SOURCE) { station(it) }
        val original = linkedMapOf(
            "first" to batch,
            "second" to batch,
            "third" to batch,
            "fourth" to batch
        )

        rejects {
            CatalogLimits.replacement(original, "new", listOf(station(900)))
        }

        val reduced = CatalogLimits.replacement(original, "second", emptyList())
        assertTrue(reduced.getValue("second").isEmpty())
        assertSame(batch, original["second"])
        assertEquals(4, original.size)

        val refilled = CatalogLimits.replacement(reduced, "new", batch)
        assertEquals(CatalogLimits.MAX_CATALOG_STATIONS, refilled.values.sumOf { it.size })
        assertFalse(original.containsKey("new"))
        assertFalse(reduced.containsKey("new"))
        assertSame(batch, refilled["first"])

        rejects {
            CatalogLimits.replacement(refilled, "overflow", listOf(station(901)))
        }
    }

    @Test
    fun failedDiskWriteCannotPublishReplacement() {
        var saved = mapOf("source" to listOf(station(1)))
        val original = saved
        val failure = IOException("disk")
        var writes = 0

        try {
            saved = CatalogLimits.commitReplacement(saved, "source", listOf(station(2))) {
                writes++
                throw failure
            }
            fail("Expected disk failure")
        } catch (caught: IOException) {
            assertSame(failure, caught)
        }

        assertSame(original, saved)
        assertEquals(1, writes)
    }

    @Test
    fun oversizedRefreshBodyCannotReachPersistenceOrReplaceLastGood() {
        val previous = mapOf("source" to listOf(station(2), station(1)))
        val invalidBodies = listOf(
            rows(501),
            "#EXTINF:-1,${"n".repeat(CatalogLimits.MAX_NAME + 1)}\nhttps://radio.example/live"
        )
        invalidBodies.forEach { body ->
            var saved = previous
            var writes = 0
            rejects {
                val parsed = PlaylistM3uCodec.parse(body, "source")
                saved = CatalogLimits.commitReplacement(saved, "source", parsed) {
                    writes++
                }
            }
            assertSame(previous, saved)
            assertEquals(listOf("s2", "s1"), saved["source"]!!.map { it.channelId })
            assertEquals(0, writes)
        }
    }
}
