package com.impostorlabs.streamingradio.data

import org.junit.Assert.*
import org.junit.Test

class OfficialStationNamesTest {
    private fun station(name: String, host: String) = RadioStation(
        channelId = "saved-id",
        title = name,
        streamUri = "https://$host/live",
        category = "Soul"
    )

    @Test fun correctsVerifiedLegacyNames() {
        listOf(
            Triple("Nova Vintage", "nova-vnt.ice.infomaniak.ch", "Nova Classics"),
            Triple("Nova Dance", "nova-dance.ice.infomaniak.ch", "Nova Danse"),
            Triple("Nova Nouva", "nova-nouvo.ice.infomaniak.ch", "Nouvo Nova"),
            Triple("Nova Night", "nova-ln.ice.infomaniak.ch", "Nova la nuit"),
            Triple("Nova Hip Hop", "nova-odn.ice.infomaniak.ch", "Nova Hip-Hop"),
            Triple("Nova Beach", "nova-plage.nova-infra.fr", "Nova la plage")
        ).forEach { (old, host, expected) ->
            assertEquals(expected, OfficialStationNames.correct(station(old, host)).title)
        }
    }

    @Test fun retainsIdentityStreamAndOtherFields() {
        val old = station("Nova Vintage", "nova-vnt.ice.infomaniak.ch")
        assertEquals(old.copy(title = "Nova Classics"), OfficialStationNames.correct(old))
    }

    @Test fun preservesCustomNames() {
        val old = station("My favorites", "nova-vnt.ice.infomaniak.ch")
        assertEquals(old, OfficialStationNames.correct(old))
    }

    @Test fun doesNotRenameOtherStationsWithSameLabel() {
        val old = station("Nova Vintage", "another.example")
        assertEquals(old, OfficialStationNames.correct(old))
        val misleading = station("Nova Vintage", "nova-vnt.ice.infomaniak.ch.example")
        assertEquals(misleading, OfficialStationNames.correct(misleading))
    }

    @Test fun malformedStreamIsUnchanged() {
        val old = station("Nova Vintage", "nova-vnt.ice.infomaniak.ch").copy(streamUri = "not a url")
        assertEquals(old, OfficialStationNames.correct(old))
    }
}
