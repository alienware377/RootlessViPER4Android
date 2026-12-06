package me.timschneeberger.rootlessjamesdsp.voiceisolation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class VoiceIsolationStatsTest {
    private class Passthrough : EnhancerBackend {
        override val modelSampleRate = GtcrnModel.SAMPLE_RATE
        override val hopSize = GtcrnModel.HOP_SIZE
        override fun process(input: FloatArray, output: FloatArray) {
            input.copyInto(output)
        }
        override fun inferenceMs() = 0f
        override fun close() {}
    }

    @Test
    fun theStatsLineKeepsItsFormatAndTheOutputPeakStartsAgain() {
        val stage = VoiceIsolationProcessor(48_000) { Passthrough() }
        val random = Random(1)
        stage.processFloat(FloatArray(4096 * 2) { random.nextFloat() - 0.5f }, 0, 4096)
        val line = stage.snapshot().format()
        assertTrue(line, Regex("voice isolation: inference [0-9.,]+ ms of 16[.,]00 ms, latency [0-9.,]+ ms, " +
            "speech (true|false), out -?[0-9]+ dBFS, late 0").matches(line))
        assertFalse(line, line.contains("-120 dBFS"))
        // Taking the numbers starts a new peak: nothing has been processed since.
        assertTrue(stage.stats().contains("out -120 dBFS"))
        stage.close()
    }
}
