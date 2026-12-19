package com.waveguard.app

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.math.sqrt

class VoiceCleanTest {
    private fun rms(buf: ShortArray): Double {
        var sum = 0.0
        for (v in buf) sum += v.toDouble() * v
        return sqrt(sum / buf.size)
    }

    @Test
    fun lowRumbleIsReduced() {
        val cleaner = VoiceClean(16000)
        // 60 Hz rumble, loud.
        val buf = ShortArray(16000) { i ->
            (sin(2 * Math.PI * 60 * i / 16000.0) * 12000).toInt().toShort()
        }
        val before = rms(buf)
        repeat(4) { cleaner.process(buf) }
        val after = rms(buf)
        assertTrue("rumble should drop: before=$before after=$after", after < before * 0.5)
    }

    @Test
    fun quietSpeechIsBoosted() {
        val cleaner = VoiceClean(16000)
        // 300 Hz speech-like tone, quiet.
        val buf = ShortArray(16000) { i ->
            (sin(2 * Math.PI * 300 * i / 16000.0) * 900).toInt().toShort()
        }
        val before = rms(buf)
        var level = 0f
        repeat(12) { level = cleaner.process(buf) }
        assertTrue("speech level should rise: before=$before level=$level", level > before)
    }
}
