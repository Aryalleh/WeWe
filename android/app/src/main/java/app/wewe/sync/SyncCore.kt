package app.wewe.sync

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/*
 * Pure sync logic, mirrored from public/sync-core.js so web and Android
 * clients behave identically. No Android dependencies, so it's unit-testable on the JVM.
 */

/** The room's shared timeline, as sent by the server. Positions in seconds, `at` in server ms. */
data class RoomState(
    val playing: Boolean,
    val position: Double,
    val at: Long,
    val rate: Double,
    val version: Int,
)

/** Expected movie position (seconds) at the given server time. */
fun expectedPosition(state: RoomState, serverNow: Long): Double {
    if (!state.playing) return state.position
    return state.position + max(0L, serverNow - state.at) / 1000.0 * state.rate
}

/**
 * Estimates offset = serverClock - localClock from NTP-style ping samples.
 * Uses the median offset among the fastest third of round trips.
 */
class ClockSync(private val maxSamples: Int = 30) {
    private data class Sample(val rtt: Long, val offset: Double)

    private val samples = ArrayDeque<Sample>()

    @Volatile var offset: Double = 0.0
        private set
    @Volatile var rtt: Long = Long.MAX_VALUE
        private set

    val calibrated: Boolean get() = synchronized(this) { samples.size >= 5 }

    @Synchronized
    fun addSample(t0: Long, ts: Long, t1: Long) {
        val r = t1 - t0
        if (r < 0) return
        samples.addLast(Sample(r, ts - (t0 + r / 2.0)))
        if (samples.size > maxSamples) samples.removeFirst()
        val best = samples.sortedBy { it.rtt }.take(max(1, ceil(samples.size / 3.0).toInt()))
        val offsets = best.map { it.offset }.sorted()
        offset = offsets[offsets.size / 2]
        rtt = best.first().rtt
    }

    fun serverNow(localNow: Long): Long = localNow + offset.toLong()
}

sealed class Correction {
    object Seek : Correction()
    data class Rate(val rate: Double, val nudging: Boolean) : Correction()
}

object SyncTuning {
    const val HARD_SEEK = 0.75
    const val DEAD_ZONE = 0.04
    const val MAX_NUDGE = 0.08
    const val CHUNK = 2 * 1024 * 1024
}

/** drift = local - expected (seconds). Positive means we're ahead. */
fun correction(drift: Double, baseRate: Double = 1.0): Correction {
    val a = abs(drift)
    if (a > SyncTuning.HARD_SEEK) return Correction.Seek
    if (a < SyncTuning.DEAD_ZONE) return Correction.Rate(baseRate, false)
    val nudge = min(SyncTuning.MAX_NUDGE, a * 0.5)
    return Correction.Rate(baseRate * if (drift > 0) 1 - nudge else 1 + nudge, true)
}

fun formatTime(seconds: Double): String {
    val s = if (seconds.isFinite() && seconds > 0) seconds.toLong() else 0L
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** Same normalisation as the web client. Returns null if too short, so the caller can generate one. */
fun normalizeRoomId(input: String): String? {
    val r = input.trim().lowercase().replace(Regex("[^a-z0-9-]"), "-").take(40)
    return if (r.length >= 3) r else null
}

fun randomRoomId(): String {
    val words = listOf("popcorn", "velvet", "reel", "matinee", "cinema", "starlit", "encore", "nacho", "sofa", "midnight")
    val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
    return words.random() + "-" + (1..5).map { chars.random() }.joinToString("")
}

/** Turns a user-entered server address into base http(s) URL and the WebSocket URL. */
object ServerUrl {
    private val localLike = Regex("""^(localhost|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|127\.|\d+\.\d+\.\d+\.\d+)""")

    fun base(input: String): String {
        var s = input.trim().trimEnd('/')
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = (if (localLike.containsMatchIn(s)) "http://" else "https://") + s
        }
        return s
    }

    fun webSocket(input: String): String {
        val b = base(input)
        return (if (b.startsWith("https://")) "wss://" + b.removePrefix("https://") else "ws://" + b.removePrefix("http://")) + "/ws"
    }

    fun invite(input: String, room: String): String = base(input) + "/r/" + room
}

/** A parsed invite link: which server and room to join. */
data class Invite(val server: String, val room: String)

/**
 * Parses invite links like `https://wewe.aryalleh.ir/r/movie-night` (or `?room=movie-night`).
 * Returns null for anything that isn't an invite.
 */
fun parseInvite(link: String): Invite? {
    val m = Regex("""^(https?)://([^/?#]+)(/[^?#]*)?(\?[^#]*)?""").find(link.trim()) ?: return null
    val (scheme, host, path, query) = m.destructured
    val raw = Regex("""^/r/([^/]+)""").find(path)?.groupValues?.get(1)
        ?: Regex("""[?&]room=([^&]+)""").find(query)?.groupValues?.get(1)
        ?: return null
    val room = normalizeRoomId(java.net.URLDecoder.decode(raw, "UTF-8")) ?: return null
    return Invite("$scheme://$host", room)
}

/**
 * File fingerprint compatible with the web client:
 * SHA-256( utf8(size) || first 2 MiB || last 2 MiB ).
 * [read] fills `buf` with bytes starting at absolute `position`.
 */
fun fingerprint(size: Long, read: (position: Long, buf: ByteArray) -> Unit): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(size.toString().toByteArray(Charsets.UTF_8))
    val headLen = min(SyncTuning.CHUNK.toLong(), size).toInt()
    val head = ByteArray(headLen).also { read(0, it) }
    md.update(head)
    val tailStart = max(0L, size - SyncTuning.CHUNK)
    val tail = ByteArray((size - tailStart).toInt()).also { read(tailStart, it) }
    md.update(tail)
    return md.digest().joinToString("") { "%02x".format(it) }
}
