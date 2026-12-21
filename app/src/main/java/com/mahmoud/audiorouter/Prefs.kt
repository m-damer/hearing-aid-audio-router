package com.mahmoud.audiorouter

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("router", Context.MODE_PRIVATE)

    /** Master switch: true = apply the two dropdown choices; false = media from the phone speaker, calls from the earpiece. */
    fun toHearing(c: Context) = sp(c).getBoolean("to_hearing", true)
    fun setToHearing(c: Context, v: Boolean) = sp(c).edit().putBoolean("to_hearing", v).apply()

    /** Nothing is applied automatically until the user acts once (the old wrong rules did harm). */
    fun armed(c: Context) = sp(c).getBoolean("armed", false)
    fun setArmed(c: Context, v: Boolean) = sp(c).edit().putBoolean("armed", v).apply()

    fun mediaKey(c: Context): String = sp(c).getString("media_key", Router.K_DEFAULT) ?: Router.K_DEFAULT
    fun callsKey(c: Context): String = sp(c).getString("calls_key", Router.K_HEARING) ?: Router.K_HEARING
    fun setMediaKey(c: Context, v: String) = sp(c).edit().putString("media_key", v).apply()
    fun setCallsKey(c: Context, v: String) = sp(c).edit().putString("calls_key", v).apply()

    private fun idKey(cat: Router.Category) = if (cat == Router.Category.MEDIA) "sid_media" else "sid_calls"
    private fun srcKey(cat: Router.Category) = if (cat == Router.Category.MEDIA) "src_media" else "src_calls"

    fun strategyId(c: Context, cat: Router.Category): Int = sp(c).getInt(idKey(cat), -1)
    fun strategySource(c: Context, cat: Router.Category): String = sp(c).getString(srcKey(cat), "") ?: ""
    fun setStrategy(c: Context, cat: Router.Category, id: Int, source: String) {
        sp(c).edit().putInt(idKey(cat), id).putString(srcKey(cat), source).apply()
    }

    /** Volume (0-100 %) set when the hearing aid connects, so it never starts too loud. */
    fun volumeEnabled(c: Context) = sp(c).getBoolean("vol_enabled", true)
    fun setVolumeEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("vol_enabled", v).apply()
    fun startVolume(c: Context) = sp(c).getInt("vol_start", 50)
    fun setStartVolume(c: Context, v: Int) = sp(c).edit().putInt("vol_start", v.coerceIn(0, 100)).apply()

    /** Read-only GitHub token used to fetch updates from the private repository. */
    fun token(c: Context): String = sp(c).getString("gh_token", "") ?: ""
    fun setToken(c: Context, v: String) = sp(c).edit().putString("gh_token", v.trim()).apply()

    /** The last apply result, so the diagnostics report can include it. */
    fun lastLog(c: Context): String = sp(c).getString("last_log", "") ?: ""
    fun setLastLog(c: Context, v: String) = sp(c).edit().putString("last_log", v).apply()
}
