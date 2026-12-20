package com.mochyy.mochymusic.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DjTalkScriptTest {
    @Test
    fun `depth levels map both ways and unknown falls back to middle`() {
        assertEquals(1, DjTalkDepth.INTRO.level)
        assertEquals(2, DjTalkDepth.BOOKENDS.level)
        assertEquals(3, DjTalkDepth.MIDDLE.level)
        assertEquals(4, DjTalkDepth.THROUGHOUT.level)
        for (depth in DjTalkDepth.entries) {
            assertEquals(depth, DjTalkDepth.of(depth.level))
        }
        assertEquals(DjTalkDepth.MIDDLE, DjTalkDepth.of(99))
        assertEquals(DjTalkDepth.MIDDLE, DjTalkDepth.of(0))
    }

    @Test
    fun `all moments begin with the intro and extras grow with depth`() {
        assertEquals(listOf(DjMomentKind.INTRO), DjTalkDepth.INTRO.allMoments.map { it.kind })
        assertEquals(
            listOf(DjMomentKind.INTRO, DjMomentKind.OUTRO),
            DjTalkDepth.BOOKENDS.allMoments.map { it.kind },
        )
        assertEquals(
            listOf(DjMomentKind.INTRO, DjMomentKind.MID, DjMomentKind.OUTRO),
            DjTalkDepth.MIDDLE.allMoments.map { it.kind },
        )
        assertEquals(
            listOf(DjMomentKind.INTRO, DjMomentKind.MID, DjMomentKind.LATE, DjMomentKind.OUTRO),
            DjTalkDepth.THROUGHOUT.allMoments.map { it.kind },
        )
        assertEquals(0.06f, DjTalkDepth.INTRO.allMoments.first().fraction, 1e-6f)
    }

    @Test
    fun `short songs and negative positions never fire extra moments`() {
        assertTrue(dueDjMoments(DjTalkDepth.THROUGHOUT, 44_999L, 44_000L, emptySet()).isEmpty())
        assertTrue(dueDjMoments(DjTalkDepth.THROUGHOUT, 200_000L, -1L, emptySet()).isEmpty())
        // exactly 45 seconds is allowed
        assertEquals(
            listOf(DjMomentKind.OUTRO),
            dueDjMoments(DjTalkDepth.BOOKENDS, 45_000L, 45_000L, emptySet()),
        )
    }

    @Test
    fun `due moments respect progress thresholds and already fired moments`() {
        val duration = 200_000L
        // intro depth has no extra lines
        assertTrue(dueDjMoments(DjTalkDepth.INTRO, duration, 199_000L, emptySet()).isEmpty())

        // throughout: 0.28 mid, 0.62 late, 0.88 outro
        assertTrue(dueDjMoments(DjTalkDepth.THROUGHOUT, duration, 50_000L, emptySet()).isEmpty())
        assertEquals(
            listOf(DjMomentKind.MID),
            dueDjMoments(DjTalkDepth.THROUGHOUT, duration, 56_000L, emptySet()),
        )
        assertEquals(
            listOf(DjMomentKind.LATE),
            dueDjMoments(DjTalkDepth.THROUGHOUT, duration, 124_000L, setOf(DjMomentKind.MID)),
        )
        assertEquals(
            listOf(DjMomentKind.MID, DjMomentKind.LATE, DjMomentKind.OUTRO),
            dueDjMoments(DjTalkDepth.THROUGHOUT, duration, 190_000L, emptySet()),
        )
        assertTrue(
            dueDjMoments(
                DjTalkDepth.THROUGHOUT,
                duration,
                190_000L,
                setOf(DjMomentKind.MID, DjMomentKind.LATE, DjMomentKind.OUTRO),
            ).isEmpty(),
        )
        // progress past the end is clamped instead of overflowing
        assertEquals(
            listOf(DjMomentKind.MID, DjMomentKind.LATE, DjMomentKind.OUTRO),
            dueDjMoments(DjTalkDepth.THROUGHOUT, duration, 999_999L, emptySet()),
        )
    }

    @Test
    fun `persona moment lines name the song for every kind and persona`() {
        for (persona in DjPersona.entries) {
            for (kind in DjMomentKind.entries) {
                val line = persona.momentLine(
                    kind = kind,
                    title = "Nắng Ấm",
                    artist = "Mây",
                    bpm = 92,
                    nextTitle = "Mưa Rơi",
                )
                assertTrue("$persona/$kind produced a blank line", line.isNotBlank())
                if (kind != DjMomentKind.INTRO) {
                    assertTrue(line.contains("Nắng Ấm"))
                }
            }
        }
    }

    @Test
    fun `moment lines handle missing artist and next title`() {
        for (persona in DjPersona.entries) {
            val mid = persona.momentLine(DjMomentKind.MID, "Chỉ Có Tên", "", bpm = null)
            assertTrue(mid.isNotBlank())
            val outroWithoutNext = persona.momentLine(DjMomentKind.OUTRO, "Chỉ Có Tên", "", null, null)
            assertTrue(outroWithoutNext.isNotBlank())
            val outroBlankNext = persona.momentLine(DjMomentKind.OUTRO, "Chỉ Có Tên", "", null, "  ")
            assertEquals(outroWithoutNext, outroBlankNext)
            val outroWithNext = persona.momentLine(DjMomentKind.OUTRO, "Tên", "Ca sĩ", null, "Bài Sau")
            assertTrue(outroWithNext.contains("Bài Sau"))
            assertTrue(mid.contains("Chỉ Có Tên"))
        }
    }

    @Test
    fun `long mixes use two minute check-ins at throughout depth instead of hour fractions`() {
        val threeHours = 3 * 60 * 60_000L
        // the old fractional path would wait until 28% (over 50 minutes) for the first extra line
        assertTrue(dueDjMoments(DjTalkDepth.THROUGHOUT, threeHours, 120_000L, emptySet()).isEmpty())
        // long-mix cadence: next boundary after position (service fires when position >= nextLongAt)
        assertEquals(120_000L, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, threeHours, 0L, 120_000L))
        assertEquals(120_000L, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, threeHours, 119_999L, 120_000L))
        assertEquals(240_000L, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, threeHours, 120_000L, 120_000L))
        assertEquals(720_000L, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, threeHours, 600_000L, 120_000L))
        assertEquals(120_000L, LongTrackIntervalMs)
        assertEquals(480_000L, LongTrackThresholdMs)
    }

    @Test
    fun `long mix cadence only applies to throughout depth on tracks over eight minutes`() {
        val eightMinutes = 8 * 60_000L
        // exactly the threshold counts as long; one millisecond under keeps the fractional schedule
        assertEquals(240_000L, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, eightMinutes, 120_000L, 120_000L))
        assertEquals(null, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, eightMinutes - 1L, 120_000L, 120_000L))
        // lighter depths still use their own moments
        assertEquals(null, dueLongTrackCheckIn(DjTalkDepth.BOOKENDS, eightMinutes, 120_000L, 120_000L))
        assertEquals(null, dueLongTrackCheckIn(DjTalkDepth.MIDDLE, eightMinutes, 120_000L, 120_000L))
        assertEquals(null, dueLongTrackCheckIn(DjTalkDepth.INTRO, eightMinutes, 120_000L, 120_000L))
        // negative position never triggers
        assertEquals(null, dueLongTrackCheckIn(DjTalkDepth.THROUGHOUT, eightMinutes, -1L, 120_000L))
    }

    @Test
    fun `preview line is non-empty vietnamese copy`() {
        assertTrue(DjPreviewLine.isNotBlank())
        assertTrue(DjPreviewLine.contains("giọng"))
    }
}
