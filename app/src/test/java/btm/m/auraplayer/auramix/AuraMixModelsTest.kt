package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuraMixModelsTest {
    private fun feature(duration: Long, head: Long = 0, tail: Long = 0, confidence: Double = 1.0) =
        AudioFeatures(duration, head, duration - tail, head, tail, -14.0, -1.0, confidence)

    @Test fun smartUsesContentBoundaries() {
        val plan = TransitionPlanner.plan(AuraMixMode.SMART, 3000, feature(120000, tail = 400), feature(180000, head = 250))
        assertTrue(plan.enabled)
        assertTrue(plan.overlapMs in 240..3000)
    }

    @Test fun durationIsClampedToHyPlayerWindow() {
        // HyPlayer 的 CrossFadeTime 被 Math.Clamp 到 3..10 秒
        assertEquals(3000, TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 500, null, null).overlapMs)
        assertEquals(10000, TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 60_000, null, null).overlapMs)
    }

    @Test fun traditionalStartsAtConfiguredTail() {
        val plan = TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 5000, feature(200000), feature(180000))
        assertEquals(5000, plan.overlapMs)
        assertEquals(195000, plan.fadeStartMs)
        assertEquals(200000, plan.fadeEndMs)
    }

    @Test fun unknownOrShortTracksCut() {
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, null, feature(20000)).strategy)
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, feature(1000), feature(20000)).strategy)
    }

    @Test fun traditionalKeepsRequestedDuration() {
        val plan = TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 900, null, null)
        assertEquals(3000, plan.overlapMs)
    }

    @Test fun equalPowerEndpointsAreStable() {
        val start = CrossfadeCurve.gains(0.0)
        val end = CrossfadeCurve.gains(1.0)
        assertEquals(1.0, start.first, .0001)
        assertEquals(0.0, start.second, .0001)
        assertEquals(0.0, end.first, .0001)
        assertEquals(1.0, end.second, .0001)
    }
}
