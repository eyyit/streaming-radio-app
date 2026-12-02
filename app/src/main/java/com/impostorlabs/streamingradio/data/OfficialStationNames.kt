package com.impostorlabs.streamingradio.data

import java.net.URI
import java.util.Locale

/**
 * Applies Nova label updates only to their recognized broadcast hosts.
 * Labels were verified against nova.fr/radios on 2026-11-02.
 * This lookup does not add stations to the catalog.
 */
object OfficialStationNames {
    private data class NovaLabel(
        val broadcastName: String,
        val retiredTitles: Set<String>
    )

    private val novaBroadcastLabels = mapOf(
        "nova-vnt.ice.infomaniak.ch" to NovaLabel("Nova Classics", setOf("nova vintage")),
        "nova-dance.ice.infomaniak.ch" to NovaLabel("Nova Danse", setOf("nova dance")),
        "nova-nouvo.ice.infomaniak.ch" to NovaLabel("Nouvo Nova", setOf("nova nouva", "nova nouvo")),
        "nova-ln.ice.infomaniak.ch" to NovaLabel("Nova la nuit", setOf("nova night")),
        "nova-odn.ice.infomaniak.ch" to NovaLabel("Nova Hip-Hop", setOf("nova hip hop", "nova rap")),
        "nova-plage.nova-infra.fr" to NovaLabel("Nova la plage", setOf("nova beach"))
    )

    fun correct(station: RadioStation): RadioStation {
        val broadcastHost = runCatching {
            URI(station.streamUri).host?.lowercase(Locale.ROOT)
        }.getOrNull()
        val novaLabel = novaBroadcastLabels[broadcastHost] ?: return station
        val recordedTitle = station.title.trim().lowercase(Locale.ROOT)

        return if (recordedTitle in novaLabel.retiredTitles) {
            station.copy(title = novaLabel.broadcastName)
        } else {
            station
        }
    }
}
