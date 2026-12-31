package wherevercode.agent.rustcore

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device acceptance for the Android Rust wiring
 * (docs/rust-android-acceptance-20261231.md section 2).
 *
 * This is the only check that proves libwc_bindings.so actually loads
 * and answers on real hardware; JVM unit tests and CI compile tasks do
 * not. Until this runs on the Xiaomi 12 the device verdict is NOT_RUN.
 * A [RustCoreSmokeResult.Failed] here is a failure, not a pass: the
 * fail-closed error surface being correct does not make the core work.
 */
@RunWith(AndroidJUnit4::class)
class RustCoreDeviceSmokeTest {

    @Test
    fun rustCoreLoadsAndAnswersOnDevice() {
        when (val result = coreHandleSmoke()) {
            is RustCoreSmokeResult.Ok ->
                assertTrue(
                    "unexpected health: ${result.health}",
                    result.health.contains("wc-bindings"),
                )
            is RustCoreSmokeResult.Failed ->
                fail("Rust core unavailable on device: ${result.code} ${result.message}")
        }
    }

    @Test
    fun rustCoreSmokeIsRepeatable() {
        // Construct/use/close three times: a handle leak or one-shot
        // load failure must surface here, not in production use.
        repeat(3) { attempt ->
            val result = coreHandleSmoke()
            assertTrue(
                "attempt $attempt failed: $result",
                result is RustCoreSmokeResult.Ok,
            )
        }
    }
}
