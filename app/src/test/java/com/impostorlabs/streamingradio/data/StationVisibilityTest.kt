package com.impostorlabs.streamingradio.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StationVisibilityTest {
    private val jazz = RadioStation(
        channelId = "jazz",
        title = "Jazz",
        category = "Music",
        streamUri = "https://radio/jazz",
        sourceKind = CatalogSourceKind.USER_LIST
    )
    private val news = RadioStation(
        channelId = "news",
        title = "News",
        category = "Talk",
        streamUri = "https://radio/news",
        sourceKind = CatalogSourceKind.USER_LIST
    )

    private fun persisted(rules: List<StationExclusion>): List<StationExclusion> {
        val encoded = StationVisibility.encode(rules)
        assertCurrentSchema(encoded, rules.size)
        return StationVisibility.decode(encoded)
    }

    private fun assertCurrentSchema(encoded: String, size: Int): JSONObject {
        val envelope = JSONObject(encoded)
        assertEquals(1, envelope.getInt("revision"))
        val entries = envelope.getJSONArray("entries")
        assertEquals(size, entries.length())
        val fields = setOf(
            "stationKey", "label", "section", "endpoint", "picture", "excludeEverywhere"
        )
        for (index in 0 until entries.length()) {
            assertEquals(fields, entries.getJSONObject(index).keys().asSequence().toSet())
        }
        return envelope
    }

    @Test fun hideSurvivesReloadButKeepsSourceAndFavoriteMembership() {
        val rules = persisted(StationVisibility.exclude(emptyList(), jazz, false))
        val source = listOf(jazz, news)
        assertEquals(listOf(news), StationVisibility.visible(source, rules, all = true))
        assertEquals(source, StationVisibility.visible(source, rules, all = false))
        assertEquals(setOf("jazz"), StationVisibility.favoriteIds(setOf("jazz"), rules))
        assertEquals(
            listOf(jazz),
            PlaylistLibrary.favorites(
                StationVisibility.visible(source, rules, all = false), emptyList(), setOf("jazz")
            )
        )
    }

    @Test fun removeExcludesEverySourceAndDetachedFavoriteAfterRefreshAndReload() {
        val rules = persisted(StationVisibility.exclude(emptyList(), jazz, true))
        val refreshed = PlaylistLibrary.aggregate(
            listOf(
                PlaylistSource("a", "https://a/list", "A") to listOf(jazz, news),
                PlaylistSource("b", "https://b/list", "B") to listOf(jazz.copy(title = "Jazz updated"))
            )
        ).map { it.station }
        assertEquals(listOf(news), StationVisibility.visible(refreshed, rules, all = false))
        val ids = StationVisibility.favoriteIds(setOf("jazz", "news"), rules)
        assertEquals(setOf("news"), ids)
        assertEquals(
            emptyList<RadioStation>(),
            PlaylistLibrary.favorites(
                emptyList(),
                StationVisibility.visible(listOf(jazz), rules, all = false),
                ids
            )
        )
        assertEquals("Jazz", rules.single().station.title)
    }

    @Test fun restoreNeedsPresentExactSourceAndDoesNotRecreateFavorite() {
        val rules = persisted(StationVisibility.exclude(emptyList(), jazz, true))
        assertEquals(rules, StationVisibility.restore(rules, jazz.streamUri, setOf(news.streamUri)))
        val restored = persisted(StationVisibility.restore(rules, jazz.streamUri, setOf(jazz.streamUri)))
        assertTrue(restored.isEmpty())
        assertEquals(listOf(jazz), StationVisibility.visible(listOf(jazz), restored, all = true))
        val afterRemoval = StationVisibility.favoriteIds(setOf("jazz"), rules)
        assertTrue(StationVisibility.favoriteIds(afterRemoval, restored).isEmpty())
    }

    @Test fun hiddenPositionReturnsWithoutReorderingOtherStations() {
        val order = listOf(news, jazz)
        val rules = StationVisibility.exclude(emptyList(), news, false)
        assertEquals(listOf(jazz), StationVisibility.visible(order, rules, all = true))
        val restored = StationVisibility.restore(rules, news.streamUri, setOf(news.streamUri))
        assertEquals(order, StationVisibility.visible(order, restored, all = true))
    }

    @Test fun selectedVariantStaysExcludedButDifferentExactStreamCanBeAdded() {
        val rules = persisted(StationVisibility.exclude(emptyList(), jazz, true))
        val variant = jazz.copy(streamUri = "https://radio/jazz-low")
        val replacement = jazz.copy(channelId = "new-jazz", streamUri = "https://radio/new-jazz")
        assertEquals(
            listOf(replacement),
            StationVisibility.visible(listOf(variant, replacement), rules, all = false)
        )
    }

    @Test fun currentSchemaPersistsEveryFieldAndRoundTripsBothVisibilityModes() {
        val illustrated = jazz.copy(artworkLink = "https://images.example/jazz.png")
        val rules = listOf(
            StationExclusion(illustrated, false),
            StationExclusion(news, true)
        )

        val encoded = StationVisibility.encode(rules)
        val envelope = assertCurrentSchema(encoded, rules.size)
        val entries = envelope.getJSONArray("entries")
        val first = entries.getJSONObject(0)
        assertEquals("jazz", first.getString("stationKey"))
        assertEquals("Jazz", first.getString("label"))
        assertEquals("Music", first.getString("section"))
        assertEquals(jazz.streamUri, first.getString("endpoint"))
        assertEquals(illustrated.artworkLink, first.getString("picture"))
        assertFalse(first.getBoolean("excludeEverywhere"))
        assertFalse(first.has("id"))
        assertFalse(first.has("logoUrl"))
        assertFalse(first.has("removed"))
        val second = entries.getJSONObject(1)
        assertEquals("", second.getString("picture"))
        assertTrue(second.getBoolean("excludeEverywhere"))
        assertEquals(rules, StationVisibility.decode(encoded))
    }

    @Test fun currentSchemaRejectsMalformedOrUnsupportedDocumentsAsAWhole() {
        val invalidDocuments = listOf(
            "",
            "not json",
            "{}",
            """{"revision":2,"entries":[]}""",
            """{"revision":1,"entries":[{}]}""",
            """{"revision":1,"entries":[{"stationKey":"jazz","label":"Jazz","endpoint":"https://radio/jazz","excludeEverywhere":false},{}]}"""
        )
        invalidDocuments.forEach { document ->
            assertTrue(document, StationVisibility.decode(document).isEmpty())
        }
    }

    @Test fun currentSchemaPersistsAnEmptyEnvelope() {
        val encoded = StationVisibility.encode(emptyList())
        assertCurrentSchema(encoded, 0)
        assertTrue(StationVisibility.decode(encoded).isEmpty())
        assertTrue(persisted(emptyList()).isEmpty())
    }

    @Test fun legacyArrayV0DecodesWithoutChangingStoredValuesOrOrder() {
        assertEquals(legacyArrayV0Expected(), StationVisibility.decode(LegacyArrayV0.records))
    }

    @Test fun legacyArrayV0MigratesToCurrentSchemaOnTheNextSave() {
        val migrated = StationVisibility.decode(LegacyArrayV0.records)
        assertEquals(legacyArrayV0Expected(), persisted(migrated))
        assertTrue(
            StationVisibility.favoriteIds(setOf("jazz", "news"), persisted(migrated)).isEmpty()
        )
    }

    @Test fun legacyArrayV0RejectsTheWholeDocumentWhenAnyRecordIsMalformed() {
        assertTrue(StationVisibility.decode(LegacyArrayV0.malformedRecords).isEmpty())
        assertTrue(StationVisibility.decode(LegacyArrayV0.emptyRecords).isEmpty())
    }

    // V0 names the original, unversioned array format; it is never written today.
    private object LegacyArrayV0 {
        val records = """
            [
              {"id":"jazz","name":" Jazz 世界 ","genre":" Music ","stream":"https://radio/jazz?quality=high","logoUrl":"https://images.example/jazz.png","removed":false},
              {"id":"news","name":"News","stream":"https://radio/news","removed":true},
              {"id":"jazz","name":"Second snapshot","genre":"","stream":"https://radio/jazz?quality=high","logoUrl":"   ","removed":true}
            ]
        """.trimIndent()
        const val emptyRecords = "[]"
        const val malformedRecords =
            """[{"id":"jazz","name":"Jazz","stream":"https://radio/jazz","removed":false},{}]"""
    }

    private fun legacyArrayV0Expected(): List<StationExclusion> =
        listOf(
            StationExclusion(
                jazz.copy(
                    title = " Jazz 世界 ",
                    category = " Music ",
                    streamUri = "https://radio/jazz?quality=high",
                    artworkLink = "https://images.example/jazz.png"
                ),
                false
            ),
            StationExclusion(news.copy(category = ""), true),
            StationExclusion(
                jazz.copy(
                    title = "Second snapshot",
                    category = "",
                    streamUri = "https://radio/jazz?quality=high"
                ),
                true
            )
        )
}
