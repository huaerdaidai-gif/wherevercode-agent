package wherevercode.agent

import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Bounded display of the host error: at most [MAX_CHARS] chars are shown,
 * with an explicit marker when anything was cut. The error file is never
 * read whole — only the bytes needed to decide the first [MAX_CHARS]
 * chars (plus one more char to detect truncation) are read.
 */
object HostErrorText {
    const val MAX_CHARS = 300
    const val TRUNCATION_MARKER = "…（已截断）"

    // Worst case UTF-8 is 4 bytes per char; one extra char proves the
    // text continues past the display limit.
    private const val MAX_READ_BYTES = (MAX_CHARS + 1) * 4

    /** Truncate in-memory text for display, marking any cut. */
    fun truncate(text: String): String {
        if (text.length <= MAX_CHARS) return text
        var end = MAX_CHARS
        // Never split a surrogate pair at the cut.
        if (text[end - 1].isHighSurrogate()) end--
        return text.substring(0, end) + TRUNCATION_MARKER
    }

    /**
     * Read at most [MAX_READ_BYTES] bytes of [file] and return the
     * display text. A trailing UTF-8 sequence split by the byte cap is
     * dropped by the decoder instead of surfacing as replacement chars;
     * the truncation marker still reports that more text exists.
     * Missing/unreadable files read as empty, matching the old callers.
     */
    fun readBounded(file: File): String {
        val bytes = try {
            FileInputStream(file).use { input ->
                val buf = ByteArray(MAX_READ_BYTES)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n < 0) break
                    total += n
                }
                buf.copyOf(total)
            }
        } catch (_: Exception) {
            return ""
        }
        if (bytes.isEmpty()) return ""
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val out = CharBuffer.allocate(MAX_CHARS + 2)
        // endOfInput=false: an incomplete trailing sequence stays
        // undecoded rather than becoming U+FFFD.
        decoder.decode(ByteBuffer.wrap(bytes), out, false)
        out.flip()
        val decoded = out.toString()
        // More bytes on disk than the cap means more chars than shown:
        // valid UTF-8 needs at least 1 byte per char, so >MAX_READ_BYTES
        // bytes is always >MAX_CHARS chars.
        val moreOnDisk = try {
            file.length() > bytes.size
        } catch (_: Exception) {
            false
        }
        return if (moreOnDisk && decoded.length <= MAX_CHARS) {
            decoded + TRUNCATION_MARKER
        } else {
            truncate(decoded)
        }
    }

    /** Memory error wins; otherwise the bounded file read. Either way truncated. */
    fun display(memoryError: String, file: File): String =
        if (memoryError.isNotBlank()) truncate(memoryError) else readBounded(file)
}
