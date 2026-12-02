package com.impostorlabs.streamingradio.data

import android.content.Context

/** Stores the interface accent independently of artwork and audio settings. */
object AppearanceTheme {
    data class Preset(val id: String, val name: String, val accent: Int, val onAccent: Int)

    const val DEFAULT_ID = "blue"

    private const val ACCENT_FOREGROUND = 0xff07151d.toInt()
    private const val PREFERENCE_FILE = "appearance"
    private const val SELECTION_KEY = "accent"

    private val paletteById = listOf(
        Preset("red", "Red", 0xffff5b64.toInt(), ACCENT_FOREGROUND),
        Preset("orange", "Orange", 0xffff963f.toInt(), ACCENT_FOREGROUND),
        Preset("amber", "Yellow", 0xfff4d64f.toInt(), ACCENT_FOREGROUND),
        Preset("green", "Green", 0xff43c98b.toInt(), ACCENT_FOREGROUND),
        Preset("blue", "Blue", 0xff159fe0.toInt(), ACCENT_FOREGROUND),
        Preset("indigo", "Indigo", 0xff8c91ff.toInt(), ACCENT_FOREGROUND),
        Preset("violet", "Violet", 0xffc17cff.toInt(), ACCENT_FOREGROUND)
    ).associateBy { it.id }

    val presets: List<Preset> = paletteById.values.toList()

    fun current(context: Context): Preset {
        val storedAccentId = context
            .getSharedPreferences(PREFERENCE_FILE, Context.MODE_PRIVATE)
            .getString(SELECTION_KEY, DEFAULT_ID)
        return paletteById[storedAccentId] ?: paletteById.getValue(DEFAULT_ID)
    }

    fun select(context: Context, id: String) {
        require(paletteById.containsKey(id))
        context.getSharedPreferences(PREFERENCE_FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(SELECTION_KEY, id)
            .apply()
    }
}
