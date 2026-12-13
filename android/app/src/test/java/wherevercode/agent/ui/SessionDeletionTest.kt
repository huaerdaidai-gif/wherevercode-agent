package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.brain.InMemoryConversationStore
import wherevercode.agent.brain.Message

/**
 * 删除真删/假成功判定：真实存储行为，不测字符串。
 * 存储抛错或删后仍在必须 FAILED，调用方据此不报已删除、
 * 不清快照、不切走当前会话。
 */
class SessionDeletionTest {

    private fun storeWithConversation(): Pair<InMemoryConversationStore, String> {
        val store = InMemoryConversationStore()
        val conversation = store.createConversation(null, "默认对话")
        store.addMessage(
            Message(
                id = "m1",
                conversationId = conversation.id,
                role = "user",
                content = "你好",
                source = "user",
                createdAtEpochSeconds = 1_700_000_000L,
            ),
        )
        return store to conversation.id
    }

    @Test
    fun `real delete removes conversation and messages`() {
        val (store, id) = storeWithConversation()
        val outcome = SessionDeletion.deleteAll(
            listOf(id),
            deleteOne = { store.deleteConversation(it) },
            stillExists = { store.getConversation(it) != null },
        )
        assertEquals(SessionDeletionOutcome.DELETED, outcome)
        assertNull(store.getConversation(id))
        assertTrue(store.listMessages(id).isEmpty())
        assertTrue(store.listConversations().isEmpty())
    }

    @Test
    fun `deleting a missing conversation is already gone not failure`() {
        val store = InMemoryConversationStore()
        val outcome = SessionDeletion.deleteAll(
            listOf("missing"),
            deleteOne = { store.deleteConversation(it) },
            stillExists = { store.getConversation(it) != null },
        )
        assertEquals(SessionDeletionOutcome.ALREADY_GONE, outcome)
    }

    @Test
    fun `storage failure is failed and record remains for history restore`() {
        val (store, id) = storeWithConversation()
        val outcome = SessionDeletion.deleteAll(
            listOf(id),
            deleteOne = { throw IllegalStateException("disk full") },
            stillExists = { store.getConversation(it) != null },
        )
        assertEquals(SessionDeletionOutcome.FAILED, outcome)
        // Nothing was hidden: history still restores the conversation.
        assertEquals("默认对话", store.getConversation(id)?.title)
        assertEquals(1, store.listMessages(id).size)
    }

    @Test
    fun `delete that leaves the row behind is failed not fake success`() {
        val (store, id) = storeWithConversation()
        val outcome = SessionDeletion.deleteAll(
            listOf(id),
            deleteOne = { true },
            stillExists = { store.getConversation(it) != null },
        )
        assertEquals(SessionDeletionOutcome.FAILED, outcome)
    }

    @Test
    fun `unverifiable delete is failed`() {
        val (store, id) = storeWithConversation()
        val outcome = SessionDeletion.deleteAll(
            listOf(id),
            deleteOne = { store.deleteConversation(it) },
            stillExists = { throw IllegalStateException("read failed") },
        )
        assertEquals(SessionDeletionOutcome.FAILED, outcome)
    }

    @Test
    fun `conversation can be recreated under a new id after delete`() {
        val (store, id) = storeWithConversation()
        SessionDeletion.deleteAll(
            listOf(id),
            deleteOne = { store.deleteConversation(it) },
            stillExists = { store.getConversation(it) != null },
        )
        val recreated = store.getOrCreateConversation(id, null, "新对话")
        assertEquals(id, recreated.id)
        assertEquals("新对话", recreated.title)
        assertTrue(store.listMessages(id).isEmpty())
        store.addMessage(
            Message(
                id = "m2",
                conversationId = id,
                role = "user",
                content = "重新开始",
                source = "user",
                createdAtEpochSeconds = 1_700_000_100L,
            ),
        )
        assertEquals(listOf("重新开始"), store.listMessages(id).map { it.content })
    }
}
