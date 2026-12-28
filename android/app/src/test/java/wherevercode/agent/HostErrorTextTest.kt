package wherevercode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HostErrorTextTest {
    private fun tempFile(content: String): File {
        val f = Files.createTempFile("host-error", ".txt").toFile()
        f.writeText(content, Charsets.UTF_8)
        f.deleteOnExit()
        return f
    }

    @Test
    fun emptyAndMissingReadAsEmpty() {
        assertEquals("", HostErrorText.readBounded(tempFile("")))
        assertEquals("", HostErrorText.readBounded(File("/nonexistent/hand-host-error.txt")))
        assertEquals("", HostErrorText.truncate(""))
    }

    @Test
    fun atOrUnderLimitShownWholeWithoutMarker() {
        val exact = "x".repeat(HostErrorText.MAX_CHARS)
        assertEquals(exact, HostErrorText.truncate(exact))
        assertEquals(exact, HostErrorText.readBounded(tempFile(exact)))
        assertEquals("short error", HostErrorText.readBounded(tempFile("short error")))
    }

    @Test
    fun overLimitTruncatedWithMarker() {
        val long = "y".repeat(HostErrorText.MAX_CHARS + 50)
        val shown = HostErrorText.truncate(long)
        assertEquals(
            "y".repeat(HostErrorText.MAX_CHARS) + HostErrorText.TRUNCATION_MARKER,
            shown,
        )
        assertEquals(shown, HostErrorText.readBounded(tempFile(long)))
    }

    @Test
    fun multibyteUtf8NotSplitAtCut() {
        // 3-byte chars: byte cap lands mid-sequence past the char limit.
        val cjk = "错".repeat(HostErrorText.MAX_CHARS + 100)
        val shown = HostErrorText.readBounded(tempFile(cjk))
        assertEquals(
            "错".repeat(HostErrorText.MAX_CHARS) + HostErrorText.TRUNCATION_MARKER,
            shown,
        )
        assertFalse(shown.contains('�'))
        // 4-byte chars (surrogate pairs) at the boundary stay intact.
        val emoji = "a".repeat(HostErrorText.MAX_CHARS - 1) + "😀" + "tail"
        val shownEmoji = HostErrorText.truncate(emoji)
        assertTrue(shownEmoji.endsWith(HostErrorText.TRUNCATION_MARKER))
        assertFalse(shownEmoji.dropLast(HostErrorText.TRUNCATION_MARKER.length)
            .last().isHighSurrogate())
    }

    @Test
    fun hugeFileReadIsBoundedAndMarked() {
        val huge = tempFile("z".repeat(1_000_000))
        val shown = HostErrorText.readBounded(huge)
        assertEquals(
            HostErrorText.MAX_CHARS + HostErrorText.TRUNCATION_MARKER.length,
            shown.length,
        )
    }

    @Test
    fun refreshRereadsCurrentFile() {
        val f = tempFile("first error")
        assertEquals("first error", HostErrorText.display("", f))
        f.writeText("second error", Charsets.UTF_8)
        assertEquals("second error", HostErrorText.display("", f))
        f.writeText("w".repeat(HostErrorText.MAX_CHARS + 1), Charsets.UTF_8)
        assertTrue(HostErrorText.display("", f)
            .endsWith(HostErrorText.TRUNCATION_MARKER))
        // Memory error still wins over the file, and is truncated too.
        assertEquals("memory", HostErrorText.display("memory", f))
        assertTrue(HostErrorText.display("m".repeat(400), f)
            .endsWith(HostErrorText.TRUNCATION_MARKER))
    }
}
