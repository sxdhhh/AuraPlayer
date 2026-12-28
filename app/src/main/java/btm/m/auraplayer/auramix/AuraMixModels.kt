package btm.m.auraplayer.auramix

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.PI

/** The transition modes exposed by AuraMix. OFF preserves Media3's normal item transition. */
enum class AuraMixMode { OFF, TRADITIONAL, SMART }

/**
 * 与 HyPlayer `CrossFadeTransition` 对齐的时间参数：
 * - 预载窗 30s（`_preloadWindow = TimeSpan.FromSeconds(30)`）
 * - 交叉淡化时长 Clamp(3s, 10s)（`PlaybackSettings.CrossFadeTime` + `CreateTransitionContext`）
 */
object AuraMixTuning {
    const val PRELOAD_WINDOW_MS = 30_000L
    const val MIN_FADE_MS = 3_000L
    const val MAX_FADE_MS = 10_000L
    const val MIN_TRACK_MS = PRELOAD_WINDOW_MS
}

/** Keep the envelope continuous across speed changes. Measure media time in
 * fractional milliseconds; a speed change affects only future ticks. */
internal class MixEnvelope(private val spanMs: Double, startMs: Long, initialSpeed: Float) {
    private var last = startMs
    private var rate = initialSpeed.toDouble()
    private var elapsedMedia = 0.0
    private var lastGainPosition = 0.0

    fun advance(nowMs: Long, speed: Float, oldRemainingMs: Long): Double {
        elapsedMedia += (nowMs - last).coerceAtLeast(0L) * rate
        last = maxOf(last, nowMs)
        if (speed.isFinite() && speed > 0f) rate = speed.toDouble()
        // Old decoder can be ahead after a delayed promotion. Never reverse the fade.
        val byClock = elapsedMedia / spanMs
        val byTail = 1.0 - oldRemainingMs.coerceAtLeast(0L) / spanMs
        lastGainPosition = maxOf(lastGainPosition, byClock, byTail).coerceIn(0.0, 1.0)
        return lastGainPosition
    }
}

internal object MixTiming {
    // STATE_READY can mean only a tiny network buffer. Prefer full overlap coverage;
    // allow a later start when the downloaded head already covers the remaining tail.
    fun readyForOverlap(available: Long, remaining: Long, nextDuration: Long): Boolean {
        if (remaining <= 0L || available <= 0L) return false
        val overlap = if (nextDuration > 0L) minOf(remaining, nextDuration / 2) else remaining
        return overlap > 0L && available >= minOf(5000L, overlap)
    }

    fun preload(duration: Long, remaining: Long) = duration >= AuraMixTuning.MIN_TRACK_MS &&
        remaining in 1L..AuraMixTuning.PRELOAD_WINDOW_MS

    fun window(auto: Boolean, configured: Long): Long = if (auto) AuraMixTuning.MAX_FADE_MS
        else configured.coerceIn(AuraMixTuning.MIN_FADE_MS, AuraMixTuning.MAX_FADE_MS)

    // Trigger against media position, then convert the available overlap to elapsed time.
    fun length(remaining: Long, window: Long, nextDuration: Long, speed: Float): Long {
        if (remaining !in 1L..window || speed <= 0f || !speed.isFinite()) return 0L
        val nextLimit = if (nextDuration > 0L) nextDuration / 2 else remaining
        return (minOf(remaining, nextLimit) / speed.toDouble()).toLong().takeIf { it >= 250L } ?: 0L
    }
}

data class AudioFeatures(
    val durationMs: Long,
    val contentStartMs: Long,
    val contentEndMs: Long,
    val leadingSilenceMs: Long,
    val trailingSilenceMs: Long,
    val rmsDb: Double,
    val peakDb: Double,
    val confidence: Double,
) {
    val analyzable: Boolean get() = confidence >= .45 && durationMs > 0
}

enum class TransitionStrategy { CUT, CROSSFADE }

data class TransitionPlan(
    val strategy: TransitionStrategy,
    val overlapMs: Long,
    val fadeOutMs: Long,
    val fadeInMs: Long,
    val reason: String,
    val fadeStartMs: Long? = null,
    val fadeEndMs: Long? = null,
    val nextStartMs: Long = 0L,
) {
    val enabled get() = strategy == TransitionStrategy.CROSSFADE && overlapMs > 0
    companion object { val CUT = TransitionPlan(TransitionStrategy.CUT, 0, 0, 0, "cut") }
}

/** Equal-power gains keep perceived loudness steadier than a linear ramp (HyPlayer sin/cos). */
object CrossfadeCurve {
    fun gains(progress: Double): Pair<Double, Double> {
        val p = progress.coerceIn(0.0, 1.0)
        val fadeOut = cos(p * PI * .5)
        val fadeIn = cos((1.0 - p) * PI * .5)
        return fadeOut to fadeIn
    }
}

object TransitionPlanner {
    fun plan(mode: AuraMixMode, configuredMs: Long, current: AudioFeatures?, next: AudioFeatures?): TransitionPlan {
        if (mode == AuraMixMode.OFF) return TransitionPlan.CUT
        val configured = configuredMs.coerceIn(AuraMixTuning.MIN_FADE_MS, AuraMixTuning.MAX_FADE_MS)
        if (mode == AuraMixMode.TRADITIONAL) {
            // 与 HyPlayer 一致：固定使用配置时长，剩余时长到点即开始交叉淡化。
            val duration = current?.durationMs ?: 0L
            val overlap = if (duration > 0L) configured.coerceAtMost((duration - 500L).coerceAtLeast(0L)) else configured
            if (overlap < 240L) return TransitionPlan.CUT
            val fadeEnd = if (duration > 0L) duration else 0L
            val fadeStart = if (duration > 0L) (duration - overlap).coerceAtLeast(0L) else 0L
            return TransitionPlan(TransitionStrategy.CROSSFADE, overlap, overlap, overlap, "traditional", fadeStart, fadeEnd, 0L)
        }
        if (current == null || next == null || !current.analyzable || !next.analyzable) return TransitionPlan.CUT
        if (current.durationMs < 2_000 || next.durationMs < 1_500) return TransitionPlan.CUT

        // Use real content boundaries. Silent tails/heads are excluded from the overlap so a
        // quiet ending does not get mixed with a quiet beginning and create a perceived dropout.
        val availableCurrent = current.contentEndMs.coerceAtLeast(0L)
        val availableNext = (next.durationMs - next.contentStartMs).coerceAtLeast(0L)
        val silenceWindow = (current.trailingSilenceMs + next.leadingSilenceMs).coerceAtMost(3_200L)
        val effectiveConfigured = max(configured, silenceWindow).coerceAtMost(AuraMixTuning.MAX_FADE_MS)
        val overlap = min(effectiveConfigured, min(availableCurrent, availableNext))
        if (overlap < 240L) return TransitionPlan.CUT
        val fadeEnd = current.contentEndMs.coerceIn(0L, current.durationMs)
        val fadeStart = (fadeEnd - overlap).coerceAtLeast(current.contentStartMs)
        val actualFade = (fadeEnd - fadeStart).coerceAtLeast(0L)
        if (actualFade < 240L) return TransitionPlan.CUT
        // The next decoder starts at the first active frame. Starting earlier would reintroduce
        // the detected head silence into the overlap and make the transition sound delayed.
        val nextStart = next.contentStartMs.coerceIn(0L, next.durationMs)
        return TransitionPlan(TransitionStrategy.CROSSFADE, actualFade, actualFade, actualFade,
            "content-boundaries", fadeStart, fadeEnd, nextStart)
    }
}