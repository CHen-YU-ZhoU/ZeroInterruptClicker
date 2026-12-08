package com.zerointerrupt.clicker.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroCompilerTest {

    private fun buildRawJson(
        screenW: Int = 1080,
        screenH: Int = 2400,
        strokes: List<JSONObject>
    ): String = JSONObject().apply {
        put("screenW", screenW)
        put("screenH", screenH)
        put("strokes", JSONArray(strokes))
    }.toString()

    private fun strokeObj(
        id: Int,
        downMs: Long,
        upMs: Long,
        points: List<Triple<Long, Float, Float>>
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("downMs", downMs)
        put("upMs", upMs)
        put("points", JSONArray().apply {
            for ((t, x, y) in points) {
                put(JSONObject().apply {
                    put("t", t)
                    put("x", x.toDouble())
                    put("y", y.toDouble())
                })
            }
        })
    }

    @Test
    fun compileFromJson_returnsNullForBlankOrInvalidInput() {
        assertNull(MacroCompiler.compileFromJson("", emptyList(), 1080, 2400))
        assertNull(MacroCompiler.compileFromJson("{not-json", emptyList(), 1080, 2400))
        assertNull(MacroCompiler.compileFromJson("""{"screenW":1080,"screenH":2400,"strokes":[]}""", emptyList(), 1080, 2400))
    }

    @Test
    fun compileFromJson_simplifiesStraightLineToSingleSwipeViaRdp() {
        // Dense collinear stroke from (100, 500) to (900, 500) at constant speed
        val pts = (0..20).map { i ->
            val t = i * 20L
            val x = 100f + i * 40f
            Triple(t, x, 500f)
        }
        val raw = buildRawJson(strokes = listOf(strokeObj(1, 0L, 400L, pts)))
        val plan = MacroCompiler.compileFromJson(raw, emptyList(), 1080, 2400)

        assertNotNull(plan)
        plan!!
        assertEquals(ExecutionMode.SEQUENTIAL, plan.mainPreset.executionMode)
        assertTrue(plan.subPresets.isEmpty())
        assertEquals(1, plan.mainPreset.targets.size)
        val swipe = plan.mainPreset.targets.first()
        assertEquals(ActionType.SWIPE, swipe.actionType)
        assertEquals(100f, swipe.x, 1f)
        assertEquals(500f, swipe.y, 1f)
        assertEquals(900f, swipe.endX, 1f)
        assertEquals(500f, swipe.endY, 1f)
        assertEquals(400L, swipe.swipeDurationMs)
    }

    @Test
    fun compileFromJson_preservesSharpCornerWithSpatioTemporalRdp() {
        // L-shaped swipe: (100, 200) -> (500, 200) at t=200ms -> (500, 800) at t=400ms
        val pts = listOf(
            Triple(0L, 100f, 200f),
            Triple(100L, 300f, 200f),
            Triple(200L, 500f, 200f),
            Triple(300L, 500f, 500f),
            Triple(400L, 500f, 800f)
        )
        val raw = buildRawJson(strokes = listOf(strokeObj(1, 0L, 400L, pts)))
        val plan = MacroCompiler.compileFromJson(raw, emptyList(), 1080, 2400)

        assertNotNull(plan)
        plan!!
        assertEquals(2, plan.mainPreset.targets.size)
        val seg1 = plan.mainPreset.targets[0]
        val seg2 = plan.mainPreset.targets[1]
        assertEquals(ActionType.SWIPE, seg1.actionType)
        assertEquals(ActionType.SWIPE, seg2.actionType)
        // Corner vertex (500, 200) preserved and segments stitched seamlessly with 0ms gap
        assertEquals(500f, seg1.endX, 1f)
        assertEquals(200f, seg1.endY, 1f)
        assertEquals(500f, seg2.x, 1f)
        assertEquals(200f, seg2.y, 1f)
        assertEquals(0L, seg1.intervalMs)
        assertEquals(500f, seg2.endX, 1f)
        assertEquals(800f, seg2.endY, 1f)
    }

    @Test
    fun compileFromJson_splitsOverlappingMultiFingerIntoConcurrentSubPresetWithSeamlessHandoff() {
        // Finger 1 holds continuously at (200, 1200) from 0ms..900ms
        // Finger 2 holds at (800, 1200) from 300ms..600ms
        // Expected slices:
        //   [0..300]   Single HOLD F1 (gap=0 -> seamless handoff into slice 2)
        //   [300..600] SUB_PRESET (F1 + F2) (gap=0 -> seamless handoff into slice 3)
        //   [600..900] Single HOLD F1 (tail gap defaults to 120ms)
        val f1 = strokeObj(1, 0L, 900L, listOf(Triple(0L, 200f, 1200f), Triple(900L, 200f, 1200f)))
        val f2 = strokeObj(2, 300L, 600L, listOf(Triple(300L, 800f, 1200f), Triple(600L, 800f, 1200f)))
        val raw = buildRawJson(strokes = listOf(f1, f2))

        val plan = MacroCompiler.compileFromJson(raw, emptyList(), 1080, 2400)
        assertNotNull(plan)
        plan!!

        assertEquals(1, plan.subPresets.size)
        val sub = plan.subPresets[0]
        assertEquals(ExecutionMode.CONCURRENT, sub.executionMode)
        assertTrue(sub.isFrozen)
        assertEquals(2, sub.targets.size)

        assertEquals(3, plan.mainPreset.targets.size)
        val s0 = plan.mainPreset.targets[0]
        val s1 = plan.mainPreset.targets[1]
        val s2 = plan.mainPreset.targets[2]

        assertEquals(ActionType.HOLD, s0.actionType)
        assertEquals(0L, s0.intervalMs)
        assertEquals(ActionType.SUB_PRESET, s1.actionType)
        assertEquals(sub.id, s1.refPresetId)
        assertEquals(300L, s1.subDurationMs)
        assertEquals(0L, s1.intervalMs)
        assertEquals(ActionType.HOLD, s2.actionType)
        assertTrue("Expected continuous holds merged across seamless slices", plan.mergedContinuousHolds >= 1)

        val seamlessIds = ClickConfigStore.findSeamlessMergeStepIds(
            presets = plan.subPresets + plan.mainPreset,
            activePreset = plan.mainPreset,
            screenW = 1080,
            screenH = 2400
        )
        assertTrue(seamlessIds.contains(s0.id))
        assertTrue(seamlessIds.contains(s1.id))
    }

    @Test
    fun compileFromJson_foldsUniformSequentialRepeatsAtSameSpot() {
        // 3 uniform taps at (540, 1000): 40ms press, 100ms gap
        val strokes = listOf(
            strokeObj(1, 0L, 40L, listOf(Triple(0L, 540f, 1000f), Triple(40L, 540f, 1000f))),
            strokeObj(2, 140L, 180L, listOf(Triple(140L, 542f, 1001f), Triple(180L, 542f, 1001f))),
            strokeObj(3, 280L, 320L, listOf(Triple(280L, 539f, 999f), Triple(320L, 539f, 999f)))
        )
        val raw = buildRawJson(strokes = strokes)
        val plan = MacroCompiler.compileFromJson(raw, emptyList(), 1080, 2400)

        assertNotNull(plan)
        plan!!
        assertEquals(1, plan.mainPreset.targets.size)
        val folded = plan.mainPreset.targets[0]
        assertEquals(ActionType.HOLD, folded.actionType)
        assertEquals(3, folded.repeatCount)
        assertEquals(40L, folded.pressDurationMs)
    }

    @Test
    fun compiledPlan_withCustomMainNameAndLoopCountUpdatesNamesAndClamps() {
        val f1 = strokeObj(1, 0L, 500L, listOf(Triple(0L, 200f, 800f), Triple(500L, 200f, 800f)))
        val f2 = strokeObj(2, 100L, 400L, listOf(Triple(100L, 700f, 800f), Triple(400L, 700f, 800f)))
        val raw = buildRawJson(strokes = listOf(f1, f2))
        val plan = MacroCompiler.compileFromJson(raw, emptyList(), 1080, 2400)!!

        val renamed = plan.withCustomMainName("  连招A  ").withLoopCount(5)
        assertEquals("连招A", renamed.mainPreset.name)
        assertFalse(renamed.mainPreset.isFrozen)
        assertEquals(5, renamed.mainPreset.presetLoopCount)
        assertEquals("连招A.1", renamed.subPresets.first().name)
        assertTrue(renamed.subPresets.first().isFrozen)
    }

    @Test
    fun compileFromJson_appliesSpeedMultiplierAndTailBlankTrimming() {
        val raw = JSONObject().apply {
            put("screenW", 1080)
            put("screenH", 2400)
            put("leadBlankMs", 500L)
            put("tailBlankMs", 800L)
            put("strokes", JSONArray().put(
                strokeObj(1, 0L, 400L, listOf(Triple(0L, 100f, 500f), Triple(400L, 900f, 500f)))
            ))
        }.toString()

        // 2x speed with trimEdgeBlank = true -> swipe duration halves from 400ms to 200ms
        val fastTrimmed = MacroCompiler.compileFromJson(
            rawJson = raw,
            existingPresets = emptyList(),
            fallbackScreenW = 1080,
            fallbackScreenH = 2400,
            speedMultiplier = 2.0f,
            trimEdgeBlank = true
        )!!
        assertEquals(200L, fastTrimmed.mainPreset.targets.first().swipeDurationMs)

        // 2x speed with trimEdgeBlank = false -> preserves 800ms / 2 = 400ms tail gap
        val fastUntrimmed = MacroCompiler.compileFromJson(
            rawJson = raw,
            existingPresets = emptyList(),
            fallbackScreenW = 1080,
            fallbackScreenH = 2400,
            speedMultiplier = 2.0f,
            trimEdgeBlank = false
        )!!
        assertEquals(200L, fastUntrimmed.mainPreset.targets.first().swipeDurationMs)
        assertEquals(400L, fastUntrimmed.mainPreset.targets.first().intervalMs)
        assertEquals(600L, fastUntrimmed.totalDurationMs)
    }
}
