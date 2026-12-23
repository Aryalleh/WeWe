// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
package app.wewe

import android.content.Context
import android.net.Uri

/** Small wrapper around SharedPreferences: join settings and resume positions. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("wewe", Context.MODE_PRIVATE)

    var name: String
        get() = sp.getString("name", "") ?: ""
        set(v) = sp.edit().putString("name", v).apply()

    var server: String
        get() = sp.getString("server", "") ?: ""
        set(v) = sp.edit().putString("server", v).apply()

    var lastRoom: String
        get() = sp.getString("room", "") ?: ""
        set(v) = sp.edit().putString("room", v).apply()

    /** Volumes on top of the phone's own: the movie's from 0 to 1, voices up to 3 (boosted). */
    var movieVolume: Float
        get() = sp.getFloat("movieVolume", 1f)
        set(v) = sp.edit().putFloat("movieVolume", v).apply()

    var voiceVolume: Float
        get() = sp.getFloat("voiceVolume", 1f)
        set(v) = sp.edit().putFloat("voiceVolume", v).apply()

    /** Lower the movie while someone talks. */
    var dipMovie: Boolean
        get() = sp.getBoolean("dipMovie", true)
        set(v) = sp.edit().putBoolean("dipMovie", v).apply()

    var noiseCancelling: Boolean
        get() = sp.getBoolean("noiseCancelling", true)
        set(v) = sp.edit().putBoolean("noiseCancelling", v).apply()

    fun resumePosition(uri: Uri): Long = sp.getLong("pos:$uri", 0L)

    /** Stored as a fraction (0..1000) too so the library can draw progress bars. */
    fun saveResume(uri: Uri, positionMs: Long, durationMs: Long) {
        val e = sp.edit()
        if (durationMs > 0 && (positionMs < 5_000 || durationMs - positionMs < 10_000)) {
            e.remove("pos:$uri").remove("frac:$uri") // barely started or finished
        } else {
            e.putLong("pos:$uri", positionMs)
            if (durationMs > 0) e.putInt("frac:$uri", (positionMs * 1000 / durationMs).toInt())
        }
        e.apply()
    }

    fun progress(uri: Uri): Int = sp.getInt("frac:$uri", 0)
}
