package jp.co.example.voicechat.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SentenceChunkerTest {

    @Test
    fun `増分供給では文末確定時のみ文を返す`() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.feed("こんにち"))
        assertEquals(listOf("こんにちは。"), chunker.feed("は。よろし"))
        assertEquals(listOf("よろしく!"), chunker.feed("く!"))
        assertNull(chunker.flush())
    }

    @Test
    fun `一括供給で複数文を分割し残りは保留する`() {
        val chunker = SentenceChunker()
        assertEquals(
            listOf("一文目。", "二文目!", "三文目?"),
            chunker.feed("一文目。二文目!三文目?残り")
        )
        assertEquals("残り", chunker.flush())
    }

    @Test
    fun `終端記号がなければ保留し flush で取り出す`() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.feed("終端なしテキスト"))
        assertEquals("終端なしテキスト", chunker.flush())
        assertNull(chunker.flush()) // flush 後は空
    }

    @Test
    fun `半角終端と改行も文末として扱う`() {
        val chunker = SentenceChunker()
        assertEquals(listOf("Hello!", "OK?"), chunker.feed("Hello!OK?"))
        assertEquals(listOf("一行目"), chunker.feed("一行目\n"))
    }

    @Test
    fun `空入力と空白のみの文は文として返さない`() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.feed(""))
        assertEquals(emptyList<String>(), chunker.feed("\n\n"))
        assertNull(chunker.flush())
    }

    @Test
    fun `小数点のドットでは分割しない`() {
        val chunker = SentenceChunker()
        assertEquals(emptyList<String>(), chunker.feed("答えは 3.5 です"))
        assertEquals(listOf("答えは 3.5 です。"), chunker.feed("。"))
    }

    @Test
    fun `reset でバッファを破棄する`() {
        val chunker = SentenceChunker()
        chunker.feed("破棄されるテキスト")
        chunker.reset()
        assertNull(chunker.flush())
    }
}
