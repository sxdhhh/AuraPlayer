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
        assertEquals(195000L, plan.fadeStartMs ?: -1L)
        assertEquals(200000L, plan.fadeEndMs ?: -1L)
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

    @Test fun autoUsesTenSecondsEvenWithLegacyThreeSecondPreference() {
        assertEquals(10000L, MixTiming.window(true, 3000L))
        assertEquals(5000L, MixTiming.window(false, 5000L))
        assertEquals(3000L, MixTiming.window(false, 600L))
        assertEquals(10000L, MixTiming.window(false, 13000L))
        assertTrue(!MixTiming.preload(29999, 10000))
        assertTrue(!MixTiming.preload(90000, 30001))
        assertTrue(MixTiming.preload(90000, 30000))
        assertTrue(!MixTiming.preload(90000, 0))
    }

    @Test fun overlapRespectsReadinessAndSpeed() {
        assertEquals(0L, MixTiming.length(10001, 10000, 180000, 1f))
        assertEquals(10000L, MixTiming.length(10000, 10000, 180000, 1f))
        assertEquals(3250L, MixTiming.length(6500, 10000, 180000, 2f))
        assertEquals(2000L, MixTiming.length(10000, 10000, 4000, 1f))
        assertEquals(0L, MixTiming.length(80, 10000, 180000, 1f))
    }

    @Test fun equalPowerThroughoutOverlap() {
        for (step in 0..100) {
            val (a, b) = CrossfadeCurve.gains(step / 100.0)
            assertEquals(1.0, a * a + b * b, 1e-9)
        }
    }

    @Test fun speedChangesAreContinuousAndTheFadeNeverRunsBackwards() {
        val envelope = MixEnvelope(10000.0, 1000L, 1f)
        assertEquals(0.0, envelope.advance(1000, 1f, 10000), 1e-8)
        assertEquals(0.3, envelope.advance(4000, 2f, 7000), 1e-8)
        assertEquals(0.5, envelope.advance(5000, 0.5f, 5000), 1e-8)
        assertEquals(0.75, envelope.advance(6000, 0.5f, 2500), 1e-8)
        assertEquals(0.75, envelope.advance(6000, 0.5f, 2700), 1e-8)
        assertEquals(1.0, envelope.advance(11000, 0.5f, 0), 1e-8)
    }

    @Test fun sparseBufferWaitsForCoverageAndShortTracksAreBounded() {
        assertTrue(!MixTiming.readyForOverlap(1499, 10000, 180000))
        assertTrue(MixTiming.readyForOverlap(5000, 10000, 180000))
        assertTrue(MixTiming.readyForOverlap(2800, 2800, -1))
        assertTrue(MixTiming.readyForOverlap(1500, 10000, 3000))
        assertTrue(!MixTiming.readyForOverlap(0, 500, -1))
    }
}
