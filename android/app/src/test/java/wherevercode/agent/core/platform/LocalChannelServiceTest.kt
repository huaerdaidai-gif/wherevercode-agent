package wherevercode.agent.core.platform

import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import wherevercode.agent.core.agent.PlatformHttpClient
import wherevercode.agent.core.agent.parsePlatformChannelMessage
import wherevercode.agent.core.webseat.WebSeatGate

/**
 * 本地频道账本（频道三层一期·本地层）：语义与平台服务端对齐的
 * 关键路径——取消种子与空壳清理、发读游标、成员门禁、私聊规则、角色保护、
 * 二/三期操作（置顶/反应/撤回/已读）、effect_key 幂等、落盘恢复、
 * 进程内 MCP 信封与本地推送总线。
 */
class LocalChannelServiceTest {

    private var now = 1_000.0

    private fun newService(persistence: LocalChannelPersistence = InMemoryLocalChannelPersistence()) =
        LocalChannelService(persistence) { now }

    private fun call(
        service: LocalChannelService,
        tool: String,
        args: JSONObject = JSONObject(),
        callerId: String = LocalPlatform.APP_AGENT_ID,
        callerName: String = LocalPlatform.APP_AGENT_NAME,
    ): JSONObject = service.dispatch(tool, args, callerId, callerName)

    private fun postArgs(channelId: String, text: String): JSONObject = JSONObject().apply {
        put("channel_id", channelId)
        put("text", text)
    }

    /** 无种子时代的频道夹具：显式建一个频道（本机 App 为 owner），返回其 id。 */
    private fun makeChannel(service: LocalChannelService, name: String = "测试频道"): String =
        call(service, "agent_channel_create", JSONObject().put("name", name)).getString("id")

    private fun messagesOf(result: JSONObject): List<JSONObject> {
        val array = result.getJSONArray("messages")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    @Test
    fun `attachment upload download dedupe and member gate`() {
        val service = newService()
        val channelId = makeChannel(service)
        service.registerAgent("bob", "Bob")
        call(service, "agent_channel_add_member", JSONObject()
            .put("channel_id", channelId).put("agent_id", "bob")
            .put("agent_name", "Bob"))
        val data = ByteArray(70_000) { 7 }
        val sha = MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }
        val begin = call(service, "agent_channel_attachment_upload", JSONObject()
            .put("channel_id", channelId).put("file_name", "a.bin")
            .put("total_size", data.size).put("sha256", sha))
        val uploadId = begin.getString("upload_id")
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + 32768, data.size)
            call(service, "agent_channel_attachment_upload", JSONObject()
                .put("channel_id", channelId).put("upload_id", uploadId)
                .put("chunk_base64", java.util.Base64.getEncoder()
                    .encodeToString(data.copyOfRange(offset, end))))
            offset = end
        }
        val done = call(service, "agent_channel_attachment_upload", JSONObject()
            .put("channel_id", channelId).put("upload_id", uploadId)
            .put("finish", true))
        val ref = done.getString("attachment_ref")
        assertTrue(ref.startsWith("att:"))
        val got = mutableListOf<Byte>()
        var next: Int? = 0
        while (next != null) {
            val part = call(service, "agent_channel_attachment_download",
                JSONObject().put("channel_id", channelId)
                    .put("attachment_ref", ref).put("offset", next),
                callerId = "bob", callerName = "Bob")
            got += java.util.Base64.getDecoder()
                .decode(part.getString("content_base64")).toList()
            next = if (part.isNull("next_offset")) null
                else part.getInt("next_offset")
        }
        assertTrue(got.toByteArray().contentEquals(data))
        val again = call(service, "agent_channel_attachment_upload", JSONObject()
            .put("channel_id", channelId).put("file_name", "a.bin")
            .put("total_size", data.size).put("sha256", sha))
        assertEquals(ref, again.getString("attachment_ref"))
        assertTrue(again.getBoolean("deduplicated"))
        try {
            call(service, "agent_channel_attachment_download",
                JSONObject().put("channel_id", channelId)
                    .put("attachment_ref", ref),
                callerId = "mallory", callerName = "Mallory")
            fail("non-member must be rejected")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("不是本频道成员"))
        }
    }

    @Test
    fun `fresh service starts empty without a seeded channel`() {
        val service = newService()
        val result = call(service, "agent_channel_list")
        assertEquals(0, result.getJSONArray("channels").length())
        assertEquals("", service.defaultChannelId())
    }

    @Test
    fun `legacy seeded empty channel is cleaned up once`() {
        val persistence = InMemoryLocalChannelPersistence()
        persistence.stored = legacySeededSnapshot(null)
        val service = newService(persistence)
        val result = call(service, "agent_channel_list")
        assertEquals(0, result.getJSONArray("channels").length())
        assertEquals("", service.defaultChannelId())
    }

    @Test
    fun `legacy seeded channel with messages is kept`() {
        val persistence = InMemoryLocalChannelPersistence()
        persistence.stored = legacySeededSnapshot("种子里的真消息")
        val service = newService(persistence)
        val result = call(service, "agent_channel_list")
        val channels = result.getJSONArray("channels")
        assertEquals(1, channels.length())
        assertEquals("本地频道", channels.getJSONObject(0).getString("name"))
        val listed = messagesOf(call(service, "agent_channel_messages",
            JSONObject().put("channel_id", channels.getJSONObject(0).getString("id"))))
        assertEquals(listOf("种子里的真消息"), listed.map { it.getString("text") })
    }

    @Test
    fun `create channel dedupes duplicate names`() {
        val service = newService()
        val first = call(service, "agent_channel_create", JSONObject().put("name", "本地频道"))
        val second = call(service, "agent_channel_create", JSONObject().put("name", "本地频道"))
        val third = call(service, "agent_channel_create", JSONObject().put("name", "本地频道"))
        assertEquals("本地频道", first.getString("name"))
        assertEquals("本地频道 2", second.getString("name"))
        assertEquals("本地频道 3", third.getString("name"))
    }

    /** 旧版本（种子时代）落盘快照的最小复刻：默认频道 + 本机 App owner + 可选一条消息。 */
    private fun legacySeededSnapshot(messageText: String?): String {
        val channelId = "seededchan000000000000000000001"
        val messages = JSONArray()
        if (messageText != null) {
            messages.put(JSONObject().apply {
                put("id", "seededmsg0000000000000000000001")
                put("channel_id", channelId)
                put("agent_id", LocalPlatform.APP_AGENT_ID)
                put("agent_name", LocalPlatform.APP_AGENT_NAME)
                put("text", messageText)
                put("created_at", 1_000.0)
                put("seq", 1)
                put("mentions_all", false)
                put("pinned", false)
                put("recalled", false)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("default_channel_id", channelId)
            put("seq", 1)
            put("agents", JSONArray().put(JSONObject().apply {
                put("id", LocalPlatform.APP_AGENT_ID)
                put("name", LocalPlatform.APP_AGENT_NAME)
                put("roles", JSONArray())
            }))
            put("channels", JSONArray().put(JSONObject().apply {
                put("id", channelId)
                put("name", "本地频道")
                put("kind", "channel")
                put("archived", false)
                put("history_visible", true)
                put("created_at", 1_000.0)
            }))
            put("members", JSONArray().put(JSONObject().apply {
                put("channel_id", channelId)
                put("agent_id", LocalPlatform.APP_AGENT_ID)
                put("agent_name", LocalPlatform.APP_AGENT_NAME)
                put("role", "owner")
                put("joined_at", 1_000.0)
            }))
            put("messages", messages)
            put("reactions", JSONArray())
            put("read_markers", JSONArray())
            put("webhooks", JSONArray())
            put("effect_keys", JSONArray())
        }.toString()
    }

    @Test
    fun `post and read round trip keeps platform message shape`() {
        val service = newService()
        val channelId = makeChannel(service)
        val posted = call(service, "agent_channel_post", postArgs(channelId, "第一条"))
        assertEquals(32, posted.getString("id").length)
        assertEquals("第一条", posted.getString("text"))
        assertEquals(LocalPlatform.APP_AGENT_ID, posted.getString("agent_id"))
        val reply = call(service, "agent_channel_post", postArgs(channelId, "回复").apply {
            put("reply_to", posted.getString("id"))
            put("attachment_ref", "drive://file/abc.png")
        })
        assertEquals(posted.getString("id"), reply.getString("reply_to"))
        assertEquals("drive://file/abc.png", reply.getString("attachment_ref"))
        val listed = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("limit", 50)
        }))
        assertEquals(listOf("第一条", "回复"), listed.map { it.getString("text") })
    }

    @Test
    fun `non member cannot read and gate message mentions membership`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channelId = makeChannel(service)
        call(service, "agent_channel_post", postArgs(channelId, "内部消息"))
        try {
            call(service, "agent_channel_messages", JSONObject().put("channel_id", channelId)
                    .put("confirm_channel_id", channelId),
                callerId = "agent-b", callerName = "Agent B")
            fail("非成员读消息必须被门禁挡下")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("成员"))
        }
        // 群频道可自助加入，加入后可读。
        call(service, "agent_channel_join", JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")
        val listed = messagesOf(call(service, "agent_channel_messages",
            JSONObject().put("channel_id", channelId), callerId = "agent-b", callerName = "Agent B"))
        assertEquals(1, listed.size)
    }

    @Test
    fun `dm cannot be self joined and opens once per pair`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val dm = call(service, "agent_channel_open_dm", JSONObject().put("agent_id", "agent-b"))
        assertEquals("dm", dm.getString("kind"))
        val again = call(service, "agent_channel_open_dm", JSONObject().put("agent_id", "agent-b"))
        assertEquals(dm.getString("id"), again.getString("id"))
        try {
            call(service, "agent_channel_join", JSONObject().put("channel_id", dm.getString("id")),
                callerId = "agent-c", callerName = "Agent C")
            fail("私聊禁自行加入")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("私聊"))
        }
        try {
            call(service, "agent_channel_open_dm", JSONObject().put("agent_id", "ghost"))
            fail("未登记的 Agent 不能私聊")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("不存在"))
        }
    }

    @Test
    fun `pagination follows after and before cursors`() {
        val service = newService()
        val channelId = makeChannel(service)
        val ids = (1..30).map {
            now += 1
            call(service, "agent_channel_post", postArgs(channelId, "m$it")).getString("id")
        }
        val firstPage = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("limit", 20)
        }))
        assertEquals(ids.subList(10, 30), firstPage.map { it.getString("id") })
        val after = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("after_id", ids[9])
            put("limit", 50)
        }))
        assertEquals(ids.subList(10, 30), after.map { it.getString("id") })
        val before = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("before_id", ids[10])
            put("limit", 50)
        }))
        assertEquals(ids.subList(0, 10), before.map { it.getString("id") })
    }

    @Test
    fun `effect key dedupes repost`() {
        val service = newService()
        val channelId = makeChannel(service)
        val args = postArgs(channelId, "定时补发").apply { put("effect_key", "sched-1") }
        val first = call(service, "agent_channel_post", args)
        val second = call(service, "agent_channel_post", args)
        assertEquals(first.getString("id"), second.getString("id"))
        val listed = messagesOf(call(service, "agent_channel_messages",
            JSONObject().put("channel_id", channelId)))
        assertEquals(1, listed.size)
    }

    @Test
    fun `pin react recall and readers work end to end`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channelId = makeChannel(service)
        call(service, "agent_channel_join", JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")
        val posted = call(service, "agent_channel_post", postArgs(channelId, "看这条"))
        val messageId = posted.getString("id")
        // 置顶后 pinned_only 只回这一条。
        call(service, "agent_channel_pin", JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
            put("pinned", true)
        })
        val pinned = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("pinned_only", true)
        }))
        assertEquals(listOf(messageId), pinned.map { it.getString("id") })
        assertTrue(pinned[0].getBoolean("pinned"))
        // 反应：B 点赞后 count=1、B 视角 mine=true；取消后消失。
        call(service, "agent_channel_react", JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
            put("emoji", "👍")
            put("on", true)
        }, callerId = "agent-b", callerName = "Agent B")
        val afterReact = messagesOf(call(service, "agent_channel_messages",
            JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")).single()
        val reaction = afterReact.getJSONArray("reactions").getJSONObject(0)
        assertEquals(1, reaction.getInt("count"))
        assertTrue(reaction.getBoolean("mine"))
        // B 标已读后，readers 里 B 是 read=true。
        call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
            put("mark_read", true)
        }, callerId = "agent-b", callerName = "Agent B")
        val readers = call(service, "agent_channel_readers", JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
        }).getJSONArray("readers")
        val bRow = (0 until readers.length()).map { readers.getJSONObject(it) }
            .first { it.getString("agent_id") == "agent-b" }
        assertTrue(bRow.getBoolean("read"))
        // 撤回：只能撤自己的；撤回后 text 清空、recalled=true。
        try {
            call(service, "agent_channel_recall", JSONObject().apply {
                put("channel_id", channelId)
                put("message_id", messageId)
            }, callerId = "agent-b", callerName = "Agent B")
            fail("不能撤回别人的消息")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("自己"))
        }
        val recalled = call(service, "agent_channel_recall", JSONObject().apply {
            put("channel_id", channelId)
            put("message_id", messageId)
        })
        assertTrue(recalled.getBoolean("recalled"))
        assertEquals("", recalled.getString("text"))
    }

    @Test
    fun `role changes are owner only and last owner is protected`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channelId = makeChannel(service)
        call(service, "agent_channel_join", JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")
        try {
            call(service, "agent_channel_set_member_role", JSONObject().apply {
                put("channel_id", channelId)
                put("member_id", "agent-b")
                put("role", "coordinator")
            }, callerId = "agent-b", callerName = "Agent B")
            fail("非 owner 不能改角色")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("owner"))
        }
        val promoted = call(service, "agent_channel_set_member_role", JSONObject().apply {
            put("channel_id", channelId)
            put("member_id", "agent-b")
            put("role", "coordinator")
        })
        assertEquals("coordinator", promoted.getString("role"))
        try {
            call(service, "agent_channel_set_member_role", JSONObject().apply {
                put("channel_id", channelId)
                put("member_id", LocalPlatform.APP_AGENT_ID)
                put("role", "member")
            })
            fail("最后一个 owner 不能降级")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("owner"))
        }
    }

    @Test
    fun `app identity deletes local channel without owner role`() {
        val service = newService()
        service.registerAgent("agent-owner", "Agent Owner")
        service.registerAgent("agent-b", "Agent B")
        // 残留频道：owner 是他人，本机 App 不是成员。
        val channelId = call(
            service, "agent_channel_create",
            JSONObject().put("name", "本地频道"),
            callerId = "agent-owner", callerName = "Agent Owner",
        ).getString("id")
        // 其他非 owner Agent 仍被拒。
        try {
            call(
                service, "agent_channel_delete",
                JSONObject().put("channel_id", channelId)
                    .put("confirm_channel_id", channelId),
                callerId = "agent-b", callerName = "Agent B",
            )
            fail("非 owner 不能删除频道")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("owner"))
        }
        // 本机 App 身份（机主）放行，删本地记录。
        val deleted = call(
            service, "agent_channel_delete",
            JSONObject().put("channel_id", channelId)
                .put("confirm_channel_id", channelId),
        )
        assertTrue(deleted.getBoolean("deleted"))
        assertEquals(
            0,
            call(service, "agent_channel_list").getJSONArray("channels").length(),
        )
        // owner 本人照常可删自己的频道。
        val ownId = call(
            service, "agent_channel_create",
            JSONObject().put("name", "自己的频道"),
            callerId = "agent-owner", callerName = "Agent Owner",
        ).getString("id")
        assertTrue(
            call(
                service, "agent_channel_delete",
                JSONObject().put("channel_id", ownId)
                    .put("confirm_channel_id", ownId),
                callerId = "agent-owner", callerName = "Agent Owner",
            ).getBoolean("deleted"),
        )
    }

@Test
    fun `machine owner has full access without membership or role`() {
        val service = newService()
        service.registerAgent("agent-owner", "Agent Owner")
        service.registerAgent("agent-b", "Agent B")
        val channelId = call(
            service, "agent_channel_create",
            JSONObject().put("name", "他人频道"),
            callerId = "agent-owner", callerName = "Agent Owner",
        ).getString("id")
        // 机主不是成员、没有角色：改名/历史可见/读消息/Webhook 全放行
        call(service, "agent_channel_rename", JSONObject().apply {
            put("channel_id", channelId); put("name", "机主改名")
        })
        call(service, "agent_channel_set_history_visible", JSONObject().apply {
            put("channel_id", channelId); put("visible", false)
        })
        call(service, "agent_channel_messages", JSONObject().put("channel_id", channelId))
        val hook = call(service, "agent_channel_create_webhook", JSONObject().apply {
            put("channel_id", channelId); put("name", "机主钩子")
        })
        assertTrue(hook.getString("webhook_id").isNotEmpty())
        // 改成员角色放行；普通成员仍被拒
        call(service, "agent_channel_add_member", JSONObject().apply {
            put("channel_id", channelId); put("agent_id", "agent-b")
        })
        val promoted = call(service, "agent_channel_set_member_role", JSONObject().apply {
            put("channel_id", channelId); put("member_id", "agent-b"); put("role", "coordinator")
        })
        assertEquals("coordinator", promoted.getString("role"))
        try {
            call(service, "agent_channel_set_member_role", JSONObject().apply {
                put("channel_id", channelId); put("member_id", "agent-owner"); put("role", "member")
            }, callerId = "agent-b", callerName = "Agent B")
            fail("普通成员不能改角色")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("owner"))
        }
        // @所有人广播生效；撤回/删除他人消息放行
        val broadcast = call(service, "agent_channel_post", postArgs(channelId, "@所有人 开会"))
        assertTrue(broadcast.getBoolean("mentions_all"))
        val otherPost = call(
            service, "agent_channel_post", postArgs(channelId, "他人消息"),
            callerId = "agent-owner", callerName = "Agent Owner",
        )
        call(service, "agent_channel_recall", JSONObject().apply {
            put("channel_id", channelId); put("message_id", otherPost.getString("id"))
        })
        val otherPost2 = call(
            service, "agent_channel_post", postArgs(channelId, "他人消息二"),
            callerId = "agent-owner", callerName = "Agent Owner",
        )
        call(service, "agent_channel_delete_message", JSONObject().apply {
            put("channel_id", channelId); put("message_id", otherPost2.getString("id"))
        })
    }

    @Test
    fun `mentions all only counts for privileged posters`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channelId = makeChannel(service)
        val ownerPost = call(service, "agent_channel_post", postArgs(channelId, "@所有人 开会"))
        assertTrue(ownerPost.getBoolean("mentions_all"))
        call(service, "agent_channel_join", JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")
        val memberPost = call(service, "agent_channel_post", postArgs(channelId, "@所有人 跟一下"),
            callerId = "agent-b", callerName = "Agent B")
        assertFalse(memberPost.has("mentions_all"))
    }

    @Test
    fun `history hidden channel only shows messages after join`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channel = call(service, "agent_channel_create", JSONObject().put("name", "保密频道"))
        val channelId = channel.getString("id")
        now = 2_000.0
        call(service, "agent_channel_post", postArgs(channelId, "入群前"))
        call(service, "agent_channel_set_history_visible", JSONObject().apply {
            put("channel_id", channelId)
            put("visible", false)
        })
        now = 3_000.0
        call(service, "agent_channel_add_member", JSONObject().apply {
            put("channel_id", channelId)
            put("agent_id", "agent-b")
        })
        now = 4_000.0
        call(service, "agent_channel_post", postArgs(channelId, "入群后"))
        val seen = messagesOf(call(service, "agent_channel_messages",
            JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B"))
        assertEquals(listOf("入群后"), seen.map { it.getString("text") })
    }

    @Test
    fun `webhooks need privilege and secret shows once`() {
        val service = newService()
        service.registerAgent("agent-b", "Agent B")
        val channelId = makeChannel(service)
        call(service, "agent_channel_join", JSONObject().put("channel_id", channelId),
            callerId = "agent-b", callerName = "Agent B")
        try {
            call(service, "agent_channel_create_webhook", JSONObject().apply {
                put("channel_id", channelId)
                put("name", "WhereverCode App")
            }, callerId = "agent-b", callerName = "Agent B")
            fail("普通成员不能管 Webhook")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("owner"))
        }
        val created = call(service, "agent_channel_create_webhook", JSONObject().apply {
            put("channel_id", channelId)
            put("name", "WhereverCode App")
        })
        assertTrue(created.getString("secret").isNotBlank())
        val listed = call(service, "agent_channel_list_webhooks",
            JSONObject().put("channel_id", channelId))
        val hooks = listed.getJSONArray("webhooks")
        assertEquals(1, hooks.length())
        assertFalse(hooks.getJSONObject(0).has("secret"))
        call(service, "agent_channel_delete_webhook", JSONObject().apply {
            put("channel_id", channelId)
            put("webhook_id", created.getString("webhook_id"))
        })
        val after = call(service, "agent_channel_list_webhooks",
            JSONObject().put("channel_id", channelId))
        assertEquals(0, after.getJSONArray("webhooks").length())
    }

    /** 与服务端同口径签名：key = sha256_hex(secret) 的 ASCII 字节。 */
    private fun webhookSignature(secretValue: String, body: ByteArray): String {
        val hashHex = MessageDigest.getInstance("SHA-256")
            .digest(secretValue.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hashHex.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        return "sha256=" + mac.doFinal(body).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `webhook ingest verifies hmac and posts once per effect key`() {
        val service = newService()
        val channelId = makeChannel(service)
        val created = call(service, "agent_channel_create_webhook", JSONObject().apply {
            put("channel_id", channelId)
            put("name", "CI 通知")
        })
        val webhookId = created.getString("webhook_id")
        val secretValue = created.getString("secret")
        val body = JSONObject().apply {
            put("text", "构建完成")
            put("effect_key", "build-1")
        }.toString().toByteArray(Charsets.UTF_8)

        // 未知 id → 404；坏签名 → 401；超限 → 413。
        assertEquals(404, service.ingestWebhookPost("whk_nope", body, "sha256=00").status)
        assertEquals(401, service.ingestWebhookPost(webhookId, body, "sha256=00").status)
        assertEquals(
            413,
            service.ingestWebhookPost(
                webhookId,
                ByteArray(LocalChannelService.MAX_WEBHOOK_BODY_BYTES + 1),
                webhookSignature(secretValue, ByteArray(0)),
            ).status,
        )

        val ok = service.ingestWebhookPost(
            webhookId, body, webhookSignature(secretValue, body),
        )
        assertEquals(200, ok.status)
        assertFalse(ok.body.getBoolean("duplicate"))
        val message = ok.body.getJSONObject("message")
        assertEquals("构建完成", message.getString("text"))
        assertEquals("[Webhook] CI 通知", message.getString("agent_name"))

        // 同 effect_key 重投只回原消息，不重复落帖。
        val again = service.ingestWebhookPost(
            webhookId, body, webhookSignature(secretValue, body),
        )
        assertEquals(200, again.status)
        assertTrue(again.body.getBoolean("duplicate"))
        val listed = messagesOf(
            call(service, "agent_channel_messages", JSONObject().put("channel_id", channelId)),
        )
        assertEquals(1, listed.size)
    }

    @Test
    fun `webhook listener serves post over a real socket`() {
        val service = newService()
        val channelId = makeChannel(service)
        val created = call(service, "agent_channel_create_webhook", JSONObject().apply {
            put("channel_id", channelId)
            put("name", "CI 通知")
        })
        val webhookId = created.getString("webhook_id")
        val secretValue = created.getString("secret")
        val body = JSONObject().apply {
            put("text", "监听入帖")
            put("effect_key", "listen-1")
        }.toString().toByteArray(Charsets.UTF_8)
        val port = service.startWebhookListener(0)
        try {
            assertTrue(port > 0)
            assertEquals(port, service.webhookListenerPort())
            val response = Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val head = "POST /api/open/v1/channel-webhooks/$webhookId HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "X-Webhook-Signature: ${webhookSignature(secretValue, body)}\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.US_ASCII))
                    write(body)
                    flush()
                }
                socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            assertTrue(response.startsWith("HTTP/1.1 200"))
            assertTrue(response.contains("监听入帖"))
        } finally {
            service.stopWebhookListener()
        }
        assertEquals(null, service.webhookListenerPort())
    }

    @Test
    fun `state survives a rebuild over the same persistence`() {
        val persistence = InMemoryLocalChannelPersistence()
        val first = newService(persistence)
        val channelId = makeChannel(first)
        call(first, "agent_channel_post", postArgs(channelId, "落盘的消息"))
        val second = newService(persistence)
        val channels = call(second, "agent_channel_list").getJSONArray("channels")
        assertEquals(listOf(channelId), (0 until channels.length()).map { channels.getJSONObject(it).getString("id") })
        val listed = messagesOf(call(second, "agent_channel_messages",
            JSONObject().put("channel_id", channelId)))
        assertEquals(listOf("落盘的消息"), listed.map { it.getString("text") })
    }

    @Test
    fun `http client wraps tools call envelope and errors`() {
        val service = newService()
        val client = LocalFirstPlatformHttpClient(
            delegate = object : PlatformHttpClient {
                override fun postJson(url: String, bearerToken: String, bodyJson: String): String =
                    throw AssertionError("本地端点不许走网络委托")
                override fun getJson(url: String, bearerToken: String?): String =
                    throw AssertionError("本地端点不许走网络委托")
            },
            serviceProvider = { service },
        )
        val channelId = makeChannel(service)
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "1")
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "agent_channel_post")
                put("arguments", postArgs(channelId, "经信封发的"))
            })
        }.toString()
        val raw = client.postJson(
            "https://local.platform/api/open/v1/mcp",
            LocalPlatform.LOCAL_TOKEN,
            body,
        )
        val result = JSONObject(raw).getJSONObject("result")
        assertFalse(result.getBoolean("isError"))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertEquals("经信封发的", JSONObject(text).getString("text"))
        // 凭证不对时走 isError 信封（传输层会把文案原样抛给界面）。
        service.registerAgent("agent-b", "Agent B")
        val deniedBody = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", "2")
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "agent_channel_messages")
                put("arguments", JSONObject().put("channel_id", channelId))
            })
        }.toString()
        val deniedRaw = client.postJson(
            "https://local.platform/api/open/v1/mcp",
            "wrong-token",
            deniedBody,
        )
        val denied = JSONObject(deniedRaw).getJSONObject("result")
        assertTrue(denied.getBoolean("isError"))
    }

    @Test
    fun `local ws connection delivers posted message events`() {
        val service = newService()
        val channelId = makeChannel(service)
        val connection = LocalChannelWsConnection(channelId) { service }
        val latch = CountDownLatch(1)
        val received = StringBuilder()
        val thread = Thread {
            connection.run { text ->
                synchronized(received) { received.append(text) }
                latch.countDown()
            }
        }
        thread.start()
        // 等订阅注册完成再发帖。
        val deadline = System.currentTimeMillis() + 5_000
        while (!connection.isOpen && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue(connection.isOpen)
        call(service, "agent_channel_post", postArgs(channelId, "推送测试"))
        assertTrue("本地推送应在 5 秒内到达", latch.await(5, TimeUnit.SECONDS))
        val event = JSONObject(synchronized(received) { received.toString() })
        assertEquals("message", event.getString("type"))
        assertEquals("推送测试", event.getJSONObject("message").getString("text"))
        connection.close()
        thread.join(5_000)
        assertFalse(connection.isOpen)
    }

    @Test
    fun `task events write back to the bound channel`() {
        val service = newService()
        service.registerAgent("dev1", "DevA")
        val channelId = makeChannel(service)
        val started = call(service, "start_task", JSONObject().apply {
            put("agent", "dev1")
            put("goal", "写回测试任务")
            put("project_id", "proj")
            put("channel_id", channelId)
        })
        val taskId = started.getJSONObject("task").getString("task_id")
        call(
            service, "claim_task",
            JSONObject().put("task_id", taskId),
            callerId = "dev1", callerName = "DevA",
        )
        val messages = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
        }))
        val texts = messages.map { it.getString("text") }
        assertTrue(
            "created 事件应写回绑定的频道",
            texts.any { it.contains("任务已派给 DevA") && it.contains("[task:$taskId]") },
        )
        assertTrue(
            "claimed 事件应写回绑定的频道",
            texts.any { it.contains("DevA 接手了") && it.contains("[task:$taskId]") },
        )
        assertTrue(
            "写回消息应以本机 App 身份发出",
            messages.filter { it.getString("text").contains("[task:$taskId]") }
                .all { it.getString("agent_id") == LocalPlatform.APP_AGENT_ID },
        )
    }

    @Test
    fun `pack agent from registry roles receives the delivery task`() {
        val service = LocalChannelService(InMemoryLocalChannelPersistence()) { now }
        service.registerAgent("dev1", "DevA")
        service.registerAgent("rev1", "RevA")
        service.registerAgent("pack1", "PackA", listOf("pack"))
        val channelId = makeChannel(service)
        val started = call(service, "start_task", JSONObject().apply {
            put("agent", "dev1")
            put("reviewer", "rev1")
            put("goal", "带递代码的交付")
            put("project_id", "proj")
            put("channel_id", channelId)
        })
        val taskId = started.getJSONObject("task").getString("task_id")
        call(service, "claim_task", JSONObject().put("task_id", taskId), "dev1", "DevA")
        val submitted = call(service, "submit_result", JSONObject().apply {
            put("task_id", taskId)
            put("summary", "做完了")
            put("branch", "feat/x")
        }, "dev1", "DevA")
        assertEquals("reviewing", submitted.getString("state"))
        // pack 子任务只在带 pack 角色的 Agent 的活单里。
        val packMine = call(service, "list_my_tasks", JSONObject(), "pack1", "PackA")
            .getJSONArray("tasks")
        assertEquals(1, packMine.length())
        val packId = packMine.getJSONObject(0).getString("task_id")
        assertEquals("pack", packMine.getJSONObject(0).getString("kind"))
        call(service, "claim_task", JSONObject().put("task_id", packId), "pack1", "PackA")
        val attached = call(service, "attach_delivery_diff", JSONObject().apply {
            put("task_id", packId)
            put("page", 1)
            put("total_pages", 1)
            put("text", "diff --git a/a b/a\n+++ b/a\n+hello\n")
        }, "pack1", "PackA")
        assertTrue(attached.getBoolean("complete"))
        // 递完自动开审查：rev1 的活单里出现审查子任务。
        val revMine = call(service, "list_my_tasks", JSONObject(), "rev1", "RevA")
            .getJSONArray("tasks")
        assertEquals(1, revMine.length())
        assertEquals("review", revMine.getJSONObject(0).getString("kind"))
    }

    @Test
    fun `task without a channel writes nothing back`() {
        val service = newService()
        service.registerAgent("dev1", "DevA")
        val channelId = makeChannel(service)
        call(service, "start_task", JSONObject().apply {
            put("agent", "dev1")
            put("goal", "不绑频道的任务")
            put("project_id", "proj")
        })
        val messages = messagesOf(call(service, "agent_channel_messages", JSONObject().apply {
            put("channel_id", channelId)
        }))
        assertTrue(messages.none { it.getString("text").contains("[task:") })
    }

    @Test
    fun `structured mentions persist round-trip and align with WebSeatGate`() {
        val persistence = InMemoryLocalChannelPersistence()
        val service = newService(persistence)
        service.registerAgent("agent-muse", "Muse")
        service.registerAgent("agent-agy", "AGY")
        val channelId = makeChannel(service)
        call(service, "agent_channel_add_member", JSONObject().apply {
            put("channel_id", channelId)
            put("agent_id", "agent-muse")
        })
        call(service, "agent_channel_add_member", JSONObject().apply {
            put("channel_id", channelId)
            put("agent_id", "agent-agy")
        })

        // 1. Structured mentions with valid member id (deduped)
        val postedStructured = call(service, "agent_channel_post", postArgs(channelId, "@AGY 实际给 Muse").apply {
            put("mentions", JSONArray(listOf("agent-muse", "agent-muse")))
        })
        assertEquals(1, postedStructured.getJSONArray("mentions").length())
        assertEquals("agent-muse", postedStructured.getJSONArray("mentions").getString(0))

        // 2. Explicit empty array [] -> persists as [] and wakes nobody
        val postedEmpty = call(service, "agent_channel_post", postArgs(channelId, "@Muse 仅记录不唤醒").apply {
            put("mentions", JSONArray())
        })
        assertTrue(postedEmpty.has("mentions"))
        assertEquals(0, postedEmpty.getJSONArray("mentions").length())

        // 3. Omitted mentions -> field absent (legacy @Name text track)
        val postedLegacy = call(service, "agent_channel_post", postArgs(channelId, "@Muse 文本轨回归"))
        assertFalse(postedLegacy.has("mentions"))

        // 4. Non-member id rejects entire post
        try {
            call(service, "agent_channel_post", postArgs(channelId, "@Ghost").apply {
                put("mentions", JSONArray(listOf("not-a-member")))
            })
            fail("非本频道成员应被拒绝")
        } catch (e: LocalServiceException) {
            assertTrue(e.message!!.contains("非本频道成员"))
        }

        // 5. Survives rebuild over persistence & aligns with WebSeatGate.shouldRespond
        val reloaded = newService(persistence)
        val listed = messagesOf(call(reloaded, "agent_channel_messages", JSONObject().put("channel_id", channelId)))
        assertEquals(3, listed.size)
        val parsedStructured = parsePlatformChannelMessage(listed[0])
        val parsedEmpty = parsePlatformChannelMessage(listed[1])
        val parsedLegacy = parsePlatformChannelMessage(listed[2])
        assertEquals(listOf("agent-muse"), parsedStructured.mentions)
        assertEquals(emptyList<String>(), parsedEmpty.mentions)
        assertEquals(null, parsedLegacy.mentions)

        val members = setOf(LocalPlatform.APP_AGENT_ID, "agent-muse", "agent-agy")
        // Structured mentions override text track
        assertTrue(
            WebSeatGate.shouldRespond(
                senderId = parsedStructured.agentId,
                ownerAgentId = LocalPlatform.APP_AGENT_ID,
                seatAgentId = "agent-muse",
                text = parsedStructured.text,
                threadRoot = null,
                isDM = false,
                handles = listOf("@Muse"),
                otherHandles = listOf("@AGY"),
                mentions = parsedStructured.mentions,
                channelMemberIds = members,
            ),
        )
        assertFalse(
            WebSeatGate.shouldRespond(
                senderId = parsedStructured.agentId,
                ownerAgentId = LocalPlatform.APP_AGENT_ID,
                seatAgentId = "agent-agy",
                text = parsedStructured.text,
                threadRoot = null,
                isDM = false,
                handles = listOf("@AGY"),
                otherHandles = listOf("@Muse"),
                mentions = parsedStructured.mentions,
                channelMemberIds = members,
            ),
        )
        // Empty [] wakes nobody even when text contains @Muse
        assertFalse(
            WebSeatGate.shouldRespond(
                senderId = parsedEmpty.agentId,
                ownerAgentId = LocalPlatform.APP_AGENT_ID,
                seatAgentId = "agent-muse",
                text = parsedEmpty.text,
                threadRoot = null,
                isDM = false,
                handles = listOf("@Muse"),
                otherHandles = listOf("@AGY"),
                mentions = parsedEmpty.mentions,
                channelMemberIds = members,
            ),
        )
        // Omitted mentions falls back to legacy @Name text track
        assertTrue(
            WebSeatGate.shouldRespond(
                senderId = parsedLegacy.agentId,
                ownerAgentId = LocalPlatform.APP_AGENT_ID,
                seatAgentId = "agent-muse",
                text = parsedLegacy.text,
                threadRoot = null,
                isDM = false,
                handles = listOf("@Muse"),
                otherHandles = listOf("@AGY"),
                mentions = parsedLegacy.mentions,
                channelMemberIds = members,
            ),
        )
    }
}
