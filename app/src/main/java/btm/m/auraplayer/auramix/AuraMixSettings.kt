package btm.m.auraplayer.auramix

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AuraMixConfig(
    val enabled: Boolean = false,
    val mode: AuraMixMode = AuraMixMode.SMART,
    /** 交叉淡化时长：与 HyPlayer 一致，Clamp 3s..10s，默认 3s。 */
    val durationMs: Long = 3_000L,
    val autoCalculate: Boolean = true,
)

data class AuraMixVisualTransition(
    val fromArtwork: String,
    val fromTitle: String,
    val fromArtist: String,
    val toArtwork: String,
    val toTitle: String,
    val toArtist: String,
    val progress: Float,
)

class AuraMixSettings(context: Context) {
    private val prefs = context.getSharedPreferences("aura.mix.v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val state = mutable.asStateFlow()
    private val visualMutable = MutableStateFlow<AuraMixVisualTransition?>(null)
    val visual = visualMutable.asStateFlow()

    fun update(change: (AuraMixConfig) -> AuraMixConfig) {
        val changed = change(mutable.value)
        val next = changed.copy(
            durationMs = changed.durationMs.coerceIn(AuraMixTuning.MIN_FADE_MS, AuraMixTuning.MAX_FADE_MS),
        )
        mutable.value = next
        prefs.edit().putBoolean("enabled", next.enabled).putString("mode", next.mode.name)
            .putLong("duration", next.durationMs).putBoolean("auto", next.autoCalculate).apply()
    }

    fun publishVisual(value: AuraMixVisualTransition?) { visualMutable.value = value }

    private fun load() = AuraMixConfig(
        enabled = prefs.getBoolean("enabled", false),
        mode = runCatching { AuraMixMode.valueOf(prefs.getString("mode", AuraMixMode.SMART.name)!!) }.getOrDefault(AuraMixMode.SMART),
        durationMs = prefs.getLong("duration", 3_000L)
            .coerceIn(AuraMixTuning.MIN_FADE_MS, AuraMixTuning.MAX_FADE_MS),
        autoCalculate = prefs.getBoolean("auto", true),
    )
}