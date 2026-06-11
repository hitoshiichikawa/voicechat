package jp.co.example.voicechat.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmFormatTest {

    @Test
    fun `durationSeconds は 16kHz 16bit mono 前提で換算する`() {
        assertEquals(1.0f, PcmFormat.durationSeconds(32_000), 1e-6f)
        assertEquals(0.5f, PcmFormat.durationSeconds(16_000), 1e-6f)
        assertEquals(0f, PcmFormat.durationSeconds(0), 1e-6f)
    }

    @Test
    fun `maxBytes は 30 秒上限に相当する`() {
        assertEquals(960_000, PcmFormat.MAX_BYTES)
        assertEquals(
            PcmFormat.MAX_DURATION_SEC.toFloat(),
            PcmFormat.durationSeconds(PcmFormat.MAX_BYTES),
            1e-6f
        )
    }
}
