package com.zerointerrupt.clicker.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RawMacroCodecTest {

    private fun sampleRawMacroJson(): String {
        val s1 = JSONObject().apply {
            put("id", 7)
            put("downMs", 500L)
            put("upMs", 700L)
            put("points", JSONArray().apply {
                put(JSONObject().put("t", 500L).put("x", 100.0).put("y", 200.0))
                // Duplicate coordinate should be deduplicated in buildPlaybackPlan
                put(JSONObject().put("t", 550L).put("x", 100.0).put("y", 200.0))
                put(JSONObject().put("t", 620L).put("x", 540.0).put("y", 600.0))
                put(JSONObject().put("t", 700L).put("x", 1079.0).put("y", 1199.0))
            })
        }
        val s2 = JSONObject().apply {
            put("id", 9)
            put("downMs", 600L)
            put("upMs", 602L) // shorter than 8ms -> clamped to downMs + 8
            put("points", JSONArray().apply {
                put(JSONObject().put("t", 600L).put("x", 540.0).put("y", 1200.0))
            })
        }
        return JSONObject().apply {
            put("screenW", 1080)
            put("screenH", 2400)
            put("strokes", JSONArray().put(s1).put(s2))
        }.toString()
    }

    @Test
    fun normalizeRawJson_shiftsTimelineToZeroAndRenumbersIds() {
        val normalized = RawMacroCodec.normalizeRawJson(sampleRawMacroJson(), 1080, 2400)
        assertTrue(normalized.isNotBlank())

        val root = JSONObject(normalized)
        assertEquals(1080, root.getInt("screenW"))
        assertEquals(2400, root.getInt("screenH"))
        val strokes = root.getJSONArray("strokes")
        assertEquals(2, strokes.length())

        val first = strokes.getJSONObject(0)
        assertEquals(1, first.getInt("id"))
        assertEquals(0L, first.getLong("downMs"))
        assertEquals(200L, first.getLong("upMs"))

        val second = strokes.getJSONObject(1)
        assertEquals(2, second.getInt("id"))
        assertEquals(100L, second.getLong("downMs"))
        assertEquals(108L, second.getLong("upMs"))
    }

    @Test
    fun normalizeRawJson_returnsEmptyForBlankOrMalformedJson() {
        assertEquals("", RawMacroCodec.normalizeRawJson("", 1080, 2400))
        assertEquals("", RawMacroCodec.normalizeRawJson("{bad", 1080, 2400))
        assertEquals("", RawMacroCodec.normalizeRawJson("""{"strokes":[]}""", 1080, 2400))
    }

    @Test
    fun summarize_countsStrokesPointsAndTotalDuration() {
        val normalized = RawMacroCodec.normalizeRawJson(sampleRawMacroJson(), 1080, 2400)
        val summary = RawMacroCodec.summarize(normalized)
        assertNotNull(summary)
        summary!!
        assertEquals(2, summary.strokeCount)
        assertEquals(5, summary.pointCount)
        assertEquals(200L, summary.totalDurationMs)
        assertEquals(1080, summary.screenW)
        assertEquals(2400, summary.screenH)
        assertNull(RawMacroCodec.summarize(""))
    }

    @Test
    fun buildPlaybackPlan_ordersInterleavedMultiFingerEventsAndDeduplicatesMoves() {
        val normalized = RawMacroCodec.normalizeRawJson(sampleRawMacroJson(), 1080, 2400)
        val plan = RawMacroCodec.buildPlaybackPlan(normalized)
        assertNotNull(plan)
        plan!!

        assertEquals(200L, plan.totalDurationMs)
        // Finger 1: DOWN(0), MOVE(120), MOVE(200), UP(200) -> 4 events (t=50 duplicate skipped)
        // Finger 2: DOWN(100), UP(108) -> 2 events
        assertEquals(6, plan.timesMs.size)

        // Timestamps must be non-decreasing
        for (i in 1 until plan.timesMs.size) {
            assertTrue("Event timestamps must be sorted", plan.timesMs[i] >= plan.timesMs[i - 1])
        }

        // First event is Finger 1 DOWN at t=0
        assertEquals(0L, plan.timesMs[0])
        assertEquals(1, plan.fingerIds[0])
        assertEquals(RawMacroCodec.EVENT_DOWN, plan.eventKinds[0])

        // Second event is Finger 2 DOWN at t=100
        assertEquals(100L, plan.timesMs[1])
        assertEquals(2, plan.fingerIds[1])
        assertEquals(RawMacroCodec.EVENT_DOWN, plan.eventKinds[1])

        // Third event is Finger 2 UP at t=108
        assertEquals(108L, plan.timesMs[2])
        assertEquals(2, plan.fingerIds[2])
        assertEquals(RawMacroCodec.EVENT_UP, plan.eventKinds[2])

        // Final two events at t=200: MOVE precedes UP
        assertEquals(200L, plan.timesMs[4])
        assertEquals(RawMacroCodec.EVENT_MOVE, plan.eventKinds[4])
        assertEquals(200L, plan.timesMs[5])
        assertEquals(RawMacroCodec.EVENT_UP, plan.eventKinds[5])
        assertEquals(1f, plan.normXs[5], 1e-4f)
    }

    @Test
    fun extractNormalizedPolylines_downsamplesLongStrokeAndKeepsEndpoint() {
        val pts = JSONArray()
        for (i in 0..180) {
            pts.put(JSONObject().put("t", i * 5L).put("x", (i * 5).toDouble()).put("y", 1200.0))
        }
        val json = JSONObject().apply {
            put("screenW", 1001)
            put("screenH", 2001)
            put("strokes", JSONArray().put(
                JSONObject().put("id", 1).put("downMs", 0L).put("upMs", 900L).put("points", pts)
            ))
        }.toString()

        val polylines = RawMacroCodec.extractNormalizedPolylines(json)
        assertEquals(1, polylines.size)
        val line = polylines[0]
        assertTrue(line.size <= 65)
        assertEquals(0f, line.first().first, 1e-4f)
        assertEquals(0.9f, line.last().first, 1e-3f)
        assertEquals(0.6f, line.last().second, 1e-3f)
    }

    @Test
    fun transformRawJson_appliesSpeedAndPreservesOrTrimsEdgeBlanks() {
        val withBlanks = JSONObject().apply {
            put("screenW", 1080)
            put("screenH", 2400)
            put("leadBlankMs", 400L)
            put("tailBlankMs", 600L)
            put("strokes", JSONArray().put(
                JSONObject().apply {
                    put("id", 1)
                    put("downMs", 0L)
                    put("upMs", 200L)
                    put("points", JSONArray().apply {
                        put(JSONObject().put("t", 0L).put("x", 100.0).put("y", 200.0))
                        put(JSONObject().put("t", 200L).put("x", 600.0).put("y", 200.0))
                    })
                }
            ))
        }.toString()

        // Trimmed + 2x speed: down=0, up=100, totalDurationMs=100
        val trimmedFast = RawMacroCodec.transformRawJson(withBlanks, speedMultiplier = 2.0f, trimEdgeBlank = true)
        val trimmedPlan = RawMacroCodec.buildPlaybackPlan(trimmedFast)!!
        assertEquals(0L, trimmedPlan.timesMs.first())
        assertEquals(100L, trimmedPlan.totalDurationMs)

        // Untrimmed + 2x speed: leadShift=200, stroke 200..300, tailPad=300 -> totalCycleMs=600
        val untrimmedFast = RawMacroCodec.transformRawJson(withBlanks, speedMultiplier = 2.0f, trimEdgeBlank = false)
        val untrimmedPlan = RawMacroCodec.buildPlaybackPlan(untrimmedFast)!!
        assertEquals(200L, untrimmedPlan.timesMs.first())
        assertEquals(600L, untrimmedPlan.totalDurationMs)
    }

    @Test
    fun buildPlaybackPlan_scalesNonDestructivelyBySpeedMultiplier() {
        val normalized = RawMacroCodec.normalizeRawJson(sampleRawMacroJson(), 1080, 2400)
        val plan1x = RawMacroCodec.buildPlaybackPlan(normalized, speedMultiplier = 1.0f)!!
        val plan2x = RawMacroCodec.buildPlaybackPlan(normalized, speedMultiplier = 2.0f)!!
        val planHalf = RawMacroCodec.buildPlaybackPlan(normalized, speedMultiplier = 0.5f)!!

        assertEquals(200L, plan1x.totalDurationMs)
        assertEquals(100L, plan2x.totalDurationMs)
        assertEquals(400L, planHalf.totalDurationMs)
        assertEquals(50L, plan2x.timesMs[1])
        assertEquals(200L, planHalf.timesMs[1])
    }
}
