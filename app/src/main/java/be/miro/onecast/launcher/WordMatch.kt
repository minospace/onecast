package be.miro.onecast.launcher

/** Finds words the way the launcher's search does: from the start of a word, not in the middle of one. */
object WordMatch {
    fun startsWord(text: String, query: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(query, from, ignoreCase = true)
            if (at < 0) return false
            if (at == 0 || !text[at - 1].isLetterOrDigit()) return true
            from = at + 1
        }
    }
}
