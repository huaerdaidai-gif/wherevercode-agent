package wherevercode.agent.core.platform.localcore

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/**
 * [LocalCoreStore] 的安卓 SQLite 实现（平台集成阶段1）。
 *
 * 用 framework SQLite（SQLiteOpenHelper），不带 Chaquopy、不加新依赖，
 * 也不动既有 Room 库（TaskDatabase）——本地平台核心独立一库
 * `local_platform_core.db`，schema 与服务端五表同名同义：
 * seats / channels / channel_members / messages / tasks / audit。
 * 工具档 tool_profile、assigned_reviewer_id、pool_claimed 等审批门
 * 字段原样保留，阶段3数据迁移可按列对账。
 *
 * 懒打开：构造不碰磁盘，[wherevercode.agent.core.platform.LocalPlatform.install]
 * 里装配不拖慢启动；首次读写才建库。单进程 synchronized 串行化，
 * 与 [LocalPlatformCore] 的写方法锁同口径。
 */
class SqliteLocalCoreStore private constructor(
    private val openDb: () -> SQLiteDatabase,
    private val closeDb: (SQLiteDatabase?) -> Unit,
) : LocalCoreStore {

    /** App 内正路：filesDir 下 local_platform_core.db。 */
    constructor(context: Context) : this(
        CoreDbHelper(context.applicationContext, DB_NAME),
    )

    private constructor(helper: CoreDbHelper) : this(
        openDb = { helper.writableDatabase },
        closeDb = { helper.close() },
    )

    private val lock = Any()
    private var txDepth = 0
    private var cachedDb: SQLiteDatabase? = null

    private val db: SQLiteDatabase
        get() = cachedDb ?: openDb().also { cachedDb = it }

    fun close() = synchronized(lock) {
        closeDb(cachedDb)
        cachedDb = null
    }


    override fun <T> transaction(block: () -> T): T = synchronized(lock) {
        if (txDepth > 0) return block() // 同线程重入：外层事务统一提交/回滚
        val database = db
        database.beginTransaction()
        txDepth++
        try {
            val result = block()
            database.setTransactionSuccessful()
            result
        } finally {
            txDepth--
            database.endTransaction()
        }
    }

    // ---- seats ---------------------------------------------------------

    override fun putSeat(seat: SeatRecord) = synchronized(lock) {
        db.insertWithOnConflict(TABLE_SEATS, null, ContentValues().apply {
            put("id", seat.id); put("name", seat.name); put("scopes", seat.scopes)
            put("roles", seat.roles); put("tool_profile", seat.toolProfile)
            put("enabled", if (seat.enabled) 1 else 0); put("created_at", seat.createdAt)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun seat(id: String): SeatRecord? = synchronized(lock) {
        db.query(TABLE_SEATS, null, "id=?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst()) c.toSeat() else null
        }
    }

    override fun seats(): List<SeatRecord> = synchronized(lock) {
        db.query(TABLE_SEATS, null, null, null, null, null, "created_at, id").use { c ->
            buildList { while (c.moveToNext()) add(c.toSeat()) }
        }
    }

    private fun Cursor.toSeat() = SeatRecord(
        id = str("id"), name = str("name"), scopes = str("scopes"),
        roles = str("roles"), toolProfile = str("tool_profile"),
        enabled = int("enabled") != 0, createdAt = dbl("created_at"),
    )

    // ---- channels / members ---------------------------------------------

    override fun putChannel(channel: ChannelRecord) = synchronized(lock) {
        db.insertWithOnConflict(TABLE_CHANNELS, null, ContentValues().apply {
            put("id", channel.id); put("name", channel.name); put("kind", channel.kind)
            put("join_policy", channel.joinPolicy)
            put("archived", if (channel.archived) 1 else 0)
            put("created_by", channel.createdBy); put("created_at", channel.createdAt)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun channel(id: String): ChannelRecord? = synchronized(lock) {
        db.query(TABLE_CHANNELS, null, "id=?", arrayOf(id), null, null, null).use { c ->
            if (c.moveToFirst()) c.toChannel() else null
        }
    }

    override fun channels(): List<ChannelRecord> = synchronized(lock) {
        db.query(TABLE_CHANNELS, null, null, null, null, null, "created_at, id").use { c ->
            buildList { while (c.moveToNext()) add(c.toChannel()) }
        }
    }

    private fun Cursor.toChannel() = ChannelRecord(
        id = str("id"), name = str("name"), kind = str("kind"),
        joinPolicy = str("join_policy"), archived = int("archived") != 0,
        createdBy = str("created_by"), createdAt = dbl("created_at"),
    )

    override fun putMember(member: ChannelMemberRecord) = synchronized(lock) {
        db.insertWithOnConflict(TABLE_MEMBERS, null, ContentValues().apply {
            put("channel_id", member.channelId); put("seat_id", member.seatId)
            put("role", member.role); put("joined_at", member.joinedAt)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun member(channelId: String, seatId: String): ChannelMemberRecord? = synchronized(lock) {
        db.query(
            TABLE_MEMBERS, null, "channel_id=? AND seat_id=?",
            arrayOf(channelId, seatId), null, null, null,
        ).use { c -> if (c.moveToFirst()) c.toMember() else null }
    }

    override fun members(channelId: String): List<ChannelMemberRecord> = synchronized(lock) {
        db.query(
            TABLE_MEMBERS, null, "channel_id=?", arrayOf(channelId),
            null, null, "joined_at, seat_id",
        ).use { c -> buildList { while (c.moveToNext()) add(c.toMember()) } }
    }

    private fun Cursor.toMember() = ChannelMemberRecord(
        channelId = str("channel_id"), seatId = str("seat_id"),
        role = str("role"), joinedAt = dbl("joined_at"),
    )

    // ---- messages --------------------------------------------------------

    override fun putMessage(message: MessageRecord) = synchronized(lock) {
        db.insertWithOnConflict(TABLE_MESSAGES, null, ContentValues().apply {
            put("id", message.id); put("channel_id", message.channelId)
            put("author_id", message.authorId); put("author_name", message.authorName)
            put("text", message.text); putNullable("reply_to", message.replyTo)
            put("created_at", message.createdAt)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun messages(channelId: String, limit: Int): List<MessageRecord> = synchronized(lock) {
        // 最近 limit 条、时间正序返回（与内存实现 takeLast 同口径）。
        db.query(
            TABLE_MESSAGES, null, "channel_id=?", arrayOf(channelId),
            null, null, "created_at DESC, id DESC", limit.toString(),
        ).use { c ->
            buildList { while (c.moveToNext()) add(c.toMessage()) }.reversed()
        }
    }

    private fun Cursor.toMessage() = MessageRecord(
        id = str("id"), channelId = str("channel_id"),
        authorId = str("author_id"), authorName = str("author_name"),
        text = str("text"), replyTo = strOrNull("reply_to"),
        createdAt = dbl("created_at"),
    )

    // ---- tasks -------------------------------------------------------------

    override fun putTask(task: CoreTaskRecord) = synchronized(lock) {
        db.insertWithOnConflict(TABLE_TASKS, null, ContentValues().apply {
            put("task_id", task.taskId); putNullable("channel_id", task.channelId)
            put("kind", task.kind); putNullable("parent_id", task.parentId)
            put("title", task.title); put("goal", task.goal); put("state", task.state)
            putNullable("assignee_id", task.assigneeId)
            putNullable("claimed_by_id", task.claimedById)
            putNullable("assigned_reviewer_id", task.assignedReviewerId)
            putNullable("dispatched_by_id", task.dispatchedById)
            put("pool_claimed", if (task.poolClaimed) 1 else 0)
            putNullable("summary", task.summary); putNullable("verdict", task.verdict)
            putNullable("feedback", task.feedback); putNullable("reviewer_id", task.reviewerId)
            put("created_by", task.createdBy)
            put("created_at", task.createdAt); put("updated_at", task.updatedAt)
            put("version", task.version)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun task(taskId: String): CoreTaskRecord? = synchronized(lock) {
        db.query(TABLE_TASKS, null, "task_id=?", arrayOf(taskId), null, null, null).use { c ->
            if (c.moveToFirst()) c.toTask() else null
        }
    }

    override fun tasks(): List<CoreTaskRecord> = synchronized(lock) {
        db.query(TABLE_TASKS, null, null, null, null, null, "created_at, task_id").use { c ->
            buildList { while (c.moveToNext()) add(c.toTask()) }
        }
    }

    private fun Cursor.toTask() = CoreTaskRecord(
        taskId = str("task_id"), channelId = strOrNull("channel_id"),
        kind = str("kind"), parentId = strOrNull("parent_id"),
        title = str("title"), goal = str("goal"), state = str("state"),
        assigneeId = strOrNull("assignee_id"), claimedById = strOrNull("claimed_by_id"),
        assignedReviewerId = strOrNull("assigned_reviewer_id"),
        dispatchedById = strOrNull("dispatched_by_id"),
        poolClaimed = int("pool_claimed") != 0,
        summary = strOrNull("summary"), verdict = strOrNull("verdict"),
        feedback = strOrNull("feedback"), reviewerId = strOrNull("reviewer_id"),
        createdBy = str("created_by"), createdAt = dbl("created_at"),
        updatedAt = dbl("updated_at"), version = int("version"),
    )

    // ---- audit ---------------------------------------------------------------

    override fun appendAudit(at: Double, actorId: String?, kind: String, targetId: String?, text: String) =
        synchronized(lock) {
            db.insert(TABLE_AUDIT, null, ContentValues().apply {
                put("at", at); putNullable("actor_id", actorId); put("kind", kind)
                putNullable("target_id", targetId); put("text", text)
            })
            Unit
        }

    override fun audit(limit: Int): List<AuditRecord> = synchronized(lock) {
        db.query(TABLE_AUDIT, null, null, null, null, null, "seq DESC", limit.toString()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        AuditRecord(
                            seq = c.long("seq"), at = c.dbl("at"),
                            actorId = c.strOrNull("actor_id"), kind = c.str("kind"),
                            targetId = c.strOrNull("target_id"), text = c.str("text"),
                        ),
                    )
                }
            }.reversed()
        }
    }

    // ---- helpers ---------------------------------------------------------------

    private fun Cursor.str(col: String): String = getString(getColumnIndexOrThrow(col)) ?: ""
    private fun Cursor.strOrNull(col: String): String? {
        val i = getColumnIndexOrThrow(col)
        return if (isNull(i)) null else getString(i)
    }
    private fun Cursor.int(col: String): Int = getInt(getColumnIndexOrThrow(col))
    private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))
    private fun Cursor.dbl(col: String): Double = getDouble(getColumnIndexOrThrow(col))

    private fun ContentValues.putNullable(col: String, value: String?) {
        if (value == null) putNull(col) else put(col, value)
    }

    private class CoreDbHelper(context: Context?, name: String?) :
        SQLiteOpenHelper(context, name, null, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) {
            SCHEMA.forEach { db.execSQL(it) }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 阶段1只有 v1；后续版本只许增列/增表（CREATE IF NOT EXISTS
            // 幂等重跑），不许 DROP 丢账本。
            SCHEMA.forEach { db.execSQL(it) }
        }
    }

    companion object {
        /**
         * 测试/迁移工具：指定文件路径（null=内存库）。不走
         * SQLiteOpenHelper——它要求非空 Context 才能解析路径，
         * 绝对路径直开 + 幂等 schema 与 helper 的 onCreate 同口径。
         */
        fun forFile(file: File?): SqliteLocalCoreStore = SqliteLocalCoreStore(
            openDb = {
                val database = if (file == null) {
                    SQLiteDatabase.openOrCreateDatabase(":memory:", null)
                } else {
                    file.parentFile?.mkdirs()
                    SQLiteDatabase.openOrCreateDatabase(file, null)
                }
                database.enableWriteAheadLogging()
                database.setForeignKeyConstraintsEnabled(true)
                SCHEMA.forEach { database.execSQL(it) }
                database
            },
            closeDb = { it?.close() },
        )

        const val DB_NAME = "local_platform_core.db"
        const val DB_VERSION = 1

        const val TABLE_SEATS = "seats"
        const val TABLE_CHANNELS = "channels"
        const val TABLE_MEMBERS = "channel_members"
        const val TABLE_MESSAGES = "messages"
        const val TABLE_TASKS = "tasks"
        const val TABLE_AUDIT = "audit"

        /** schema 与服务端同名同义；iOS 阶段1同规格以此为准。 */
        val SCHEMA: List<String> = listOf(
            """
            CREATE TABLE IF NOT EXISTS seats (
              id TEXT PRIMARY KEY, name TEXT NOT NULL,
              scopes TEXT NOT NULL DEFAULT 'agent',
              roles TEXT NOT NULL DEFAULT '',
              tool_profile TEXT NOT NULL DEFAULT '',
              enabled INTEGER NOT NULL DEFAULT 1,
              created_at REAL NOT NULL)
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS channels (
              id TEXT PRIMARY KEY, name TEXT NOT NULL,
              kind TEXT NOT NULL DEFAULT 'channel',
              join_policy TEXT NOT NULL DEFAULT 'restricted',
              archived INTEGER NOT NULL DEFAULT 0,
              created_by TEXT NOT NULL, created_at REAL NOT NULL)
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS channel_members (
              channel_id TEXT NOT NULL, seat_id TEXT NOT NULL,
              role TEXT NOT NULL DEFAULT 'member',
              joined_at REAL NOT NULL,
              PRIMARY KEY (channel_id, seat_id))
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS messages (
              id TEXT PRIMARY KEY, channel_id TEXT NOT NULL,
              author_id TEXT NOT NULL, author_name TEXT NOT NULL,
              text TEXT NOT NULL, reply_to TEXT,
              created_at REAL NOT NULL)
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_messages_channel ON messages(channel_id, created_at)",
            """
            CREATE TABLE IF NOT EXISTS tasks (
              task_id TEXT PRIMARY KEY, channel_id TEXT,
              kind TEXT NOT NULL DEFAULT 'work', parent_id TEXT,
              title TEXT NOT NULL, goal TEXT NOT NULL,
              state TEXT NOT NULL DEFAULT 'queued',
              assignee_id TEXT, claimed_by_id TEXT,
              assigned_reviewer_id TEXT, dispatched_by_id TEXT,
              pool_claimed INTEGER NOT NULL DEFAULT 0,
              summary TEXT, verdict TEXT, feedback TEXT, reviewer_id TEXT,
              created_by TEXT NOT NULL,
              created_at REAL NOT NULL, updated_at REAL NOT NULL,
              version INTEGER NOT NULL DEFAULT 1)
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_tasks_state ON tasks(state, assignee_id)",
            "CREATE INDEX IF NOT EXISTS idx_tasks_parent ON tasks(parent_id)",
            """
            CREATE TABLE IF NOT EXISTS audit (
              seq INTEGER PRIMARY KEY AUTOINCREMENT,
              at REAL NOT NULL, actor_id TEXT,
              kind TEXT NOT NULL, target_id TEXT, text TEXT NOT NULL)
            """.trimIndent(),
        )
    }
}
