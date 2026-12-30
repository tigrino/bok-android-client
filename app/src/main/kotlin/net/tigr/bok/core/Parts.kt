package net.tigr.bok.core

/**
 * Collects an invitation that is shown as a sequence of small QR codes, because a camera held in the hand
 * can hardly read a large one. A part is `bokpart1:ID:I/N:TEXT`: ID is the same in all N parts, I counts from 1.
 * The parts arrive in any order and repeatedly. Whether the result is an invitation is decided by the library.
 */
class Parts {
    private var id = ""
    private var texts = arrayOfNulls<String>(0)

    val count get() = texts.size
    val found get() = texts.count { it != null }

    /** Takes a part. Returns the whole text when it is complete, otherwise null. */
    fun add(part: String): String? {
        val (newId, index, count, text) = FORM.matchEntire(part.trim())?.destructured ?: return null
        val i = index.toInt()
        val n = count.toInt()
        if (i > n || n > MAX_PARTS) return null
        // The administrator shows another invitation.
        if (newId != id || n != texts.size) {
            id = newId
            texts = arrayOfNulls(n)
        }
        if (texts[i - 1] == null) texts[i - 1] = text
        return if (found == n) texts.joinToString("") else null
    }

    fun clear() {
        id = ""
        texts = arrayOfNulls(0)
    }

    companion object {
        private const val MAX_PARTS = 64
        private val FORM = Regex("bokpart1:([0-9A-Za-z]{4}):([1-9][0-9]?)/([1-9][0-9]?):([0-9A-Za-z_:-]{1,1000})")

        fun isPart(text: String) = text.trimStart().startsWith("bokpart")
    }
}
