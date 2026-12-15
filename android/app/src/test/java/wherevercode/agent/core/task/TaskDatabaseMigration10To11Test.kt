package wherevercode.agent.core.task

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Migration test 10 -> 11 (ACP thought column, 2026-12-15), Robolectric.
 *
 * Builds a v10-shaped `conversation_messages` table (no `thought`
 * column) with an old message row, runs MIGRATION_10_11 directly, and
 * proves the old row survives with thought defaulting to '' and new
 * rows can store thought. The full Room schema validation for v11 is
 * covered by the other migration tests reopening through Room with
 * MIGRATION_10_11 in the chain.
 */
@RunWith(RobolectricTestRunner::class)
class TaskDatabaseMigration10To11Test {
    private val dbName = "migration-10-to-11-test.db"
    private var helper: SupportSQLiteOpenHelper? = null

    @After
    fun tearDown() {
        helper?.close()
        RuntimeEnvironment.getApplication().deleteDatabase(dbName)
    }

    @Test
    fun `v10 message survives 10 to 11 with empty thought default`() {
        val context = RuntimeEnvironment.getApplication()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    // v10 shape: conversation_messages without thought.
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS conversation_messages (" +
                            "id TEXT NOT NULL, conversationId TEXT NOT NULL, " +
                            "role TEXT NOT NULL, content TEXT NOT NULL, " +
                            "source TEXT NOT NULL, createdAtEpochSeconds INTEGER NOT NULL, " +
                            "taskId TEXT, toolCallsJson TEXT NOT NULL DEFAULT '[]', " +
                            "toolCallId TEXT, PRIMARY KEY(id))",
                    )
                    db.execSQL(
                        "INSERT INTO conversation_messages " +
                            "(id, conversationId, role, content, source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId) " +
                            "VALUES ('m1', 'c1', 'assistant', '旧回复', 'chat', 2, NULL, '[]', NULL)",
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper!!.writableDatabase

        TaskDatabase.MIGRATION_10_11.migrate(db)

        db.query("SELECT content, thought FROM conversation_messages WHERE id = 'm1'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("旧回复", c.getString(0))
            assertEquals("", c.getString(1))
        }
        db.execSQL(
            "INSERT INTO conversation_messages " +
                "(id, conversationId, role, content, source, createdAtEpochSeconds, taskId, toolCallsJson, toolCallId, thought) " +
                "VALUES ('m2', 'c1', 'assistant', '新回复', 'chat', 3, NULL, '[]', NULL, 'thinking aloud')",
        )
        db.query("SELECT thought FROM conversation_messages WHERE id = 'm2'").use { c ->
            assertEquals(true, c.moveToFirst())
            assertEquals("thinking aloud", c.getString(0))
        }
    }
}
