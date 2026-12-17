package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class TimedLineReaderTest {

    @Test
    fun `reads complete lines`() {
        val reader = TimedLineReader(ByteArrayInputStream("a\nb\n".toByteArray()))
        assertEquals("a", reader.readLine(1000) { true })
        assertEquals("b", reader.readLine(1000) { true })
    }

    @Test
    fun `partial line without newline times out instead of blocking`() {
        // 316 hang: ready()+readLine() blocked forever on partial output.
        val partial = object : InputStream() {
            private var sent = false
            override fun available(): Int = if (sent) 0 else 7
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) return 0
                sent = true
                val data = "partial".toByteArray()
                System.arraycopy(data, 0, b, off, data.size)
                return data.size
            }
        }
        val reader = TimedLineReader(partial)
        val started = System.currentTimeMillis()
        assertNull(reader.readLine(300) { true })
        assertTrue(System.currentTimeMillis() - started < 2000)
    }
}
