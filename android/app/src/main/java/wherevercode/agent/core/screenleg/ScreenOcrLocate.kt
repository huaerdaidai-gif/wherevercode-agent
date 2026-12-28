package wherevercode.agent.core.screenleg

/**
 * OCR / text-locate pure logic (2026-12-28). No Android types, so the
 * matching rules are JVM unit-testable. The accessibility service
 * supplies blocks from two sources, in order: accessibility labels
 * (exact, no screenshot) and on-device OCR over a screenshot.
 * A locate never clicks: it only returns coordinates, so the caller
 * still goes through the raw-control confirmation gate to act.
 */
data class OcrTextBlock(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val confidence: Float? = null,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() =
        (right - left).coerceAtLeast(0).toLong() *
            (bottom - top).coerceAtLeast(0).toLong()
}

data class OcrLocateOutcome(
    val source: String,
    val matches: List<OcrTextBlock>,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

object ScreenOcrMatcher {

    /** Whitespace-insensitive, case-insensitive comparison key. */
    fun normalize(text: String): String =
        text.filter { !it.isWhitespace() }.lowercase()

    /**
     * Blocks whose normalized text equals (exact) or contains the
     * normalized query. Exact hits sort first, then smaller blocks
     * (a button label beats the page container holding it), then
     * reading order. Blank query and degenerate bounds never match.
     */
    fun find(
        query: String,
        blocks: List<OcrTextBlock>,
        exact: Boolean = false,
    ): List<OcrTextBlock> {
        val needle = normalize(query)
        if (needle.isEmpty()) return emptyList()
        return blocks
            .filter { it.right > it.left && it.bottom > it.top }
            .mapNotNull { block ->
                val hay = normalize(block.text)
                val rank = when {
                    hay == needle -> 0
                    !exact && hay.contains(needle) -> 1
                    else -> return@mapNotNull null
                }
                rank to block
            }
            .sortedWith(
                compareBy<Pair<Int, OcrTextBlock>> { it.first }
                    .thenBy { it.second.area }
                    .thenBy { it.second.top }
                    .thenBy { it.second.left })
            .map { it.second }
    }

    /** Parse the "left,top,right,bottom" bounds string observations carry. */
    fun parseBounds(bounds: String): IntArray? {
        val parts = bounds.split(",")
        if (parts.size != 4) return null
        val values = parts.map { it.trim().toIntOrNull() ?: return null }
        if (values[2] <= values[0] || values[3] <= values[1]) return null
        return values.toIntArray()
    }
}
