package com.sithux24.handcontrol

import android.content.Context

/** Snapshot of every user setting, read once per frame. */
data class Cfg(
    val speed: Int,            // 0..100  higher = smaller hand movement needed
    val smoothing: Int,        // 0..100  higher = steadier but slower cursor
    val holdMs: Int,           // how long to hold Home / Back / Menu gestures
    val invertScroll: Boolean,
    val showLabels: Boolean,
    val cursorDp: Int
)

object Prefs {
    private const val NAME = "hand_control"

    const val KEY_SPEED = "speed"
    const val KEY_SMOOTH = "smoothing"
    const val KEY_HOLD = "hold_ms"
    const val KEY_INVERT = "invert_scroll"
    const val KEY_LABELS = "show_labels"
    const val KEY_CURSOR = "cursor_dp"

    private fun sp(c: Context) =
        c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getInt(c: Context, key: String, def: Int): Int = sp(c).getInt(key, def)
    fun putInt(c: Context, key: String, v: Int) = sp(c).edit().putInt(key, v).apply()
    fun getBool(c: Context, key: String, def: Boolean): Boolean = sp(c).getBoolean(key, def)
    fun putBool(c: Context, key: String, v: Boolean) = sp(c).edit().putBoolean(key, v).apply()

    fun load(c: Context): Cfg {
        val p = sp(c)
        return Cfg(
            speed = p.getInt(KEY_SPEED, 50),
            smoothing = p.getInt(KEY_SMOOTH, 50),
            holdMs = p.getInt(KEY_HOLD, 800),
            invertScroll = p.getBoolean(KEY_INVERT, false),
            showLabels = p.getBoolean(KEY_LABELS, true),
            cursorDp = p.getInt(KEY_CURSOR, 22)
        )
    }
}
