package app.wewe.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SyncCoreTest {

    @Test
    fun clockSyncRecoversOffsetFromNoisySamples() {
        val trueOffset = 5000L
        val c = ClockSync()
        var local = 0L
        for (i in 0 until 30) {
            val up = 20L + (i % 7) * 40
            val down = 20L + ((i * 3) % 5) * 30
            c.addSample(local, local + up + trueOffset, local + up + down)
            local += 1000
        }
        assertTrue(c.calibrated)
        assertTrue("offset ${c.offset}", abs(c.offset - trueOffset) <= 15)
        assertEquals(40L, c.rtt)
    }

    @Test
    fun expectedPositionFollowsTimeline() {
        val st = RoomState(playing = true, position = 10.0, at = 1000, rate = 1.0, version = 1)
        assertEquals(10.0, expectedPosition(st, 500), 1e-9)
        assertEquals(12.0, expectedPosition(st, 3000), 1e-9)
        assertEquals(14.0, expectedPosition(st.copy(rate = 2.0), 3000), 1e-9)
        assertEquals(10.0, expectedPosition(st.copy(playing = false), 99999), 1e-9)
    }

    @Test
    fun correctionModes() {
        assertEquals(Correction.Rate(1.0, false), correction(0.01))
        val ahead = correction(0.2) as Correction.Rate
        assertTrue(ahead.nudging && ahead.rate < 1.0)
        val behind = correction(-0.2) as Correction.Rate
        assertTrue(behind.rate > 1.0 && behind.rate <= 1.08 + 1e-9)
        assertEquals(Correction.Seek, correction(2.0))
        assertEquals(Correction.Seek, correction(-2.0))
    }

    @Test
    fun formatsTime() {
        assertEquals("0:00", formatTime(0.0))
        assertEquals("1:05", formatTime(65.0))
        assertEquals("1:02:05", formatTime(3725.0))
        assertEquals("0:00", formatTime(Double.NaN))
    }

    @Test
    fun roomIdsAndUrls() {
        assertEquals("movie-night", normalizeRoomId(" Movie Night "))
        assertNull(normalizeRoomId("ab"))
        assertTrue(randomRoomId().matches(Regex("[a-z]+-[a-z0-9]{5}")))
        assertEquals("wss://wewe.example.com/ws", ServerUrl.webSocket("wewe.example.com/"))
        assertEquals("ws://192.168.1.20:3000/ws", ServerUrl.webSocket("192.168.1.20:3000"))
        assertEquals("ws://10.0.2.2:3000/ws", ServerUrl.webSocket("http://10.0.2.2:3000"))
        assertEquals("https://a.b/r/room", ServerUrl.invite("https://a.b", "room"))
        assertEquals("wss://wewe.aryalleh.ir:8443/ws", ServerUrl.webSocket("https://wewe.aryalleh.ir:8443"))
        assertEquals("wss://wewe.aryalleh.ir:8443/ws", ServerUrl.webSocket("wewe.aryalleh.ir:8443"))
        assertEquals("https://wewe.aryalleh.ir:8443/r/sofa", ServerUrl.invite("wewe.aryalleh.ir:8443", "sofa"))
    }

    /** Reference values computed with the web client's algorithm (see public/app.js). */
    @Test
    fun fingerprintMatchesWebClient() {
        val big = ByteArray(5 * 1024 * 1024 + 123) { i -> ((i * 31 + 7) and 255).toByte() }
        val small = "hello wewe".toByteArray()
        fun fp(data: ByteArray) = fingerprint(data.size.toLong()) { pos, buf ->
            System.arraycopy(data, pos.toInt(), buf, 0, buf.size)
        }
        assertEquals("e566691afeca354c362bcbac551d5932f44ff4e0f083c094020614acad58d432", fp(big))
        assertEquals("e9a7c004d944c0f78626e1d1aa32d47992217accb33eeecf91dda7cf5c0029e5", fp(small))
    }

    @Test
    fun parsesInviteLinks() {
        assertEquals(Invite("https://wewe.aryalleh.ir", "movie-night"), parseInvite("https://wewe.aryalleh.ir/r/movie-night"))
        assertEquals(Invite("https://wewe.aryalleh.ir", "popcorn-ab12c"), parseInvite("https://wewe.aryalleh.ir/r/Popcorn-AB12C?x=1"))
        assertEquals(Invite("http://192.168.1.5:3000", "sofa"), parseInvite("http://192.168.1.5:3000/?room=sofa"))
        assertEquals(Invite("https://wewe.aryalleh.ir:8443", "movie-night"), parseInvite("https://wewe.aryalleh.ir:8443/r/movie-night")) // other ports still work
        assertNull(parseInvite("https://wewe.aryalleh.ir/"))
        assertNull(parseInvite("https://wewe.aryalleh.ir/r/x"))
        assertNull(parseInvite("not a link"))
    }
}
