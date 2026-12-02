package com.impostorlabs.streamingradio.playback

import com.impostorlabs.streamingradio.data.DirectoryLookupClient
import com.impostorlabs.streamingradio.data.RadioStation
import org.junit.Assert.*
import org.junit.Test

class StationArtworkStoreTest {
    private val station = RadioStation(
        channelId = "one",
        title = "Radio Nova",
        streamUri = "https://relay.example/nova",
        category = ""
    )

    private fun logo(name: String, stream: String, url: String, votes: Int = 0) =
        DirectoryLookupClient.DirectoryLogo(
            url = url, name = name, stream = stream, votes = votes
        )

    @Test fun exactStreamMatchRanksFirstInCandidateUrls() {
        val urls = StationArtworkStore.candidateUrls(station, listOf(
            logo("Radio Nova", "https://b.example/live", "https://b.example/logo.jpg", votes = 50),
            logo("Nova", station.streamUri, "https://exact.example/logo.jpg", votes = 1)
        ))
        assertEquals("https://exact.example/logo.jpg", urls.first())
    }

    @Test fun candidateUrlsAreDistinctHttpLogosAndCappedAtTwenty() {
        val entries = (1..24).map { index ->
            logo(
                "Station $index",
                "https://stream$index.example/live",
                "https://logo$index.example/image.jpg"
            )
        }
        val result = StationArtworkStore.candidateUrls(station, entries)
        assertEquals(20, result.size)
        assertEquals(20, result.distinct().size)
        assertTrue(result.all { it.startsWith("https://") })
    }

    @Test fun candidateUrlsRejectNonHttpAndDuplicateLogos() {
        val result = StationArtworkStore.candidateUrls(station, listOf(
            logo("Radio Nova", "https://other.example/live", "file:///local/logo.png"),
            logo("Radio Nova", "https://one.example/live", "https://logos.example/nova.png"),
            logo("Nova mirror", "https://two.example/live", "https://logos.example/nova.png")
        ))
        assertEquals(listOf("https://logos.example/nova.png"), result)
    }

    @Test fun automaticEnrichmentMustReachPastThreeRejectedLogos() {
        val logos = (1..4).map { index ->
            logo(
                "Radio Nova $index",
                "https://stream$index.example/live",
                "https://logos.example/$index.png"
            )
        }
        val candidates = StationArtworkStore.candidateUrls(station, logos)

        // Earlier candidates may fail the 512px gate.
        val automaticCandidates = StationArtworkStore.automaticCandidateUrls(candidates)
        assertEquals(4, automaticCandidates.size)
        assertEquals("https://logos.example/4.png", automaticCandidates.last())
        assertTrue(automaticCandidates.size <= StationArtworkStore.MAX_AUTOMATIC_CANDIDATES)
    }

    @Test fun automaticEnrichmentKeepsTheNetworkCandidateBound() {
        val urls = (1..20).map { "https://logos.example/$it.png" }
        val result = StationArtworkStore.automaticCandidateUrls(urls)

        assertEquals(5, result.size)
        assertEquals(urls.take(5), result)
    }

    @Test fun automaticArtworkQueriesIncludeShortStationNames() {
        assertEquals(listOf("FIP"), StationArtworkStore.candidateQueries("FIP"))
        assertEquals(listOf("A1"), StationArtworkStore.candidateQueries("A1"))
    }

    @Test fun cancelledAutomaticLookupCanRetryButCompletedLookupCannot() {
        val attempts = AutomaticArtworkAttempts()
        assertTrue(attempts.begin("station"))
        assertFalse(attempts.begin("station"))
        attempts.release("station")
        assertTrue(attempts.begin("station"))
        attempts.complete("station")
        assertFalse(attempts.begin("station"))
        attempts.reset()
        assertTrue(attempts.begin("station"))
    }

    @Test fun refreshDoesNotPretendTheSoleChosenImageIsAnotherResult() {
        assertTrue(
            StationArtworkStore.alternateCandidateIndices(listOf("chosen"), "chosen", 0).isEmpty()
        )
        assertTrue(
            StationArtworkStore.alternateCandidateIndices(emptyList(), "chosen", 0).isEmpty()
        )
    }

    @Test fun refreshPreservesWrappedOrderAndBoundsAttemptsAfterSkippingChosen() {
        val urls = (0..8).map { "url$it" }
        assertEquals(
            listOf(8, 0, 1, 2, 3),
            StationArtworkStore.alternateCandidateIndices(urls, "url7", 7)
        )
        assertEquals(
            listOf(1, 2, 0),
            StationArtworkStore.alternateCandidateIndices(urls.take(3), null, 1)
        )
    }
}
