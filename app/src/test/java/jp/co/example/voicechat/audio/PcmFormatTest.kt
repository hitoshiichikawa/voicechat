package jp.co.example.voicechat.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    @Test
    fun `toWav は 44 バイトの標準 WAV ヘッダを前置し PCM を保持する`() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8) // 8 バイトの擬似 PCM
        val wav = PcmFormat.toWav(pcm)

        assertEquals(PcmFormat.WAV_HEADER_BYTES + pcm.size, wav.size)
        // データ部は末尾にそのまま保持される
        assertArrayEquals(pcm, wav.copyOfRange(PcmFormat.WAV_HEADER_BYTES, wav.size))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val tag = ByteArray(4)
        buf.get(tag); assertEquals("RIFF", String(tag, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, buf.int)            // RIFF チャンクサイズ
        buf.get(tag); assertEquals("WAVE", String(tag, Charsets.US_ASCII))
        buf.get(tag); assertEquals("fmt ", String(tag, Charsets.US_ASCII))
        assertEquals(16, buf.int)                        // fmt サイズ
        assertEquals(1.toShort(), buf.short)             // PCM
        assertEquals(1.toShort(), buf.short)             // mono
        assertEquals(16_000, buf.int)                    // sampleRate
        assertEquals(32_000, buf.int)                    // byteRate = 16000*1*2
        assertEquals(2.toShort(), buf.short)             // blockAlign
        assertEquals(16.toShort(), buf.short)            // bitsPerSample
        buf.get(tag); assertEquals("data", String(tag, Charsets.US_ASCII))
        assertEquals(pcm.size, buf.int)                  // data サイズ
    }
}
