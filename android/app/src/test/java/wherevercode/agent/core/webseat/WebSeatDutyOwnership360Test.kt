package wherevercode.agent.core.webseat

import android.content.Context
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import wherevercode.agent.core.agent.AgentSecretStore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 360r B1: duty ownership interleaving. A.start ->
 * B.start (B supersedes A) -> delayed A.onHostBackground
 * / A.start must never supersede B or reclaim duty;
 * B stays the unique owner.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WebSeatDutyOwnership360Test {

    private class FakeSecrets : AgentSecretStore {
        override fun put(ref: String, value: String) {}
        override fun get(ref: String): String? = null
        override fun delete(ref: String) {}
        override fun contains(ref: String): Boolean = false
    }

    private fun engine(ctx: Context): WebSeatEngine {
        val host = object : WebSeatWebViewHost {
            override fun createWebView(): WebView =
                WebView(ctx)
            override fun attachBackground(webView: WebView) {}
            override fun detach(webView: WebView) {}
        }
        return WebSeatEngine(
            store = WebSeatStore(ctx) { FakeSecrets() },
            host = host,
            endpointProvider = { "https://example.com" },
            appTransportProvider = { null },
        )
    }

    @Test
    fun supersededEngineCannotReclaimDuty() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val a = engine(ctx)
        val b = engine(ctx)
        try {
            a.start()
            assertEquals(a.engineId,
                WebSeatEngine.currentDutyEngineId())
            b.start()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertTrue(b.running)
            // Delayed lifecycle callbacks from old host A.
            a.onHostBackground()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertTrue(b.running)
            a.start()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertTrue(b.running)
            // Owner background keeps duty (screen-off).
            b.onHostBackground()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertTrue(b.running)
        } finally {
            b.stopDuty()
            a.shutdownForHostDestroy()
            b.shutdownForHostDestroy()
        }
    }

    @Test
    fun neverStartedEngineCannotClaimFromRunningOwner() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val a = engine(ctx)
        val b = engine(ctx)
        try {
            b.start()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            // A never started: background is not a claim.
            a.onHostBackground()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertTrue(b.running)
            // Nor may the older never-started A start over B.
            a.start()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertTrue(b.running)
        } finally {
            b.stopDuty()
            a.shutdownForHostDestroy()
            b.shutdownForHostDestroy()
        }
    }

    @Test
    fun supersededEngineCannotReviveAfterOwnerRelease() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val a = engine(ctx)
        val b = engine(ctx)
        try {
            a.start()
            b.start()
            assertEquals(b.engineId,
                WebSeatEngine.currentDutyEngineId())
            b.stopDuty()
            assertNull(WebSeatEngine.currentDutyEngineId())
            // Delayed callbacks from superseded A after the
            // owner released duty (dutyEngine == null).
            a.onHostBackground()
            assertNull(WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            a.start()
            assertNull(WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            assertFalse(b.running)
        } finally {
            a.shutdownForHostDestroy()
            b.shutdownForHostDestroy()
        }
    }

    @Test
    fun oldInstanceCannotReacquireAfterOwnerRelease() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val a = engine(ctx)
        val b = engine(ctx)
        val c = engine(ctx)
        try {
            b.start()
            b.stopDuty()
            assertNull(WebSeatEngine.currentDutyEngineId())
            // Older never-started A must not gain duty from
            // dutyEngine == null, by background or start.
            a.onHostBackground()
            assertNull(WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            a.start()
            assertNull(WebSeatEngine.currentDutyEngineId())
            assertFalse(a.running)
            // A genuinely newer engine may still claim duty.
            c.start()
            assertEquals(c.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertTrue(c.running)
            c.onHostBackground()
            assertEquals(c.engineId,
                WebSeatEngine.currentDutyEngineId())
            assertTrue(c.running)
        } finally {
            c.stopDuty()
            a.shutdownForHostDestroy()
            b.shutdownForHostDestroy()
            c.shutdownForHostDestroy()
        }
    }
}
