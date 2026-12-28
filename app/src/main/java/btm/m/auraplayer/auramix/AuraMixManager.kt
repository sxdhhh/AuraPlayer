// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.auramix

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One owner per deck, on the service main looper. Promotion transfers ownership
 * of the buffered decoder itself. No seek, re-prepare or replay at fade end. */
@UnstableApi
internal class AuraMixManager(
    private var primary: ExoPlayer,
    private val settings: AuraMixSettings,
    scope: CoroutineScope,
    private val allowed: () -> Boolean,
    private val createDeck: () -> ExoPlayer,
    private val promote: (ExoPlayer, ExoPlayer) -> Unit,
    private val targetVolume: () -> Float,
) : Player.Listener {
    private data class Prepared(val deck: ExoPlayer, val from: Int, val to: Int, val revision: Long)
    private data class Fade(val old: ExoPlayer, val envelope: MixEnvelope)
    private var prepared: Prepared? = null
    private var fade: Fade? = null
    private var revision = 0L
    private var retryAfter = 0L
    private var closed = false
    private var suppressTail = false
    private val job = scope.launch {
        primary.addListener(this@AuraMixManager)
        while (isActive && !closed) {
            try {
                tick()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w("AuraMix", "Transition cancelled", error)
                reset()
                retryAfter = SystemClock.elapsedRealtime() + 3000L
            }
            delay(when {
                fade != null -> 16L
                prepared != null -> 35L
                else -> 250L
            })
        }
    }

    private fun tick() {
        val cfg = settings.state.value
        val out = primary
        if (!cfg.enabled || cfg.mode == AuraMixMode.OFF || !allowed() || !out.isPlaying ||
            out.pauseAtEndOfMediaItems || out.repeatMode == Player.REPEAT_MODE_ONE || out.isPlayingAd) {
            if (fade != null || prepared != null) reset()
            return
        }
        fade?.let { mix ->
            val old = mix.old
            if (!old.isPlaying || old.playerError != null) return finish()
            val left = old.duration.takeIf { it > 0L }?.minus(old.currentPosition) ?: Long.MAX_VALUE
            val fraction = mix.envelope.advance(SystemClock.elapsedRealtime(), out.playbackParameters.speed, left)
            if (fraction >= 1.0) return finish()
            if (old.playbackParameters != out.playbackParameters) old.playbackParameters = out.playbackParameters
            val (down, up) = CrossfadeCurve.gains(fraction)
            val volume = targetVolume()
            out.volume = (volume * up).toFloat()
            old.volume = (volume * down).toFloat()
            return
        }
        val next = out.nextMediaItemIndex
        val current = out.currentMediaItemIndex
        val duration = out.duration
        val remaining = duration - out.currentPosition
        if (remaining > AuraMixTuning.PRELOAD_WINDOW_MS) suppressTail = false
        if (out.mediaItemCount < 2 || current == next || next !in 0 until out.mediaItemCount ||
            out.isCurrentMediaItemLive || !MixTiming.preload(duration, remaining)) {
            discard()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (suppressTail) {
            if (remaining <= MixTiming.window(cfg.autoCalculate, cfg.durationMs)) return
            suppressTail = false
        }
        if (now < retryAfter) return
        val ticket = prepared
        if (ticket == null) {
            prepare(out, current, next)
            return
        }
        val into = ticket.deck
        if (ticket.revision != revision || ticket.from != current || ticket.to != next ||
            into.mediaItemCount != out.mediaItemCount || into.currentMediaItemIndex != next ||
            into.currentMediaItem != out.getMediaItemAt(next)) return discard()
        if (into.playerError != null || into.playbackState == Player.STATE_ENDED) {
            discard()
            retryAfter = now + 3000L
            return
        }
        val window = MixTiming.window(cfg.autoCalculate, cfg.durationMs)
        if (remaining > window || into.playbackState != Player.STATE_READY || into.isCurrentMediaItemLive || into.isPlayingAd) return
        val buffered = into.bufferedPosition - into.currentPosition
        if (!MixTiming.readyForOverlap(buffered, remaining, into.duration)) return
        val speed = out.playbackParameters.speed
        val length = MixTiming.length(remaining, window, into.duration, speed)
        if (length == 0L) return
        if (into.playbackParameters != out.playbackParameters) into.playbackParameters = out.playbackParameters
        val startedAt = SystemClock.elapsedRealtime()
        into.play()
        if (!into.isPlaying) {
            discard()
            retryAfter = now + 1000L
            return
        }
        // Detach old listeners before stopping its queue from automatically advancing.
        out.removeListener(this)
        try {
            out.setPauseAtEndOfMediaItems(true)
            promote(out, into)
        } catch (error: Exception) {
            out.setPauseAtEndOfMediaItems(false)
            out.addListener(this)
            throw error
        }
        prepared = null
        primary = into
        fade = Fade(out, MixEnvelope(length * speed.toDouble(), startedAt, speed))
        into.addListener(this)
        settings.setMixing(true)
        Log.i("AuraMix", "Promoted $current->$next remaining=$remaining fade=$length")
    }

    private fun prepare(out: ExoPlayer, current: Int, next: Int) {
        val items = List(out.mediaItemCount) { out.getMediaItemAt(it) }
        val player = createDeck()
        prepared = Prepared(player, current, next, revision)
        player.volume = 0f
        player.skipSilenceEnabled = out.skipSilenceEnabled
        player.repeatMode = out.repeatMode
        player.playbackParameters = out.playbackParameters
        player.setMediaItems(items, next, 0L)
        if (out.shuffleModeEnabled) {
            val timeline = out.currentTimeline
            var index = timeline.getFirstWindowIndex(true)
            val order = IntArray(items.size) {
                val value = index
                index = timeline.getNextWindowIndex(value, Player.REPEAT_MODE_OFF, true)
                value
            }
            player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
            player.shuffleModeEnabled = true
        }
        player.prepare()
    }

    private fun release(deck: ExoPlayer) {
        runCatching { deck.volume = 0f }
        runCatching { deck.pause() }
        runCatching { deck.release() }.onFailure { Log.w("AuraMix", "Deck release failed", it) }
    }

    private fun discard() {
        val pending = prepared ?: return
        prepared = null
        release(pending.deck)
    }

    private fun finish() {
        val current = fade ?: return
        fade = null
        settings.setMixing(false)
        try { primary.volume = targetVolume() } finally { release(current.old) }
    }

    fun reset() {
        revision++
        retryAfter = 0L
        discard()
        finish()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        reset()
        // A deliberate scrub into the last few seconds should audition that tail,
        // not immediately jump to another song. An ordinary seek before the mix
        // window still allows the next automatic transition.
        val cfg = settings.state.value
        suppressTail = reason == Player.DISCONTINUITY_REASON_SEEK &&
            oldPosition.mediaItemIndex == newPosition.mediaItemIndex && primary.duration > 0L &&
            primary.duration - newPosition.positionMs <= MixTiming.window(cfg.autoCalculate, cfg.durationMs)
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            Log.d("AuraMix", "Seek index=${newPosition.mediaItemIndex} ms=${newPosition.positionMs}")
            retryAfter = SystemClock.elapsedRealtime() + 400L
        }
    }
    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        // Radio and cloud queues append during a promotion. A new timeline invalidates
        // the preload snapshot, not an audible fade. A change of the playing item
        // is handled separately by onPositionDiscontinuity, including duplicate IDs.
        revision++
        discard()
    }
    override fun onRepeatModeChanged(repeatMode: Int) = reset()
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = reset()
    override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
        val active = fade
        if (active != null) {
            active.envelope.advance(SystemClock.elapsedRealtime(), playbackParameters.speed, Long.MAX_VALUE)
            active.old.playbackParameters = playbackParameters
        } else {
            prepared?.deck?.playbackParameters = playbackParameters
        }
    }
    override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) reset() }
    fun close() {
        closed = true
        job.cancel()
        primary.removeListener(this)
        reset()
    }
}
