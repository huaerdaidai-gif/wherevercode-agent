package wherevercode.agent.rustcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the fail-closed error surface of [coreHandleSmoke] without loading
 * libwc_bindings.so (native loading on a device/emulator is NOT_RUN).
 * The generated bindings and [runCoreHandleSmoke] are compile-checked by
 * the Android CI compile tasks; these tests cover the mapping logic.
 */
class CoreHandleSmokeTest {

    @Test
    fun successReturnsHealth() {
        val result = coreHandleSmoke { "wc-bindings ok" }
        assertEquals(RustCoreSmokeResult.Ok("wc-bindings ok"), result)
    }

    @Test
    fun nativeLoadFailureIsExplicitAndFailClosed() {
        val result = coreHandleSmoke {
            throw UnsatisfiedLinkError("libwc_bindings.so not found")
        }
        assertTrue(result is RustCoreSmokeResult.Failed)
        result as RustCoreSmokeResult.Failed
        assertEquals("RUST_CORE_LOAD_FAILED", result.code)
        assertTrue(result.message.contains("libwc_bindings.so"))
    }

    @Test
    fun linkageFailureIsExplicitAndFailClosed() {
        val result = coreHandleSmoke {
            throw NoClassDefFoundError("com/sun/jna/Native")
        }
        assertTrue(result is RustCoreSmokeResult.Failed)
        assertEquals(
            "RUST_CORE_LOAD_FAILED",
            (result as RustCoreSmokeResult.Failed).code,
        )
    }

    @Test
    fun smokeCheckFailureIsExplicitAndFailClosed() {
        val result = coreHandleSmoke {
            throw IllegalStateException("unexpected health: bogus")
        }
        assertTrue(result is RustCoreSmokeResult.Failed)
        result as RustCoreSmokeResult.Failed
        assertEquals("RUST_CORE_SMOKE_FAILED", result.code)
        assertTrue(result.message.contains("bogus"))
    }
}
