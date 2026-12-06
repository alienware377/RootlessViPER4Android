package me.timschneeberger.rootlessjamesdsp.voiceisolation

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/**
 * The framing and the resamplers are pinned to the exact bits they produced before their index
 * arithmetic was reworked: a hash over every output sample (as raw float bits) for each device
 * rate, fed with blocks of mixed sizes, a changing voice delay, out-of-range samples and NaNs.
 */
class FramingExactnessTest {
    private class MovingStage : HopPipeline.Stage {
        private var hop = 0
        override fun process(dry: FloatArray, voice: FloatArray, keep: FloatArray, settings: VoiceIsolationSettings): Int {
            val n = dry.size
            for (i in 0 until n) {
                voice[i] = dry[i] * 0.5f + dry[(i + 1) % n] * 0.25f
                keep[i] = ((i + hop) % 7) / 7f
            }
            return hop++ % 3
        }
    }

    private fun hash(rate: Int, seed: Long): String {
        val pipeline = HopPipeline(rate, GtcrnModel.SAMPLE_RATE, GtcrnModel.HOP_SIZE, MovingStage())
        val random = Random(seed)
        var fnv = -0x340d631b7bdddcdbL
        fun mix(bits: Int) {
            fnv = (fnv xor (bits.toLong() and 0xffffffffL)) * 0x100000001b3L
        }
        val settings = VoiceIsolationSettings()
        var remaining = rate * 3
        while (remaining > 0) {
            val frames = minOf(remaining, 1 + random.nextInt(if (random.nextInt(9) == 0) 9000 else 700))
            val buffer = FloatArray(frames * 2 + 8) { random.nextFloat() * 2f - 1f }
            if (random.nextInt(5) == 0) buffer[random.nextInt(frames * 2)] = Float.NaN
            if (random.nextInt(5) == 0) buffer[random.nextInt(frames * 2)] = 40f
            val offset = random.nextInt(5)
            pipeline.process(buffer, 0, frames, offset, settings)
            pipeline.process(buffer, 1, frames, offset, settings)
            for (i in 0 until frames * 2) mix(buffer[offset + i].toRawBits())
            remaining -= frames
        }
        mix(pipeline.processedHops.toInt())
        mix(pipeline.underruns.toInt())
        return java.lang.Long.toHexString(fnv)
    }

    @Test
    fun outputIsBitIdenticalToTheOriginalIndexMaths() {
        for ((rate, expected) in GOLDEN) assertEquals("at $rate Hz", expected, hash(rate, 100L + rate))
    }

    companion object {
        // Recorded from the framing and resampler as they were before the index maths was reworked.
        val GOLDEN = mapOf(
            8_000 to "253c166b6bb17b00",
            16_000 to "38bc5b6caec80b77",
            22_050 to "aa9ac58c9e7657ce",
            32_000 to "a4c437451bb2639d",
            44_100 to "95961374e8565f09",
            48_000 to "20aeb4dce5a7bfb4",
            88_200 to "3811bd957a2bef64",
            96_000 to "b362ea2c3b2740b4",
            192_000 to "e40dc59b85b6e773",
        )
    }
}
