package wherevercode.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuedPagingTest {
    @Test fun overOnePageAllFetched() {
        val r = collectQueuedPages(2) { off -> listOf(off, off + 1).filter { it < 5 } }
        assertEquals(listOf(0, 1, 2, 3, 4), r.first); assertTrue(r.second)
    }
    @Test fun secondPageFailureIsPartialNotEmpty() {
        val r = collectQueuedPages(2) { off -> if (off == 0) listOf(1, 2) else throw RuntimeException("x") }
        assertEquals(listOf(1, 2), r.first); assertFalse(r.second)
    }
    @Test fun firstPageFailureIsIncomplete() {
        val r = collectQueuedPages<Int>(2) { throw RuntimeException("x") }
        assertEquals(emptyList<Int>(), r.first); assertFalse(r.second)
    }
}
