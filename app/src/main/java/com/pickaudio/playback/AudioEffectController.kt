package com.pickaudio.playback

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

data class EqBandInfo(
    val index: Int,
    val centerFreqHz: Int,
    val levelMb: Int,
    val minMb: Int,
    val maxMb: Int
)

enum class EqPreset(val id: String, val label: String, val gainsMb: List<Int>) {
    FLAT("FLAT", "原声", listOf(0, 0, 0, 0, 0)),
    POP("POP", "流行", listOf(150, 350, 200, 150, 300)),
    ROCK("ROCK", "摇滚", listOf(450, 250, -100, 300, 450)),
    VOCAL("VOCAL", "人声", listOf(-200, 100, 400, 300, -100)),
    BASS("BASS", "重低音", listOf(550, 350, 0, 0, 100)),
    CLASSICAL("CLASSICAL", "古典", listOf(350, 200, -100, 200, 350)),
    CUSTOM("CUSTOM", "自定义", emptyList());

    companion object {
        fun fromId(id: String?): EqPreset = entries.firstOrNull { it.id == id } ?: FLAT
    }
}

data class AudioEffectsState(
    val supported: Boolean = false,
    val enabled: Boolean = false,
    val preset: EqPreset = EqPreset.FLAT,
    val bands: List<EqBandInfo> = emptyList(),
    val bassBoostStrength: Int = 0
)

class AudioEffectController {
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var attachedSessionId: Int = 0

    private var desiredEnabled = false
    private var desiredPreset = EqPreset.FLAT
    private var desiredCustomBands: List<Int> = emptyList()
    private var desiredBassBoost = 0

    private val _state = MutableStateFlow(AudioEffectsState())
    val state: StateFlow<AudioEffectsState> = _state.asStateFlow()

    fun attachToSession(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        if (attachedSessionId == audioSessionId && equalizer != null) {
            applyCurrentToHardware()
            return
        }
        release()
        attachedSessionId = audioSessionId
        equalizer = runCatching { Equalizer(0, audioSessionId) }
            .onFailure { Log.w("AudioEffects", "Equalizer unavailable: ${it.message}") }
            .getOrNull()
        bassBoost = runCatching { BassBoost(0, audioSessionId) }
            .onFailure { Log.w("AudioEffects", "BassBoost unavailable: ${it.message}") }
            .getOrNull()
        applyCurrentToHardware()
    }

    fun applySaved(enabled: Boolean, presetId: String, customBands: List<Int>, bassStrength: Int) {
        desiredEnabled = enabled
        desiredPreset = EqPreset.fromId(presetId)
        desiredCustomBands = customBands
        desiredBassBoost = bassStrength.coerceIn(0, 1000)
        applyCurrentToHardware()
    }

    fun setEnabled(enabled: Boolean) {
        desiredEnabled = enabled
        applyCurrentToHardware()
    }

    fun selectPreset(preset: EqPreset) {
        desiredPreset = preset
        if (preset != EqPreset.CUSTOM) {
            desiredEnabled = true
        }
        applyCurrentToHardware()
    }

    fun setBandLevel(index: Int, levelMb: Int) {
        val bands = _state.value.bands
        if (index !in bands.indices) return
        val clamped = levelMb.coerceIn(bands[index].minMb, bands[index].maxMb)
        val nextLevels = bands.mapIndexed { i, b -> if (i == index) clamped else b.levelMb }
        desiredPreset = EqPreset.CUSTOM
        desiredCustomBands = nextLevels
        desiredEnabled = true
        applyCurrentToHardware()
    }

    fun setBassBoost(strength: Int) {
        desiredBassBoost = strength.coerceIn(0, 1000)
        applyCurrentToHardware()
    }

    private fun mapPresetGain(preset: EqPreset, index: Int, bandCount: Int): Int {
        if (preset == EqPreset.CUSTOM) return desiredCustomBands.getOrElse(index) { 0 }
        val template = preset.gainsMb
        if (template.isEmpty()) return 0
        if (bandCount <= 1) return template.first()
        val pos = index.toFloat() / (bandCount - 1) * (template.size - 1)
        val lo = pos.toInt().coerceIn(0, template.lastIndex)
        val hi = (lo + 1).coerceIn(0, template.lastIndex)
        val frac = pos - lo
        return (template[lo] + (template[hi] - template[lo]) * frac).roundToInt()
    }

    private fun applyCurrentToHardware() {
        val eq = equalizer
        val bb = bassBoost
        if (eq == null && bb == null) {
            _state.value = AudioEffectsState(
                supported = false,
                enabled = desiredEnabled,
                preset = desiredPreset,
                bands = emptyList(),
                bassBoostStrength = desiredBassBoost
            )
            return
        }
        val bands = mutableListOf<EqBandInfo>()
        if (eq != null) {
            runCatching {
                val count = eq.numberOfBands.toInt()
                val range = eq.bandLevelRange
                val minMb = range.getOrElse(0) { -1500 }.toInt()
                val maxMb = range.getOrElse(1) { 1500 }.toInt()
                eq.enabled = desiredEnabled
                for (i in 0 until count) {
                    val level = mapPresetGain(desiredPreset, i, count).coerceIn(minMb, maxMb)
                    eq.setBandLevel(i.toShort(), level.toShort())
                    val freqHz = (eq.getCenterFreq(i.toShort()) / 1000).coerceAtLeast(1)
                    bands.add(EqBandInfo(i, freqHz, level, minMb, maxMb))
                }
            }.onFailure { Log.w("AudioEffects", "Failed to apply EQ: ${it.message}") }
        }
        if (bb != null) {
            runCatching {
                bb.enabled = desiredBassBoost > 0
                if (bb.strengthSupported) {
                    bb.setStrength(desiredBassBoost.toShort())
                }
            }.onFailure { Log.w("AudioEffects", "Failed to apply BassBoost: ${it.message}") }
        }
        _state.value = AudioEffectsState(
            supported = bands.isNotEmpty() || bb != null,
            enabled = desiredEnabled,
            preset = desiredPreset,
            bands = bands,
            bassBoostStrength = desiredBassBoost
        )
    }

    fun release() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        equalizer = null
        bassBoost = null
        attachedSessionId = 0
        _state.value = _state.value.copy(supported = false)
    }
}
