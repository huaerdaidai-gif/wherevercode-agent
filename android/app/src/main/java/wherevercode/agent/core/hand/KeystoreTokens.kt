package wherevercode.agent.core.hand

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest

/**
 * KeystoreTokens: token storage in Android Keystore-backed encrypted
 * preferences plus the idempotent legacy migration state machine
 * (owner muse2).
 *
 * Migration (docs/native-hand/SPEC.md, storage & backup):
 * pending -> keystore_written -> confirmed -> old_deleted. The stage is
 * persisted after every step, so a crash/restart resumes from the last
 * durable stage. The legacy (only) credential is never deleted before the
 * Keystore copy has been written *and* read back equal (confirmed). A
 * Keystore failure leaves the stage where it was and propagates, so the
 * caller can surface the error instead of silently losing the token.
 */
object KeystoreTokens {
    enum class Stage { PENDING, KEYSTORE_WRITTEN, CONFIRMED, OLD_DELETED }

    const val ENCRYPTED_PREFS_NAME = "hand_keystore_tokens"
    const val STAGE_PREFS_NAME = "hand_keystore_token_stages"

    /**
     * Migrate [tokenName] from a legacy plain SharedPreferences file into
     * Keystore-backed storage. Safe to call on every start: once the stage
     * reaches OLD_DELETED this is a no-op. Returns the final stage.
     */
    fun migrateLegacyToken(context: Context, legacyPrefsName: String, tokenName: String): Stage {
        val migration = TokenMigration(
            secure = EncryptedTokenStore(context.applicationContext),
            legacy = PlainPrefsTokenStore(context.applicationContext, legacyPrefsName),
            stages = PrefsStageStore(context.applicationContext),
        )
        return migration.migrate(tokenName)
    }

    fun readToken(context: Context, tokenName: String): String? =
        EncryptedTokenStore(context.applicationContext).read(tokenName)

    fun writeToken(context: Context, tokenName: String, value: String) {
        EncryptedTokenStore(context.applicationContext).write(tokenName, value)
    }

    fun deleteToken(context: Context, tokenName: String) {
        EncryptedTokenStore(context.applicationContext).delete(tokenName)
    }
}

/** Minimal token storage seam so the migration machine is unit-testable off-device. */
interface TokenStore {
    fun read(name: String): String?
    fun write(name: String, value: String)
    fun delete(name: String)
}

interface MigrationStageStore {
    fun load(name: String): KeystoreTokens.Stage
    fun save(name: String, stage: KeystoreTokens.Stage)
}

/**
 * The migration state machine itself, independent of Android. All steps run
 * under one monitor so concurrent migrate() calls for the same token
 * linearize instead of interleaving write/delete.
 */
class TokenMigration(
    private val secure: TokenStore,
    private val legacy: TokenStore,
    private val stages: MigrationStageStore,
) {
    @Synchronized
    fun migrate(name: String): KeystoreTokens.Stage {
        var stage = stages.load(name)
        if (stage == KeystoreTokens.Stage.OLD_DELETED) return stage

        val legacyValue = legacy.read(name)
        if (legacyValue == null) {
            if (stage == KeystoreTokens.Stage.PENDING) {
                // Nothing was ever migrated and there is nothing to migrate.
                stages.save(name, KeystoreTokens.Stage.OLD_DELETED)
                return KeystoreTokens.Stage.OLD_DELETED
            }
            // A previous run already wrote (KEYSTORE_WRITTEN) or confirmed
            // (CONFIRMED) the secure copy and the legacy value is gone, so
            // the secure copy is the only credential. Re-verify it still
            // reads back before declaring completion: if the Keystore key
            // was cleared/invalidated after CONFIRMED was persisted, fail
            // closed and keep the stage so the loss is surfaced (and the
            // state stays recoverable) instead of marking OLD_DELETED over
            // a missing credential. A throwing secure.read propagates the
            // same way, with the stage unchanged.
            val secureValue = secure.read(name)
            check(!secureValue.isNullOrEmpty()) {
                "keystore token copy missing for $name at stage $stage " +
                    "with no legacy credential; migration not completed"
            }
            stages.save(name, KeystoreTokens.Stage.OLD_DELETED)
            return KeystoreTokens.Stage.OLD_DELETED
        }

        if (stage == KeystoreTokens.Stage.PENDING) {
            // Throws on Keystore failure: stage stays PENDING, legacy intact.
            secure.write(name, legacyValue)
            stage = KeystoreTokens.Stage.KEYSTORE_WRITTEN
            stages.save(name, stage)
        }

        if (stage == KeystoreTokens.Stage.KEYSTORE_WRITTEN) {
            val readBack = secure.read(name)
            check(readBack != null && constantTimeEquals(readBack, legacyValue)) {
                "keystore token read-back mismatch for $name; legacy credential kept"
            }
            stage = KeystoreTokens.Stage.CONFIRMED
            stages.save(name, stage)
        }

        if (stage == KeystoreTokens.Stage.CONFIRMED) {
            // Re-verify the Keystore copy immediately before deleting the
            // legacy credential, even when CONFIRMED was persisted by a
            // previous run: the Keystore key may have been cleared or
            // invalidated since, and deleting legacy then would destroy
            // the only remaining credential. On mismatch/missing/throw,
            // keep legacy and stay at CONFIRMED (fail closed).
            val readBack = secure.read(name)
            check(readBack != null && constantTimeEquals(readBack, legacyValue)) {
                "keystore token re-verification failed for $name at CONFIRMED; " +
                    "legacy credential kept"
            }
            legacy.delete(name)
            stage = KeystoreTokens.Stage.OLD_DELETED
            stages.save(name, stage)
        }
        return stage
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

/** Keystore-backed store: AES-256-GCM master key in AndroidKeyStore. */
class EncryptedTokenStore(context: Context) : TokenStore {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        KeystoreTokens.ENCRYPTED_PREFS_NAME,
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun read(name: String): String? = prefs.getString(name, null)

    override fun write(name: String, value: String) {
        // commit(), not apply(): the migration stage machine relies on the
        // write being durable before it records KEYSTORE_WRITTEN.
        check(prefs.edit().putString(name, value).commit()) { "keystore token write failed for $name" }
    }

    override fun delete(name: String) {
        check(prefs.edit().remove(name).commit()) { "keystore token delete failed for $name" }
    }
}

/** Legacy plain preferences, read/delete only during migration. */
class PlainPrefsTokenStore(context: Context, prefsName: String) : TokenStore {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun read(name: String): String? = prefs.getString(name, null)

    override fun write(name: String, value: String) {
        check(prefs.edit().putString(name, value).commit()) { "legacy token write failed for $name" }
    }

    override fun delete(name: String) {
        check(prefs.edit().remove(name).commit()) { "legacy token delete failed for $name" }
    }
}

/**
 * Stage markers only (no token material), so plain preferences are fine;
 * commit() keeps each stage durable before the next step runs.
 */
class PrefsStageStore(context: Context) : MigrationStageStore {
    private val prefs = context.getSharedPreferences(KeystoreTokens.STAGE_PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(name: String): KeystoreTokens.Stage {
        val raw = prefs.getString(name, null) ?: return KeystoreTokens.Stage.PENDING
        return try {
            KeystoreTokens.Stage.valueOf(raw)
        } catch (_: IllegalArgumentException) {
            KeystoreTokens.Stage.PENDING
        }
    }

    override fun save(name: String, stage: KeystoreTokens.Stage) {
        check(prefs.edit().putString(name, stage.name).commit()) { "migration stage save failed for $name" }
    }
}
