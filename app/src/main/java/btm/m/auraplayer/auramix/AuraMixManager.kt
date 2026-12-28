package btm.m.auraplayer.auramix

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import btm.m.auraplayer.audio.AudioDecoderMode
import btm.m.auraplayer.audio.EffectsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * AuraMix —— 与 HyPlayer `CrossFadeTransition` 对齐的交叉淡化实现。
 *
 * HyPlayer 的做法（`Features/Playback/Transitions/CrossFadeTransition.cs`）：
 *  - 剩余 ≤ 30s 预载下一首（静音待命）；
 *  - 剩余 ≤ CrossFadeDuration（Clamp 3..10s）时：新曲起播 + 晋升为当前，旧曲留作 Outgoing；
 *  - 淡变按真实时间推进：angle = progress·π/2，新曲 = TargetVolume·sin(angle)，旧曲 = TargetVolume·cos(angle)；
 *  - progress 到 1 → 新曲归一到满音量，旧曲不可取消地量归零/暂停/释放。
 *
 * 本实现在 Media3 上做等价的双轨：
 *  - 旧曲尾段放到第二路 ExoPlayer（`secondary`，无 DSP，避免与主播放器的波形/音效状态冲突）；
 *  - 主播放器（`main`）在起淡瞬间切到下一首（等价于 HyPlayer 的 Promote），界面/会话/通知随之切到新曲；
 *  - 两路按 sin/cos 同步推音量（主 = sin 起，副 = cos 落），结束后释放副播放器。
 *
 * 旧实现只是「主播放器先淡出到 0 再 seekTo」，sin 那一项从未被使用 —— 没有真正的重叠。
 */
@UnstableApi
class AuraMixManager(
    private val context: Context,
    private val main: ExoPlayer,
    private val sourceFactory: DefaultMediaSourceFactory,
    private val effects: EffectsStore,
    val settings: AuraMixSettings,
    private val scope: CoroutineScope,
) : Player.Listener {
    private val features = ConcurrentHashMap<String, AudioFeatures>()
    private var watcher: Job? = null
    private var transition: ActiveTransition? = null
    private var plannedKey: String? = null
    private var plannedPlan: TransitionPlan? = null
    private var secondary: ExoPlayer? = null
    private var secondaryPreparedFor: String? = null
    private var internalHandoffTargetId: String? = null

    private data class ActiveTransition(
        val currentId: String,
        val nextId: String,
        val plan: TransitionPlan,
        val baseVolume: Float,
        val nextIndex: Int,
    )

    init {
        main.addListener(this)
        watcher = scope.launch(Dispatchers.Main.immediate) { watch() }
    }

    private suspend fun watch() {
        while (kotlin.coroutines.coroutineContext.isActive) {
            val config = settings.state.value
            val usable = config.enabled && config.mode != AuraMixMode.OFF
                && main.playWhenReady && !main.pauseAtEndOfMediaItems
                && main.repeatMode != Player.REPEAT_MODE_ONE
                && main.mediaItemCount > 1
            if (!usable) {
                if (transition != null) completeFadeNow() else releaseSecondary()
                delay(90)
                continue
            }
            if (transition != null) {
                delay(20)
                continue
            }
            val current = main.currentMediaItem
            val nextIndex = main.nextMediaItemIndex
            val next = if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until main.mediaItemCount) {
                main.getMediaItemAt(nextIndex)
            } else null
            val duration = main.duration
            if (current == null || next == null || next.mediaId == current.mediaId || duration <= 0L) {
                delay(80)
                continue
            }
            val key = "${current.mediaId}->${next.mediaId}:${config.mode}:${config.autoCalculate}:${config.durationMs}:$duration"
            if (plannedKey != key) {
                plannedKey = key
                plannedPlan = buildPlan(config, current, next, duration)
            }
            val plan = plannedPlan
            if (plan == null || !plan.enabled) {
                releaseSecondary()
                delay(80)
                continue
            }
            val remaining = duration - main.currentPosition
            if (remaining <= 0L) {
                delay(40)
                continue
            }
            // 预载：进入 30s 窗口就把旧曲尾段准备在第二路播放器里（HyPlayer 的 30s 预载窗）
            if (remaining <= AuraMixTuning.PRELOAD_WINDOW_MS + plan.overlapMs) {
                prepareSecondary(next, plan)
            }
            val fadeStart = plan.fadeStartMs ?: (duration - plan.overlapMs)
            if (main.currentPosition >= fadeStart - 40L || remaining <= plan.overlapMs) {
                runTransition(plan, current, next, nextIndex)
            }
            delay(24)
        }
    }

    private suspend fun buildPlan(
        config: AuraMixConfig,
        current: MediaItem,
        next: MediaItem,
        durationMs: Long,
    ): TransitionPlan {
        val mode = if (config.autoCalculate) AuraMixMode.SMART else AuraMixMode.TRADITIONAL
        val configured = config.durationMs.coerceIn(AuraMixTuning.MIN_FADE_MS, AuraMixTuning.MAX_FADE_MS)
        val currentFeatures = feature(current, AudioEdge.TAIL)?.takeIf { it.durationMs > 0 }
        val nextFeatures = feature(next, AudioEdge.HEAD)?.takeIf { it.durationMs > 0 }
        if (mode == AuraMixMode.TRADITIONAL || currentFeatures == null || nextFeatures == null) {
            // HyPlayer 同款：拿不到内容特征（网络流、解码失败等）也按设置时长做交叉淡化，
            // 保证每两首之间都能生效，而不是退回 CUT。
            val currentSpan = AudioFeatures(durationMs, 0, durationMs, 0, 0, -18.0, -1.0, .5)
            val nextDuration = next.mediaMetadata.durationMs?.takeIf { it > 0 } ?: durationMs
            val nextSpan = AudioFeatures(nextDuration, 0, nextDuration, 0, 0, -18.0, -1.0, .5)
            return TransitionPlanner.plan(AuraMixMode.TRADITIONAL, configured, currentSpan, nextSpan)
        }
        val planned = TransitionPlanner.plan(AuraMixMode.SMART, configured, currentFeatures, nextFeatures)
        if (planned.enabled) return planned
        val currentSpan = AudioFeatures(durationMs, 0, durationMs, 0, 0, -18.0, -1.0, .5)
        return TransitionPlanner.plan(AuraMixMode.TRADITIONAL, configured, currentSpan, currentSpan)
    }

    private fun isLocal(item: MediaItem): Boolean {
        val scheme = item.localConfiguration?.uri?.scheme.orEmpty()
        return scheme != "aura" && scheme != "http" && scheme != "https"
    }

    private suspend fun feature(item: MediaItem, edge: AudioEdge): AudioFeatures? {
        val key = "${item.mediaId}:${edge.name}"
        features[key]?.let { return it }
        val uri = item.localConfiguration?.uri ?: return null
        if (uri.scheme == "aura" || uri.scheme == "http" || uri.scheme == "https") return null
        val value = AudioAnalyzer.analyze(context, uri, edge) ?: return null
        features[key] = value
        return value
    }

    private fun createSecondary(): ExoPlayer? = runCatching {
        val renderers = DefaultRenderersFactory(context).apply {
            setExtensionRendererMode(
                when (effects.state.value.decoderMode) {
                    AudioDecoderMode.FFMPEG_FIRST -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    AudioDecoderMode.SYSTEM_FIRST -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    AudioDecoderMode.SYSTEM_ONLY -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                },
            )
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setBackBuffer(0, false)
            .build()
        ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(sourceFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
                // handleAudioFocus = false：第二路只做辅助淡出，不能把主播放器的音频焦点抢走
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    false,
                )
                repeatMode = Player.REPEAT_MODE_OFF
                volume = 0f
            }
    }.getOrNull()

    private fun ensureSecondary(): ExoPlayer? {
        secondary?.let { if (!it.isReleased) return it }
        secondary = createSecondary()
        secondaryPreparedFor = null
        return secondary
    }

    /**
     * 对齐 HyPlayer PrepareNextAsync：secondary 永远是下一首 incoming，静音预载并从
     * contentStartMs 开始；主播放器继续持有当前曲，作为 outgoing。
     */
    private fun prepareSecondary(item: MediaItem, plan: TransitionPlan) {
        if (effects.usbExclusiveEnabled) return
        val key = "${item.mediaId}:${plan.nextStartMs}:${plan.overlapMs}"
        if (secondaryPreparedFor == key) return
        val player = ensureSecondary() ?: return
        runCatching {
            player.stop()
            player.setMediaSource(sourceFactory.createMediaSource(item))
            player.prepare()
            player.volume = 0f
            player.seekTo(plan.nextStartMs.coerceAtLeast(0L))
        }.onFailure {
            releaseSecondary()
        }
        if (secondary != null) secondaryPreparedFor = key
    }
    private suspend fun runTransition(
        plan: TransitionPlan,
        current: MediaItem,
        next: MediaItem,
        nextIndex: Int,
    ) {
        if (transition != null) return
        if (main.currentMediaItem?.mediaId != current.mediaId) return

        val incoming = if (effects.usbExclusiveEnabled) null else secondary?.takeIf { !it.isReleased }
        if (incoming == null) {
            val fallback = ActiveTransition(
                current.mediaId, next.mediaId, plan, main.volume.coerceIn(0f, 1f), nextIndex,
            )
            transition = fallback
            settings.publishVisual(AuraMixVisualTransition(
                current.mediaMetadata.artworkUri?.toString().orEmpty(),
                current.mediaMetadata.title?.toString().orEmpty(),
                current.mediaMetadata.artist?.toString().orEmpty(),
                next.mediaMetadata.artworkUri?.toString().orEmpty(),
                next.mediaMetadata.title?.toString().orEmpty(),
                next.mediaMetadata.artist?.toString().orEmpty(),
                0f,
            ))
            runSimpleFade(fallback)
            return
        }

        val base = main.volume.coerceIn(0f, 1f)
        val active = ActiveTransition(current.mediaId, next.mediaId, plan, base, nextIndex)
        transition = active
        settings.publishVisual(AuraMixVisualTransition(
            current.mediaMetadata.artworkUri?.toString().orEmpty(),
            current.mediaMetadata.title?.toString().orEmpty(),
            current.mediaMetadata.artist?.toString().orEmpty(),
            next.mediaMetadata.artworkUri?.toString().orEmpty(),
            next.mediaMetadata.title?.toString().orEmpty(),
            next.mediaMetadata.artist?.toString().orEmpty(),
            0f,
        ))

        try {
            // HyPlayer: incoming 先 Play/Promote，outgoing 继续播放。这里不能先 seek 主播放器，
            // 否则会变成“主播放器跳新歌 + secondary 播旧歌”的反向混音。
            incoming.volume = 0f
            incoming.seekTo(plan.nextStartMs.coerceAtLeast(0L))
            incoming.play()
            main.volume = base

            val startedAt = SystemClock.elapsedRealtime()
            val totalMs = plan.overlapMs.coerceAtLeast(1L)
            while (transition === active
                && main.playWhenReady
                && main.currentMediaItem?.mediaId == current.mediaId
            ) {
                val progress = ((SystemClock.elapsedRealtime() - startedAt).toDouble() / totalMs)
                    .coerceIn(0.0, 1.0)
                val angle = progress * PI / 2.0
                // outgoing = 当前主播放器，incoming = 预载的下一首 secondary
                main.volume = (base * cos(angle)).toFloat().coerceIn(0f, 1f)
                if (!incoming.isReleased) {
                    incoming.volume = (base * sin(angle)).toFloat().coerceIn(0f, 1f)
                }
                settings.publishVisual(settings.visual.value?.copy(progress = progress.toFloat()))
                if (progress >= 1.0) break
                delay(16)
            }

            if (transition === active && main.playWhenReady) {
                // incoming 已经是真实播放中的下一首；取它的实际位置，主队列切到同一位置，
                // 这一步对应 HyPlayer Promote 后的主音轨晋升，避免从头重播或跳回旧位置。
                val incomingPosition = incoming.currentPosition
                    .takeIf { it >= plan.nextStartMs }
                    ?: plan.nextStartMs
                internalHandoffTargetId = active.nextId
                main.seekTo(nextIndex, incomingPosition.coerceAtLeast(0L))
                main.play()
                main.volume = base
            }
            completeFade(active)
        } catch (ce: CancellationException) {
            completeFade(active)
            throw ce
        } catch (_: Throwable) {
            completeFade(active)
        }
    }
    /** 回退路径（USB 独占或第二路创建失败）：先按 cos 把主播放器淡出，再切下一首并回满音量。 */
    private suspend fun runSimpleFade(active: ActiveTransition) {
        val startedAt = SystemClock.elapsedRealtime()
        val totalMs = active.plan.overlapMs.coerceAtLeast(1L)
        while (transition === active) {
            if (!main.playWhenReady) break
            val progress = ((SystemClock.elapsedRealtime() - startedAt).toDouble() / totalMs).coerceIn(0.0, 1.0)
            val (fadeOut, _) = CrossfadeCurve.gains(progress)
            main.volume = (active.baseVolume * fadeOut).toFloat().coerceIn(0f, 1f)
            settings.publishVisual(settings.visual.value?.copy(progress = progress.toFloat()))
            if (progress >= 1.0) break
            delay(16)
        }
        if (transition === active && main.playWhenReady) {
            val index = main.nextMediaItemIndex
            if (index != C.INDEX_UNSET) {
                internalHandoffTargetId = active.nextId
                main.seekTo(index, active.plan.nextStartMs.coerceAtLeast(0L))
            }
        }
        completeFade(active)
    }

    private fun completeFade(active: ActiveTransition) {
        val wasCurrent = transition === active
        if (wasCurrent) {
            transition = null
        }
        if (!main.isReleased) main.volume = active.baseVolume.coerceIn(0f, 1f)
        releaseSecondary()
        if (wasCurrent) {
            plannedKey = null
            plannedPlan = null
            settings.publishVisual(null)
        }
    }

    private fun completeFadeNow() {
        transition?.let { completeFade(it) }
    }

    private fun releaseSecondary() {
        val player = secondary ?: return
        secondary = null
        secondaryPreparedFor = null
        runCatching {
            player.stop()
            player.release()
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val active = transition ?: return
        if (internalHandoffTargetId == active.nextId && mediaItem?.mediaId == active.nextId) { internalHandoffTargetId = null; return }
        completeFade(active)
        plannedKey = null
        plannedPlan = null
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (internalHandoffTargetId != null) {
            if (main.currentMediaItem?.mediaId == internalHandoffTargetId) return
            // 目标曲目还未成为主播放器时发生了用户 seek/队列操作，不能吞掉它。
            internalHandoffTargetId = null
        }
        if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
            completeFadeNow()
            plannedKey = null
            plannedPlan = null
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) completeFadeNow()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) completeFadeNow()
    }
    fun close() {
        watcher?.cancel()
        watcher = null
        completeFadeNow()
        releaseSecondary()
        main.removeListener(this)
    }
}