package jp.co.example.voicechat.tts

/**
 * LLM のストリーミング出力(増分テキスト)を文単位に切り出す純粋ロジック。
 *
 * 「最初の音が出るまで」のレイテンシを生成完了ではなく「最初の文が確定するまで」に
 * 短縮するため、文末記号を検出した時点で確定文を返す。Android 依存を持たないため
 * JVM 単体テストで検証する。
 */
class SentenceChunker(
    private val terminators: Set<Char> = DEFAULT_TERMINATORS,
) {
    private val buffer = StringBuilder()

    /**
     * 増分テキストを追加し、新たに確定した文のリストを返す(なければ空リスト)。
     * 確定しなかった末尾はバッファに保留される。
     */
    fun feed(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val text = buffer.toString()
        val sentences = mutableListOf<String>()
        var lastEnd = 0
        for (i in text.indices) {
            if (text[i] in terminators) {
                val sentence = text.substring(lastEnd, i + 1).trim()
                if (sentence.isNotEmpty()) sentences += sentence
                lastEnd = i + 1
            }
        }
        buffer.setLength(0)
        buffer.append(text, lastEnd, text.length)
        return sentences
    }

    /** 保留中の残りテキストを取り出してバッファを空にする。残りがなければ null */
    fun flush(): String? {
        val tail = buffer.toString().trim()
        buffer.setLength(0)
        return tail.ifEmpty { null }
    }

    /** バッファを破棄する(発話中断時) */
    fun reset() {
        buffer.setLength(0)
    }

    companion object {
        /**
         * 文末扱いする文字(全角: 。!? / 半角: ! ? / 改行)。
         * `.` は小数点(例: 3.5)に誤反応するため含めない。
         */
        val DEFAULT_TERMINATORS = setOf('。', '!', '?', '!', '?', '\n')
    }
}
