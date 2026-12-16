package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class KeystoreTokensTest {
    private class FakeStore : TokenStore {
        val values = mutableMapOf<String, String>()
        var failWrites = false
        var corruptReads = false
        override fun read(name: String): String? =
            if (corruptReads) values[name]?.plus("-corrupt") else values[name]

        override fun write(name: String, value: String) {
            if (failWrites) throw IllegalStateException("keystore unavailable")
            values[name] = value
        }

        override fun delete(name: String) {
            values.remove(name)
        }
    }

    private class FakeStages : MigrationStageStore {
        val stages = mutableMapOf<String, KeystoreTokens.Stage>()
        override fun load(name: String): KeystoreTokens.Stage =
            stages[name] ?: KeystoreTokens.Stage.PENDING

        override fun save(name: String, stage: KeystoreTokens.Stage) {
            stages[name] = stage
        }
    }

    @Test
    fun migrationMovesTokenAndDeletesLegacyOnlyAfterConfirm() {
        val secure = FakeStore()
        val legacy = FakeStore().apply { values["token"] = "secret-value" }
        val stages = FakeStages()
        val stage = TokenMigration(secure, legacy, stages).migrate("token")
        assertEquals(KeystoreTokens.Stage.OLD_DELETED, stage)
        assertEquals("secret-value", secure.values["token"])
        assertNull(legacy.values["token"])
        // Idempotent: a second run is a no-op.
        assertEquals(
            KeystoreTokens.Stage.OLD_DELETED,
            TokenMigration(secure, legacy, stages).migrate("token"),
        )
        assertEquals("secret-value", secure.values["token"])
    }

    @Test
    fun keystoreFailureKeepsLegacyAndStagePending() {
        val secure = FakeStore().apply { failWrites = true }
        val legacy = FakeStore().apply { values["token"] = "secret-value" }
        val stages = FakeStages()
        try {
            TokenMigration(secure, legacy, stages).migrate("token")
            fail("expected keystore failure to propagate")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals("secret-value", legacy.values["token"])
        assertEquals(KeystoreTokens.Stage.PENDING, stages.load("token"))

        // Once the Keystore recovers, the same migration completes.
        secure.failWrites = false
        assertEquals(
            KeystoreTokens.Stage.OLD_DELETED,
            TokenMigration(secure, legacy, stages).migrate("token"),
        )
        assertNull(legacy.values["token"])
    }

    @Test
    fun readBackMismatchKeepsLegacyCredential() {
        val secure = FakeStore().apply { corruptReads = true }
        val legacy = FakeStore().apply { values["token"] = "secret-value" }
        val stages = FakeStages()
        try {
            TokenMigration(secure, legacy, stages).migrate("token")
            fail("expected read-back mismatch to abort migration")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals("secret-value", legacy.values["token"])
        assertEquals(KeystoreTokens.Stage.KEYSTORE_WRITTEN, stages.load("token"))
    }

    @Test
    fun resumeFromConfirmedStageOnlyDeletesLegacy() {
        val secure = FakeStore().apply { values["token"] = "secret-value" }
        val legacy = FakeStore().apply { values["token"] = "secret-value" }
        val stages = FakeStages().apply { stages["token"] = KeystoreTokens.Stage.CONFIRMED }
        assertEquals(
            KeystoreTokens.Stage.OLD_DELETED,
            TokenMigration(secure, legacy, stages).migrate("token"),
        )
        assertNull(legacy.values["token"])
        assertEquals("secret-value", secure.values["token"])
    }

    @Test
    fun noLegacyTokenCompletesImmediately() {
        val secure = FakeStore()
        val legacy = FakeStore()
        val stages = FakeStages()
        assertEquals(
            KeystoreTokens.Stage.OLD_DELETED,
            TokenMigration(secure, legacy, stages).migrate("token"),
        )
    }
}
