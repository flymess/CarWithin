/*
 * Internal PXC tuning that is not user-facing: the CarLife source size and the encoder
 * bitrate. The encoder canvas itself always comes from the dashboard handshake, so there
 * is no projection-area configuration here.
 */
package com.example.carwithin

import android.content.Context

internal object PxcSettings {
    const val PREFS = "voge_pxc"
    const val KEY_SOURCE_WIDTH = "pxc_source_width"
    const val KEY_SOURCE_HEIGHT = "pxc_source_height"
    const val KEY_BITRATE = "pxc_bitrate"

    const val DEFAULT_SOURCE_WIDTH = 800
    const val DEFAULT_SOURCE_HEIGHT = 480
    const val DEFAULT_BITRATE = 4_500_000
    const val MIN_BITRATE = 2_000_000
    const val MAX_BITRATE = 5_000_000

    fun sourceWidth(context: Context): Int =
        int(context, KEY_SOURCE_WIDTH, DEFAULT_SOURCE_WIDTH).coerceIn(320, 1920)

    fun sourceHeight(context: Context): Int =
        int(context, KEY_SOURCE_HEIGHT, DEFAULT_SOURCE_HEIGHT).coerceIn(240, 1080)

    fun bitrate(context: Context): Int =
        int(context, KEY_BITRATE, DEFAULT_BITRATE).coerceIn(MIN_BITRATE, MAX_BITRATE)

    private fun int(context: Context, key: String, fallback: Int): Int = try {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(key, fallback)
    } catch (_: Exception) {
        fallback
    }
}
