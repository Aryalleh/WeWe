// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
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

    @Test
    fun durationRuleIgnoresCodecAndQuality() {
        assertTrue(durationsMatch(6000.0, 6000.0))
        assertTrue(durationsMatch(6000.0, 6005.0))
        assertTrue(durationsMatch(6000.0, 5995.0))
        assertTrue(!durationsMatch(6000.0, 6005.5))
        assertTrue(!durationsMatch(6000.0, 5700.0))
        assertTrue(durationsMatch(0.0, 5700.0)) // my length unknown yet
    }

    @Test
    fun listsOnlyMismatchedOthers() {
        fun m(id: String, d: Double?) = Member(id, id, d?.let { FileInfo("f", 1, it) }, false, true)
        val list = listOf(m("me", 6000.0), m("a", 6003.0), m("b", 5400.0), m("c", null))
        assertEquals(listOf("b"), lengthMismatches(6000.0, list, "me").map { it.id })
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
