package com.impostorlabs.streamingradio.playback

/** Exact verified broadcaster hosts; metadata is not permission to contact arbitrary servers. */
internal object StreamArtworkPolicy {
    // Verified broadcaster artwork hosts (Nova primary/media CDN + Radio France pikapi).
    val allowedHosts: Set<String> = setOf(
        "nova.fr",
        "www.nova.fr",
        "medias.nova.fr",
        "www.lesinrocks.com",
        "www.radiofrance.fr"
    )
}
