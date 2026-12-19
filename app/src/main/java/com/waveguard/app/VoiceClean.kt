package com.waveguard.app

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * FFmpeg-style voice cleaning in pure DSP (the FFmpegKit Android library was retired by its
 * author in 2025 and its binaries were removed, so bundling real FFmpeg would add tens of MB
 * of unmaintained native code). This does the same jobs FFmpeg's afftdn/highpass/loudnorm
 * chain does for speech: rumble removal, adaptive noise gate, and loudness normalisation.
 *
 * Works on 16-bit PCM mono buffers, in place, allocation-free after construction.
 */
class VoiceClean(private val sampleRate: Int = 16000) {
    // One-pole high-pass (~120 Hz) state.
    private var hpPrevIn = 0f
    private var hpPrevOut = 0f
    private val hpAlpha: Float = run {
        val rc = 1f / (2f * Math.PI.toFloat() * 120f)
        val dt = 1f / sampleRate
        rc / (rc + dt)
    }

    // Adaptive noise floor estimate (RMS of quiet frames).
    private var noiseFloor = 120f
    // Smoothed AGC gain.
    private var gain = 1f

    /** Clean [buffer] (first [count] samples) in place. Returns cleaned RMS level. */
    fun process(buffer: ShortArray, count: Int = buffer.size): Float {
        if (count <= 0) return 0f
        // 1) High-pass: remove rumble / handling noise / fan hum below speech.
        for (i in 0 until count) {
            val x = buffer[i].toFloat()
            val y = hpAlpha * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x
            hpPrevOut = y
            buffer[i] = y.coerceIn(-32768f, 32767f).toInt().toShort()
        }
        // Frame RMS after high-pass.
        var sum = 0.0
        for (i in 0 until count) {
            val v = buffer[i].toDouble()
            sum += v * v
        }
        val rms = sqrt(sum / count).toFloat()

        // 2) Adaptive noise gate: track the quiet floor, suppress frames near it.
        if (rms < noiseFloor * 1.6f) {
            noiseFloor = noiseFloor * 0.95f + rms * 0.05f
        } else {
            noiseFloor *= 0.999f
        }
        val gateThreshold = noiseFloor * 2.2f
        val gateGain = when {
            rms <= gateThreshold -> 0.12f           // mostly noise: push it down hard
            rms >= gateThreshold * 2f -> 1f         // clearly speech
            else -> 0.12f + 0.88f * (rms - gateThreshold) / gateThreshold
        }

        // 3) AGC / loudness: aim speech RMS near a healthy level, change gain smoothly.
        if (rms > gateThreshold) {
            val target = (4200f / rms).coerceIn(0.5f, 4f)
            gain += (target - gain) * 0.08f
        }
        val total = gateGain * gain
        if (abs(total - 1f) > 0.01f) {
            for (i in 0 until count) {
                buffer[i] = (buffer[i] * total).coerceIn(-32768f, 32767f).toInt().toShort()
            }
        }
        return rms * total
    }

    fun reset() {
        hpPrevIn = 0f
        hpPrevOut = 0f
        noiseFloor = 120f
        gain = 1f
    }
}
