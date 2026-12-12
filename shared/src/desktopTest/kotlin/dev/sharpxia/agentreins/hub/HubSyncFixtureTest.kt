package dev.sharpxia.agentreins.hub

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.sharpxia.agentreins.hub.projection.AgentRef
import dev.sharpxia.agentreins.hub.projection.AgentStatusResponse
import dev.sharpxia.agentreins.hub.projection.ConversationRow
import dev.sharpxia.agentreins.hub.projection.ConversationsPage
import dev.sharpxia.agentreins.hub.projection.CreateConversationRequest
import dev.sharpxia.agentreins.hub.projection.DefaultEventProjector
import dev.sharpxia.agentreins.hub.projection.EventEnvelope
import dev.sharpxia.agentreins.hub.projection.EventsPage
import dev.sharpxia.agentreins.hub.projection.GatewaySummary
import dev.sharpxia.agentreins.hub.projection.MessageRow
import dev.sharpxia.agentreins.hub.projection.RenameConversationRequest
import dev.sharpxia.agentreins.hub.projection.SnapshotResponse
import dev.sharpxia.agentreins.hub.auth.TokenManager
import dev.sharpxia.agentreins.hub.sync.DbEventCursorStore
import dev.sharpxia.agentreins.hub.sync.DefaultSyncEngine
import dev.sharpxia.agentreins.hub.sync.DefaultSyncScheduler
import dev.sharpxia.agentreins.hub.sync.SyncPhase
import dev.sharpxia.agentreins.hubdb.HubDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** P2 同步层 fixture 测试（契约 v1.1）：①四帧判别解码 ②快照覆盖投影 ③事件投影（conversationId 路由 + 映射学习）④入口幂等/水位。
 *  回归任务实名 **:shared:desktopTest**（2026-11-21 流式单行归一轮走查①纠名）：本文件在 shared
 *  模块 desktopTest 源集——composeApp 无测试源集，:composeApp:desktopTest 任务图不含任何测试
 *  编译/执行（dry-run 实证），声明门禁清单必须写 :shared:desktopTest，勿以 composeApp 域名代之。 */
class HubSyncFixtureTest {

    private fun newDb(): HubDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        HubDatabase.Schema.create(driver)
        return HubDatabase(driver)
    }

    // ── ① WSS 四帧判别解码 ──

    @Test
    fun wsFrameDecoding() {
        val ws = DefaultHubWsClient(
            config = HubConfig("http://x/v1", "ws://x/v1/ws"),
            accessTokenProvider = { null },
            scope = kotlinx.coroutines.MainScope(),
       )
        val ready = ws.decodeFrame("""{"type":"sync.ready","watermark":"01JWM000000000000000000000","pollIntervalMs":30000}""")
        assertTrue(ready is HubServerFrame.Ready && ready.watermark == "01JWM000000000000000000000" && ready.pollIntervalMs == 30000L)
        val event = ws.decodeFrame(
            """{"type":"event","event":{"id":"01JEV000000000000000000000","seq":7,"type":"message.delta",""" +
                """"gatewayId":"01JGW000000000000000000000","sessionKey":"sk-main","ts":"2026-11-03T08:00:00.000Z",""" +
                """"data":{"messageId":"01JMSG00000000000000000000","deltaText":"hi"}}}""",
        )
        assertTrue(event is HubServerFrame.Event && event.event.type == "message.delta" && event.event.seq == 7L)
        val err = ws.decodeFrame("""{"type":"error","code":"HUB-SYNC-001","message":"cursor expired","retryable":false}""")
        assertTrue(err is HubServerFrame.Error && err.code == "HUB-SYNC-001" && err.retryable == false)
        assertNull(ws.decodeFrame("""{"type":"future.frame","x":1}"""))
        assertNull(ws.decodeFrame("not-json"))
    }

    // ── ② 快照覆盖投影（v1.1：卡片键 = conversationId；映射跨重建保留、孤儿清理） ──

    @Test
    fun snapshotOverwritesProjection() {
        val db = newDb()
        // 预置两条映射：一条指向即将落卡的会话（保留），一条孤儿（清掉）
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        db.hubQueries.upsertConvKey(GW, "sk-orphan", "01JCONV00000000000000000099")
        DefaultEventProjector(db).applySnapshot(fixtureSnapshot())
        val conv = db.hubQueries.selectConversation(CONV).executeAsOneOrNull()
        assertNotNull(conv)
        assertEquals(2, conv.unreadCount)
        assertEquals(-1L, conv.lifecycleRevision) // 快照行：化身基准未知
        assertNull(conv.sessionKey)               // v1.1 快照无 sessionKey
        assertEquals(2, db.hubQueries.selectMessages(CONV).executeAsList().size)
        assertEquals(1L, db.hubQueries.selectReadCursor(CONV).executeAsOneOrNull())
        // 映射：保留有效项、清理孤儿
        assertNotNull(db.hubQueries.selectConversationByKey(GW, SK).executeAsOneOrNull())
        assertNull(db.hubQueries.selectConversationByKey(GW, "sk-orphan").executeAsOneOrNull())
    }

    // ── ③ 事件投影（v1.1 路由：先决 = 映射命中或自发送回执链学习） ──

    @Test
    fun eventFamilyProjection() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        // 预置映射：事件路由先决（快照不带 sessionKey，映射由自发送链/命令 ack 学习或此处显式预置）
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        var n = 100
        fun nextId(): String = "01JAAA00000000000000000${(++n).toString().padStart(4, '0')}"

        // message.delta：追加 → replace 权威替换
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("deltaText", " world")
        }))
        assertEquals("hi world", db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne().content)
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("deltaText", "hi there"); put("replace", true)
        }))
        assertEquals("hi there", db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne().content)

        // message.created：assistant 行 → 未读推进、preview 推进（v1.1 载荷无 openclawId/sessionId）。
        // 2026-11-13 假未读修复轮：增量=countUnread 重算单源（盲目 +1 撤销）——快照携带的
        // unreadCount=2 与本地行/游标口径（seq>1 无可计行）不一致时按重算收敛为 1（answer），
        // 与 read.updated 回声重算同语义；闭值行/合成行照旧不计。
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000009")
            put("role", "assistant"); put("content", "answer"); put("sourceMessageSeq", 3L)
        }))
        var conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(1, conv.unreadCount)
        assertEquals("answer", conv.lastMessagePreview)

        // message.created：role="" 合成行 → 不计未读
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000010")
            put("role", ""); put("content", "上下文已压缩"); put("sourceMessageSeq", 4L)
        }))
        assertEquals(1, db.hubQueries.selectConversation(CONV).executeAsOne().unreadCount)

        // message.created：用户行回执 → 乐观行翻 delivered + **映射学习**（未知 sessionKey 经
        // idempotencyKey → 队列条目 conversationId 学到）
        val cmdIdem = "0f9c6a2e-1111-4222-8333-444455556666"
        db.hubQueries.upsertMessage(
            messageId = "01JMSG00000000000000000008", conversationId = CONV, seq = 2L,
            role = "user", content = "sending...", state = "final", reason = null, uiState = "sending",
            commandId = "01JCMD00000000000000000000", idempotencyKey = cmdIdem, ts = null,
            attachments = null,
        )
        val newSk = "sk-learned-via-echo"
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, sk = newSk, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000007")
            put("role", "user"); put("content", "hello"); put("sourceMessageSeq", 5L)
            put("commandId", "01JCMD00000000000000000000"); put("idempotencyKey", cmdIdem)
        }))
        assertEquals("delivered", db.hubQueries.selectMessages(CONV).executeAsList()
            .first { it.idempotencyKey == cmdIdem }.uiState)
        assertEquals(CONV, db.hubQueries.selectConversationByKey(GW, newSk).executeAsOneOrNull()?.conversationId)

        // message.replaced / message.failed
        val replacedId = "01JMSG00000000000000000001"
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_REPLACED, data = buildJsonObject {
            put("messageId", replacedId); put("content", "authoritative")
        }))
        assertEquals("authoritative", db.hubQueries.selectMessage(replacedId).executeAsOne().content)
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_FAILED, data = buildJsonObject {
            put("messageId", replacedId); put("reason", "timeout")
        }))
        assertEquals("failed", db.hubQueries.selectMessage(replacedId).executeAsOne().state)

        // run.started/completed → hasActiveRun 翻转
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_STARTED, data = buildJsonObject {
            put("runId", "r1"); put("agentId", "main")
        }, runId = "r1"))
        assertEquals(1L, db.hubQueries.selectConversation(CONV).executeAsOne().hasActiveRun)
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_COMPLETED, data = buildJsonObject {
            put("runId", "r1"); put("stopReason", "end_turn")
        }, runId = "r1"))
        assertEquals(0L, db.hubQueries.selectConversation(CONV).executeAsOne().hasActiveRun)

        // session.updated ×2：第一段建立化身基准（快照行 -1 未知 → 只记录不重置），第二段变化 → 更替
        p.applyEvent(ev(nextId(), EventEnvelope.SESSION_UPDATED, data = buildJsonObject {
            put("sessionKey", SK); put("agentId", "main"); put("label", "v2")
            put("lifecycleRevision", 2L); put("hasActiveRun", false)
        }))
        conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(2L, conv.lifecycleRevision)
        assertEquals("v2", conv.label)
        assertEquals(5, db.hubQueries.selectMessages(CONV).executeAsList().size) // 基准段不清消息（快照2+3条事件行）
        p.applyEvent(ev(nextId(), EventEnvelope.SESSION_UPDATED, data = buildJsonObject {
            put("sessionKey", SK); put("agentId", "main"); put("label", "v3")
            put("lifecycleRevision", 3L); put("hasActiveRun", false)
        }))
        conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(3L, conv.lifecycleRevision)
        assertEquals(0, db.hubQueries.selectMessages(CONV).executeAsList().size) // 更替：旧代次封存
        assertEquals(0L, conv.unreadCount)
        assertNull(db.hubQueries.selectReadCursor(CONV).executeAsOneOrNull())

        // session.created：不建卡（v1.1：卡片唯一来源 = 快照/校准；新会话 conversationId 未知）
        val brandSk = "sk-brand-new"
        p.applyEvent(ev(nextId(), EventEnvelope.SESSION_CREATED, sk = brandSk, data = buildJsonObject {
            put("sessionKey", brandSk); put("agentId", "main"); put("label", "new"); put("hasActiveRun", false)
        }))
        assertEquals(1, db.hubQueries.selectConversations().executeAsList().size) // 不产生第二张卡

        // gateway.online/offline
        p.applyEvent(ev(nextId(), EventEnvelope.GATEWAY_ONLINE, sk = null, data = buildJsonObject {
            put("gatewayId", GW); put("generation", 3L)
        }))
        assertEquals(1L, db.hubQueries.selectGateways().executeAsOne().online)
        p.applyEvent(ev(nextId(), EventEnvelope.GATEWAY_OFFLINE, sk = null, data = buildJsonObject {
            put("gatewayId", GW); put("generation", 3L)
        }))
        assertEquals(0L, db.hubQueries.selectGateways().executeAsOne().online)

        // approval.requested/resolved
        p.applyEvent(ev(nextId(), EventEnvelope.APPROVAL_REQUESTED, data = buildJsonObject {
            put("runId", "r2"); put("approvalId", "ap-1"); put("toolName", "bash"); put("payloadSummary", "ls -la")
        }, runId = "r2"))
        assertEquals("pending", db.hubQueries.selectPendingApprovals().executeAsList().single().status)
        assertEquals(CONV, db.hubQueries.selectPendingApprovals().executeAsList().single().conversationId)
        p.applyEvent(ev(nextId(), EventEnvelope.APPROVAL_RESOLVED, data = buildJsonObject {
            put("runId", "r2"); put("approvalId", "ap-1"); put("decision", "approved"); put("decidedBy", "app")
        }, runId = "r2"))
        assertEquals(0, db.hubQueries.selectPendingApprovals().executeAsList().size)

        // command.acked/failed：队列推进 + **映射学习**（信封 sessionKey + 队列条目）
        db.hubQueries.insertCommand(
            idempotencyKey = "k-1", commandId = null, conversationId = CONV,
            runId = null, approvalId = null, type = "message.send",
            payloadJson = "{}", state = "PENDING_LOCAL", errorCode = null, createdAt = T0, updatedAt = T0,
        )
        val ackSk = "sk-learned-via-ack"
        p.applyEvent(ev(nextId(), EventEnvelope.COMMAND_ACKED, sk = ackSk, data = buildJsonObject {
            put("commandId", "01JC000000000000000000000000"); put("idempotencyKey", "k-1")
            put("commandType", "message.send"); put("status", "PERSISTED"); put("previousStatus", "PENDING_LOCAL")
        }))
        assertEquals("PERSISTED", db.hubQueries.selectCommandByKey("k-1").executeAsOne().state)
        assertEquals(CONV, db.hubQueries.selectConversationByKey(GW, ackSk).executeAsOneOrNull()?.conversationId)
        p.applyEvent(ev(nextId(), EventEnvelope.COMMAND_FAILED, sk = null, data = buildJsonObject {
            put("commandId", "01JC000000000000000000000000"); put("idempotencyKey", "k-1")
            put("commandType", "message.send"); put("status", "FAILED"); put("previousStatus", "PERSISTED")
            put("errorCode", "HUB-GW-004")
        }))
        assertEquals("FAILED", db.hubQueries.selectCommandByKey("k-1").executeAsOne().state)

        // read.updated：conversationId 直达（无需映射）+ 未读重算
        db.hubQueries.setReadCursorValue(CONV, 0L) // 更替后已删行，重置为 0 便于断言
        p.applyEvent(ev(nextId(), EventEnvelope.READ_UPDATED, sk = null, data = buildJsonObject {
            put("conversationId", CONV); put("reader", "dev-1"); put("readUpTo", 99L)
        }))
        assertEquals(99L, db.hubQueries.selectReadCursor(CONV).executeAsOneOrNull())

        // session.removed：映射命中 → 卡/消息/cursor/映射全清
        p.applyEvent(ev(nextId(), EventEnvelope.SESSION_REMOVED, data = buildJsonObject {
            put("sessionKey", SK)
        }))
        assertNull(db.hubQueries.selectConversation(CONV).executeAsOneOrNull())
        assertNull(db.hubQueries.selectConversationByKey(GW, SK).executeAsOneOrNull())

        // tool.* 与未注册类型：忽略内容、不报错
        p.applyEvent(ev(nextId(), EventEnvelope.TOOL_STARTED, data = buildJsonObject {
            put("runId", "r3"); put("toolName", "web"); put("toolCallKey", "t1"); put("inputSummary", "q")
        }, runId = "r3"))
        p.applyEvent(ev(nextId(), "future.unknown.type", data = buildJsonObject { put("x", 1) }))
        assertEquals(0, p.stats.eventsSkipped)
    }

    // ── ④ 事件入口幂等/水位裁决 ──

    @Test
    fun engineDedupAndWatermark() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        val cursors = DbEventCursorStore(db)
        cursors.updateEventCursor(WM) // 模拟 bootstrap 落定（快照覆盖由 projector.applySnapshot 承担）
        val engine = DefaultSyncEngine(StubHubApi(), StubAuth(), p, cursors)

        // 水位之前：丢弃
        engine.onEventArrived(ev("01AAAA00000000000000000000", EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("deltaText", "x")
        }))
        assertEquals("hi", db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne().content)
        assertEquals(WM, cursors.eventCursor())

        // 水位之后：应用 + 推进游标；同 id 重复跳过（delta 不重复 append）
        val after = "01JAAA00000000000000000001"
        engine.onEventArrived(ev(after, EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("deltaText", "!")
        }))
        engine.onEventArrived(ev(after, EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("deltaText", "!")
        }))
        assertEquals("hi!", db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne().content)
        assertEquals(after, cursors.eventCursor())
    }

    // ── ⑤ v4 wp-5①：缺行 delta 建 streaming 占位行 + 占位行收敛双分支（探针定档：无锚=异锚为主） ──
    //
    // wp-1 探针结论（AgentReinService bridge/src/normalize/index.ts delta 分支 + relay/delta-coalesce.ts）：
    // 本宿主 Gateway chat.delta 恒无锚，合并产物 messageId = dstream:<runId>（run 域合成身份），
    // 与 created 行 messageId（displayRowId 26hex）**异锚** → 异锚清除为主用例；同锚覆盖为
    // 防御性保留用例（未来 Gateway 回锚）。

    @Test
    fun streamingPlaceholderAndConvergence() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        var n = 200
        fun nextId(): String = "01JAAA00000000000000000${(++n).toString().padStart(4, '0')}"

        val dstreamId = "dstream:run-a"
        val deltaData: (String, Long) -> kotlinx.serialization.json.JsonObject = { text, seq ->
            buildJsonObject {
                put("messageId", dstreamId); put("deltaText", text); put("seq", seq); put("runScoped", true)
            }
        }

        // 门卫：无活跃 run 的缺行 delta = 迟到重放噪声（合并器 final 后抑制驱逐兜底放行），skip 不建行
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = deltaData("Hel", 1L)))
        assertEquals(1, p.stats.eventsSkipped)
        assertNull(db.hubQueries.selectMessage(dstreamId).executeAsOneOrNull())

        // run.started：hasActiveRun=1 + activeRunId 捕获（wp-5③，wp-8 Stop 取值）
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_STARTED, data = buildJsonObject {
            put("runId", "run-a"); put("agentId", "main")
        }, runId = "run-a"))
        var conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(1L, conv.hasActiveRun)
        assertEquals("run-a", conv.activeRunId)

        // 缺行 delta → 建 streaming 占位行（异锚主路径），后续 delta 追加
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = deltaData("Hel", 1L)))
        val ph = db.hubQueries.selectMessage(dstreamId).executeAsOneOrNull()
        assertNotNull(ph)
        assertEquals(CONV, ph.conversationId)
        assertEquals("assistant", ph.role)
        assertEquals("streaming", ph.state)
        assertEquals("Hel", ph.content)
        assertEquals(3L, ph.seq) // 快照 lastSeq=2 → 占位行 seq=3 压尾显示；不推进 lastSeq（服务端 seq 口径不污染）
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = deltaData("lo", 2L)))
        assertEquals("Hello", db.hubQueries.selectMessage(dstreamId).executeAsOne().content)
        assertEquals(2L, db.hubQueries.selectConversation(CONV).executeAsOne().lastSeq)

        // 异锚收敛：created 权威行（26hex）落定 → 占位行清除、单行 final（无幽灵气泡+无重复气泡）
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000009")
            put("role", "assistant"); put("content", "Hello"); put("sourceMessageSeq", 3L)
        }))
        assertNull(db.hubQueries.selectMessage(dstreamId).executeAsOneOrNull())
        assertEquals("final", db.hubQueries.selectMessage("01JMSG00000000000000000009").executeAsOne().state)
        assertEquals(
            1,
            db.hubQueries.selectMessages(CONV).executeAsList().count { it.role == "assistant" && it.seq == 3L },
        )

        // 同锚分支（防御性保留）：delta messageId == created messageId，占位行经 created 同键
        // INSERT OR REPLACE 覆盖收敛（清除规则以 messageId=本行排除，不误删在途行）
        val anchoredId = "01JMSG00000000000000000011"
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", anchoredId); put("deltaText", "partial"); put("seq", 3L)
        }))
        assertEquals("streaming", db.hubQueries.selectMessage(anchoredId).executeAsOne().state)
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, data = buildJsonObject {
            put("messageId", anchoredId)
            put("role", "assistant"); put("content", "authoritative"); put("sourceMessageSeq", 4L)
        }))
        val same = db.hubQueries.selectMessage(anchoredId).executeAsOne()
        assertEquals("final", same.state)
        assertEquals("authoritative", same.content)
        assertEquals(1, db.hubQueries.selectMessages(CONV).executeAsList().count { it.messageId == anchoredId })

        // run.completed：hasActiveRun 翻转 + activeRunId 清空 + 流式行兜底清除（无残留）
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_COMPLETED, data = buildJsonObject {
            put("runId", "run-a"); put("stopReason", "end_turn")
        }, runId = "run-a"))
        conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(0L, conv.hasActiveRun)
        assertNull(conv.activeRunId)
        assertEquals(0, db.hubQueries.selectMessages(CONV).executeAsList().count { it.state == "streaming" })

        // run.failed 终态清除：失败 run 的占位行无 message 终态事件可收敛，不得残留幽灵气泡
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_STARTED, data = buildJsonObject {
            put("runId", "run-b"); put("agentId", "main")
        }, runId = "run-b"))
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", "dstream:run-b"); put("deltaText", "x"); put("seq", 1L); put("runScoped", true)
        }))
        assertNotNull(db.hubQueries.selectMessage("dstream:run-b").executeAsOneOrNull())
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_FAILED, data = buildJsonObject { put("runId", "run-b") }, runId = "run-b"))
        assertNull(db.hubQueries.selectMessage("dstream:run-b").executeAsOneOrNull())
        conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(0L, conv.hasActiveRun)
        assertNull(conv.activeRunId)
    }

    // ── ⑤b 2026-11-21 流式单行归一轮：Hermes 异锚三窗收口单行 + 退化形态回退锁 ──
    //
    // Hermes 路径实况（adapter/hermes/normalize.ts + relay/delta-coalesce.ts）：合并器每 2s 窗
    // 产出异锚 messageId（hash(sessionKey,'dstream:<admissionId>:<seq>') 26hex），data 恒带
    // runScoped:true、信封恒带 runId——归一前每窗新建一条 streaming 行（多行并存、created 才
    // 合成一条），归一后各窗收口为 dstream:<envelope.runId> 单行原地追加。

    @Test
    fun hermesAnchoredDeltasConvergeToSingleStreamingRow() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        var n = 400
        fun nextId(): String = "01JAAA00000000000000000${(++n).toString().padStart(4, '0')}"

        val runId = "run-hermes"
        val windowAnchors = listOf(
            "01JHERMES000000000000000001",
            "01JHERMES000000000000000002",
            "01JHERMES000000000000000003",
        )
        fun hermesDelta(text: String, anchor: String) = buildJsonObject {
            put("messageId", anchor); put("deltaText", text); put("seq", 1L); put("runScoped", true)
        }

        p.applyEvent(ev(nextId(), EventEnvelope.RUN_STARTED, data = buildJsonObject {
            put("runId", runId); put("agentId", "main")
        }, runId = runId))

        // 三窗异锚 delta：归一后全部命中 dstream:<runId> 单行原地追加
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = hermesDelta("Hel", windowAnchors[0]), runId = runId))
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = hermesDelta("lo ", windowAnchors[1]), runId = runId))
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = hermesDelta("world", windowAnchors[2]), runId = runId))

        // 全程仅一条 streaming 行：键 = dstream:<envelope.runId>，三窗异锚均不落行，内容顺序拼接
        val streaming = db.hubQueries.selectMessage("dstream:$runId").executeAsOneOrNull()
        assertNotNull(streaming)
        assertEquals(CONV, streaming.conversationId)
        assertEquals("assistant", streaming.role)
        assertEquals("streaming", streaming.state)
        assertEquals("Hello world", streaming.content)
        assertEquals(3L, streaming.seq) // 快照 lastSeq=2 → 占位行 seq=3 压尾显示
        assertEquals(1, db.hubQueries.selectMessages(CONV).executeAsList().count { it.state == "streaming" })
        windowAnchors.forEach { anchor ->
            assertNull(db.hubQueries.selectMessage(anchor).executeAsOneOrNull(), anchor)
        }

        // created 落定 → 异锚占位行清除、单行 final（无拆行无重复气泡）
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_CREATED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000077")
            put("role", "assistant"); put("content", "Hello world"); put("sourceMessageSeq", 3L)
        }, runId = runId))
        assertNull(db.hubQueries.selectMessage("dstream:$runId").executeAsOneOrNull())
        assertEquals("final", db.hubQueries.selectMessage("01JMSG00000000000000000077").executeAsOne().state)
        assertEquals(
            1,
            db.hubQueries.selectMessages(CONV).executeAsList().count { it.role == "assistant" && it.seq == 3L },
        )

        // run.completed 终态：无残留 streaming 行（占位行已由 created 清除，此处为兜底断言）
        p.applyEvent(ev(nextId(), EventEnvelope.RUN_COMPLETED, data = buildJsonObject {
            put("runId", runId); put("stopReason", "end_turn")
        }, runId = runId))
        assertEquals(0, db.hubQueries.selectMessages(CONV).executeAsList().count { it.state == "streaming" })
    }

    // 退化形态回归锁（评审 requiredChanges②）：runScoped=true 但信封缺 runId
    //（hermes dstream:unknown:<seq> 形态）→ 回退按 d.messageId 建行 = 旧行为，
    // 防后续重构静默破坏回退路径。

    @Test
    fun runScopedDeltaWithoutEnvelopeRunIdFallsBackToMessageId() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        var n = 500
        fun nextId(): String = "01JAAA00000000000000000${(++n).toString().padStart(4, '0')}"

        p.applyEvent(ev(nextId(), EventEnvelope.RUN_STARTED, data = buildJsonObject {
            put("runId", "run-deg"); put("agentId", "main")
        }, runId = "run-deg"))

        // 信封无 runId：归一条件不满足 → 按 d.messageId 建行（旧行为）
        val degradedAnchor = "dstream:unknown:17"
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", degradedAnchor); put("deltaText", "de"); put("seq", 1L); put("runScoped", true)
        }))
        val row = db.hubQueries.selectMessage(degradedAnchor).executeAsOneOrNull()
        assertNotNull(row)
        assertEquals("de", row.content)
        assertNull(db.hubQueries.selectMessage("dstream:run-deg").executeAsOneOrNull())

        // 同锚第二帧：回退路径下追加语义不变
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_DELTA, data = buildJsonObject {
            put("messageId", degradedAnchor); put("deltaText", "graded"); put("seq", 2L); put("runScoped", true)
        }))
        assertEquals("degraded", db.hubQueries.selectMessage(degradedAnchor).executeAsOne().content)
    }

    // ── ⑥ v4 wp-5②：事件路径 message.failed 的 reason 落库（此前只翻 state 丢 reason） ──

    @Test
    fun failedReasonPersists() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        var n = 300
        fun nextId(): String = "01JAAA00000000000000000${(++n).toString().padStart(4, '0')}"

        // 载荷带 reason（脱敏 errorKind 闭集）→ 写入 reason 列（与快照路径共用）
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_FAILED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000001"); put("reason", "timeout")
        }))
        val classified = db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne()
        assertEquals("failed", classified.state)
        assertEquals("timeout", classified.reason)

        // 未分类失败（载荷缺 reason——normalize chat.error 仅在携带 errorKind 时透传）：
        // state 照翻、reason 置 NULL 不虚构，事件不因缺字段整帧丢弃
        p.applyEvent(ev(nextId(), EventEnvelope.MESSAGE_FAILED, data = buildJsonObject {
            put("messageId", "01JMSG00000000000000000002")
        }))
        val unclassified = db.hubQueries.selectMessage("01JMSG00000000000000000002").executeAsOne()
        assertEquals("failed", unclassified.state)
        assertNull(unclassified.reason)
        assertEquals(0, p.stats.eventsSkipped)
    }

    // ── ⑦ v4 wp-5④：快照路径 MessageRow.errorKind → hubMessages.reason（事件/快照共用同一列） ──

    @Test
    fun snapshotErrorKindMapsToReason() {
        val db = newDb()
        // 宽解析容忍缺省：无 errorKind 字段的历史快照行照常解码（additive 老客户端兼容语义）
        val lenient = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
        val parsed = lenient.decodeFromString(
            MessageRow.serializer(),
            """{"messageId":"01JMSG00000000000000000009","seq":9,"role":"assistant","content":"legacy","state":"failed"}""",
        )
        assertNull(parsed.errorKind)

        DefaultEventProjector(db).applySnapshot(
            SnapshotResponse(
                snapshotWatermark = WM,
                generatedAt = T0,
                gateways = listOf(GatewaySummary(gatewayId = GW, name = "mini", online = false)),
                conversations = listOf(
                    ConversationRow(
                        conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                        lastMessagePreview = "", lastSeq = 3L, lastActiveAt = T0,
                        unreadCount = 0, hasActiveRun = false, reconciling = false,
                    ),
                ),
                messages = mapOf(
                    CONV to listOf(
                        // wp-4 additive：仅 failed 行携带 errorKind（六值闭集），快照重建的失败行由此获得原因
                        MessageRow(
                            messageId = "01JMSG00000000000000000001", seq = 1L, role = "assistant",
                            content = "boom", state = "failed", errorKind = "refusal",
                        ),
                        MessageRow(
                            messageId = "01JMSG00000000000000000002", seq = 2L, role = "assistant",
                            content = "unclassified", state = "failed",
                        ),
                        MessageRow(
                            messageId = "01JMSG00000000000000000003", seq = 3L, role = "user",
                            content = "hi", state = "final",
                        ),
                    ),
                ),
                readCursors = emptyMap(),
            ),
        )
        assertEquals("refusal", db.hubQueries.selectMessage("01JMSG00000000000000000001").executeAsOne().reason)
        assertNull(db.hubQueries.selectMessage("01JMSG00000000000000000002").executeAsOne().reason)
        assertNull(db.hubQueries.selectMessage("01JMSG00000000000000000003").executeAsOne().reason)
    }

    // ── ⑧ v6 wp-3（2026-11-06 活跃 run 权威回填）：快照/校准两路径写 hubConversations.activeRunId ──
    //
    // 服务端 ConversationRow 增可选 activeRunId（runs RUNNING 权威行 native_run_id），此前
    // 快照/校准不带 runId，冷启动后活跃 run 会话的 Stop 恒「结束中」（事件路径 run.started
    // 补齐前无取值）。upsert 三级合并：inactive 清空 > 服务端权威值 > 缺省保留事件习得值。

    @Test
    fun activeRunIdBackfillFromSnapshotAndCalibration() {
        val db = newDb()
        // 宽解析容忍缺省（additive 老客户端同义务）：老服务端快照行无 activeRunId 字段照常解码
        val lenient = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
        val legacy = lenient.decodeFromString(
            ConversationRow.serializer(),
            """{"conversationId":"$CONV","gatewayId":"$GW","label":"主线","agentId":"main",""" +
                """"lastMessagePreview":"","lastSeq":1,"lastActiveAt":"$T0","unreadCount":0,""" +
                """"hasActiveRun":true,"reconciling":false}""",
        )
        assertNull(legacy.activeRunId)

        DefaultEventProjector(db).applySnapshot(
            SnapshotResponse(
                snapshotWatermark = WM,
                generatedAt = T0,
                gateways = listOf(GatewaySummary(gatewayId = GW, name = "mini", online = false)),
                conversations = listOf(
                    ConversationRow(
                        conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                        lastMessagePreview = "", lastSeq = 1L, lastActiveAt = T0,
                        unreadCount = 0, hasActiveRun = true, activeRunId = "run-snap", reconciling = false,
                    ),
                ),
                messages = emptyMap(),
                readCursors = emptyMap(),
            ),
        )
        // ① 快照路径：RUNNING 行带出 → activeRunId 落列（冷启动 Stop 可取）
        val snap = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(1L, snap.hasActiveRun)
        assertEquals("run-snap", snap.activeRunId)

        // ② 校准路径：服务端权威值覆盖（run 切换场景，新 RUNNING run 取代旧值）
        DefaultEventProjector(db).applyConversations(
            listOf(
                ConversationRow(
                    conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                    lastMessagePreview = "", lastSeq = 2L, lastActiveAt = T0,
                    unreadCount = 0, hasActiveRun = true, activeRunId = "run-cal", reconciling = false,
                ),
            ),
        )
        assertEquals("run-cal", db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)

        // ③ 校准缺省合并：老服务端行（activeRunId=null）且 active → 保留事件习得值
        //（防御：事件路径 setConversationActiveRun 先于校准落列时不被校准清掉）
        db.hubQueries.setConversationActiveRun(hasActiveRun = 1L, activeRunId = "run-event", conversationId = CONV)
        DefaultEventProjector(db).applyConversations(
            listOf(
                ConversationRow(
                    conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                    lastMessagePreview = "", lastSeq = 3L, lastActiveAt = T0,
                    unreadCount = 0, hasActiveRun = true, reconciling = false,
                ),
            ),
        )
        assertEquals("run-event", db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)

        // ④ inactive 校准连带清空（v4 语义不变）：hasActiveRun=false 即清，防死 runId 残留
        DefaultEventProjector(db).applyConversations(
            listOf(
                ConversationRow(
                    conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                    lastMessagePreview = "", lastSeq = 3L, lastActiveAt = T0,
                    unreadCount = 0, hasActiveRun = false, reconciling = false,
                ),
            ),
        )
        val conv = db.hubQueries.selectConversation(CONV).executeAsOne()
        assertEquals(0L, conv.hasActiveRun)
        assertNull(conv.activeRunId)
    }

    // ── ⑨ wp-10：连接相位观察面——断连→reconnecting→linked 相位翻转 ──
    //
    // DefaultSyncScheduler 单主循环的相位落点走虚拟时钟断言（runTest backgroundScope +
    // StandardTestDispatcher）：
    //   ① 连接就绪 + Ready 后 R3 catchUp 追平 → linked（提示条唯一消失相位）
    //   ② closed 置位（模拟断网）→ 下个 5s 巡检 tick → 断开窗口 → reconnecting
    //   ③ 退避重连成功 → 再次 Ready + 追平 → linked（恢复后提示条自动消失）
    // catchUp 追平判据由 StubHubApi 提供空页且 nextCursor == currentWatermark == 游标。

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // 虚拟时钟 testScheduler.runCurrent/advanceTimeBy
    fun phaseFlipsLinkedReconnectingLinked() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        val cursors = DbEventCursorStore(db)
        val api = StubHubApi(snapshot = fixtureSnapshot(), eventsWatermark = WM)
        val engine = DefaultSyncEngine(api, StubAuth(), p, cursors)
        val ws = PhaseFakeWs()
        val scheduler = DefaultSyncScheduler(backgroundScope, engine, ws, cursors)

        scheduler.start()
        testScheduler.runCurrent() // runLoop 至首个挂起点（bootstrap→connect→consumeUntilClosed 5s tick），帧收集器已订阅
        assertEquals(SyncPhase.Catching, scheduler.phase.value) // 连接段在途（提示条弱提示）

        ws.emit(HubServerFrame.Ready(WM))
        testScheduler.runCurrent() // Ready → R3 先连后补 → 追平
        assertEquals(SyncPhase.Linked, scheduler.phase.value) // ① 追平 → linked

        ws.closed.value = HubWsClosed(1006.toShort(), "abnormal closure") // 模拟断网
        testScheduler.advanceTimeBy(5_001) // 巡检 tick@5s 判定 closed → 断开窗口
        assertEquals(SyncPhase.Reconnecting, scheduler.phase.value) // ② 断连 → reconnecting

        testScheduler.advanceTimeBy(2_001) // 退避（backoff 1s）到 → 重连 → 新消费循环挂起（尚未 ready）
        assertEquals(SyncPhase.Catching, scheduler.phase.value) // 重连在途 = catching（提示条保持）

        ws.emit(HubServerFrame.Ready(WM))
        testScheduler.runCurrent()
        assertEquals(SyncPhase.Linked, scheduler.phase.value) // ③ 恢复 → 再次追平 → linked

        scheduler.stop()
    }

    // ── ⑩ wp-10：HUB-SYNC-001 重建相位——linked → rebuilding → reconnecting ──

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // 虚拟时钟 testScheduler.runCurrent/advanceTimeBy
    fun phaseFlipsRebuildingOnSyncCursorExpired() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        val cursors = DbEventCursorStore(db)
        val api = StubHubApi(snapshot = fixtureSnapshot(), eventsWatermark = WM)
        val engine = DefaultSyncEngine(api, StubAuth(), p, cursors)
        val ws = PhaseFakeWs()
        val scheduler = DefaultSyncScheduler(backgroundScope, engine, ws, cursors)

        scheduler.start()
        testScheduler.runCurrent()
        ws.emit(HubServerFrame.Ready(WM))
        testScheduler.runCurrent()
        assertEquals(SyncPhase.Linked, scheduler.phase.value)

        // HUB-SYNC-001（410 cursor 过期）错误帧 → rebuilding 重建态（验收③ 410 重建提示）
        ws.emit(HubServerFrame.Error("HUB-SYNC-001", "cursor expired", retryable = false))
        testScheduler.runCurrent()
        assertEquals(SyncPhase.Rebuilding, scheduler.phase.value)
        assertEquals(WM, cursors.eventCursor()) // 重建 = 游标已重置回快照水位

        // 错误帧后服务端关闭连接 → 下个巡检 tick → 重连窗口（rebuilding → reconnecting 连续翻转）
        ws.closed.value = HubWsClosed(1000.toShort(), "server close")
        testScheduler.advanceTimeBy(5_001)
        assertEquals(SyncPhase.Reconnecting, scheduler.phase.value)
        scheduler.stop()
    }

    @Test
    fun rosterHintsCannotStartOrStopRuns() {
        val db = newDb()
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot())
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        fun row() = db.hubQueries.selectConversation(CONV).executeAsOne()
        fun roster(busy: Boolean, revision: Long) = p.applyEvent(ev("s$revision", EventEnvelope.SESSION_UPDATED,
            data = buildJsonObject {
                put("agentId", "main"); put("hasActiveRun", busy)
                put("label", "status-probe-20261212"); put("lifecycleRevision", revision)
            }))
        roster(true, 1)
        assertEquals(0L, row().hasActiveRun)
        assertEquals("status-probe-20261212", row().label)
        p.applyEvent(ev("start", EventEnvelope.RUN_STARTED, data = buildJsonObject {}, runId = "r"))
        roster(false, 1)
        assertEquals("r", row().activeRunId)
        assertEquals(1L, row().hasActiveRun)
        roster(true, 2)
        assertEquals(0L, row().hasActiveRun)
        assertNull(row().activeRunId)
    }

    @Test
    fun lateCalibrationCannotResurrectCompletedRunOrEraseNewRun() = runTest {
        val db = newDb()
        val p = DefaultEventProjector(db)
        val snapshot = fixtureSnapshot()
        p.applySnapshot(snapshot)
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        lateinit var engine: DefaultSyncEngine
        var nextEvent: EventEnvelope? = null
        var stale = snapshot.conversations.single()
        val api = object : StubHubApi() {
            override suspend fun conversations(limit: Int?, cursor: String?): ConversationsPage {
                nextEvent?.let { engine.onEventArrived(it) }
                nextEvent = null
                return ConversationsPage(listOf(stale))
            }
        }
        engine = DefaultSyncEngine(api, StubAuth(), p, DbEventCursorStore(db))
        nextEvent = ev("a", EventEnvelope.RUN_STARTED, data = buildJsonObject {}, runId = "r")
        engine.calibrateConversations()
        assertEquals("r", db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)
        stale = stale.copy(hasActiveRun = true, activeRunId = "r")
        nextEvent = ev("b", EventEnvelope.RUN_COMPLETED, data = buildJsonObject {}, runId = "r")
        engine.calibrateConversations()
        assertEquals(0L, db.hubQueries.selectConversation(CONV).executeAsOne().hasActiveRun)
    }

    @Test
    fun coldStartTerminalAndLateFramesRespectGatewayAndRun() {
        val db = newDb()
        val p = DefaultEventProjector(db)
        val snapshot = fixtureSnapshot()
        val active = snapshot.conversations.single().copy(hasActiveRun = true, activeRunId = "r")
        p.applySnapshot(snapshot.copy(conversations = listOf(active)))
        fun row() = db.hubQueries.selectConversation(CONV).executeAsOne()
        val end = ev("a", EventEnvelope.RUN_ABORTED, runId = "r", data = buildJsonObject {})
        p.applyEvent(end.copy(gatewayId = "other"))
        assertEquals("r", row().activeRunId)
        // 快照中有 runId，但本机尚未发送过消息，没有 sessionKey 映射。
        p.applyEvent(end)
        assertEquals(0L, row().hasActiveRun)
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        p.applyEvent(end.copy(id = "b", type = EventEnvelope.RUN_STARTED, runId = "new"))
        p.applyEvent(end.copy(id = "c", type = EventEnvelope.RUN_STARTED))
        p.applyEvent(end.copy(id = "d", type = EventEnvelope.RUN_STATUS, data = buildJsonObject { put("phase", "thinking") }))
        p.applyEvent(end.copy(id = "e", type = EventEnvelope.RUN_FAILED))
        p.applyConversations(listOf(active))
        assertEquals("new", row().activeRunId)
        assertTrue(db.hubQueries.selectRunStatusByConversation(CONV).executeAsList().isEmpty())
    }

    @Test
    fun thinkingRequiresTheExactActiveRun() {
        val live = UiConversation(CONV, GW, "status-probe-20261212", "main", "", 0L, T0, 0, true, false, "current")
        val current = UiRunPhase(GW, "current", "thinking", null, T0)
        val other = listOf(current.copy(gatewayId = "elsewhere"), current.copy(runId = "old"))
        val activity = UiWorkActivity(emptyList(), listOf(current) + other.map { it.copy(phase = "waiting") })
        assertTrue(activity.isThinkingFor(live))
        assertTrue(!UiWorkActivity(emptyList(), other).isThinkingFor(live))
        assertTrue(!activity.isThinkingFor(live.copy(hasActiveRun = false)))
        assertTrue(!activity.isThinkingFor(live.copy(activeRunId = null)))
        assertTrue(!activity.isThinkingFor(null))
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun liveRunEdgesCoalesceAndRecoverUnmappedConversation() = runTest {
        val db = newDb()
        val snapshot = fixtureSnapshot()
        val cursors = DbEventCursorStore(db)
        var requests = 0
        val api = object : StubHubApi(snapshot = snapshot) {
            override suspend fun conversations(limit: Int?, cursor: String?): ConversationsPage {
                requests++
                return ConversationsPage(listOf(snapshot.conversations.single().copy(hasActiveRun = true, activeRunId = "r")))
            }
        }
        val engine = DefaultSyncEngine(api, StubAuth(), DefaultEventProjector(db), cursors)
        val ws = PhaseFakeWs()
        val scheduler = DefaultSyncScheduler(backgroundScope, engine, ws, cursors)
        scheduler.start()
        testScheduler.runCurrent()
        fun emit(id: String, type: String, run: String) {
            ws.emit(HubServerFrame.Event(ev("z$id", type, data = buildJsonObject {}, runId = run)))
        }
        emit("1", EventEnvelope.RUN_STARTED, "r")
        emit("2", EventEnvelope.RUN_COMPLETED, "other")
        emit("3", EventEnvelope.RUN_STATUS, "r")
        testScheduler.advanceTimeBy(1_001)
        assertEquals(1, requests)
        assertEquals("r", db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)
        emit("4", EventEnvelope.RUN_FAILED, "r")
        testScheduler.runCurrent()
        assertNull(db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)
        scheduler.stop()
        testScheduler.advanceTimeBy(1_001)
        assertEquals(1, requests, "断连取消待执行的列表请求")
    }

    @Test
    fun idleCalibrationReleasesBlockedMessagesAndPhases() {
        val db = newDb()
        val p = DefaultEventProjector(db)
        val snapshot = fixtureSnapshot()
        p.applySnapshot(snapshot)
        db.hubQueries.upsertConvKey(GW, SK, CONV)
        p.applyEvent(ev("a", EventEnvelope.RUN_STARTED, data = buildJsonObject {}, runId = "r"))
        p.applyEvent(ev("b", EventEnvelope.RUN_STATUS, data = buildJsonObject { put("phase", "thinking") }, runId = "r"))
        db.hubQueries.upsertMessage(
            messageId = "msg", conversationId = CONV, seq = 3, role = "user", content = "hello",
            state = "final", uiState = "queued", commandId = null, idempotencyKey = "key",
            ts = T0, reason = null, attachments = null,
        )
        p.applyConversations(snapshot.conversations)
        assertEquals("delivered", db.hubQueries.selectMessage("msg").executeAsOne().uiState)
        assertTrue(db.hubQueries.selectRunStatusByConversation(CONV).executeAsList().isEmpty())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun steadyTrafficDoesNotStarveCalibration() = runTest {
        val db = newDb()
        val snapshot = fixtureSnapshot()
        val cursors = DbEventCursorStore(db)
        var requests = 0
        val api = object : StubHubApi(snapshot = snapshot, eventsWatermark = "a2") {
            override suspend fun conversations(limit: Int?, cursor: String?): ConversationsPage {
                requests++
                return ConversationsPage(snapshot.conversations)
            }
        }
        val engine = DefaultSyncEngine(api, StubAuth(), DefaultEventProjector(db), cursors)
        val ws = PhaseFakeWs()
        val scheduler = DefaultSyncScheduler(
            backgroundScope, engine, ws, cursors, calibrationIntervalMs = 10_000, timeSource = testScheduler.timeSource,
        )
        scheduler.start()
        testScheduler.runCurrent()
        repeat(3) {
            testScheduler.advanceTimeBy(3_000)
            ws.emit(HubServerFrame.Event(ev("a$it", EventEnvelope.RUN_STATUS, data = buildJsonObject {}, runId = "r")))
        }
        testScheduler.advanceTimeBy(6_001)
        assertEquals(1, requests)
        scheduler.stop()
    }

    @Test
    fun calibrationReachesOlderCardsAndStopsOnRepeatedCursor() = runTest {
        val db = newDb()
        val snapshot = fixtureSnapshot()
        val p = DefaultEventProjector(db)
        p.applySnapshot(snapshot)
        val requests = mutableListOf<String?>()
        val api = object : StubHubApi() {
            override suspend fun conversations(limit: Int?, cursor: String?): ConversationsPage {
                requests.add(cursor)
                check(requests.size <= 2)
                val row = snapshot.conversations.single()
                return ConversationsPage(
                    listOf(if (cursor == null) row.copy(conversationId = "other") else row.copy(hasActiveRun = true, activeRunId = "r")),
                    hasMore = true, nextCursor = "second",
                )
            }
        }
        DefaultSyncEngine(api, StubAuth(), p, DbEventCursorStore(db)).calibrateConversations()
        assertEquals(listOf(null, "second"), requests.toList())
        assertEquals("r", db.hubQueries.selectConversation(CONV).executeAsOne().activeRunId)
    }

    // ── fixture 工厂 ──

    private fun ev(
        id: String,
        type: String,
        sk: String? = SK,
        data: kotlinx.serialization.json.JsonObject,
        runId: String? = null,
    ) = EventEnvelope(id = id, seq = 1L, type = type, gatewayId = GW, sessionKey = sk, runId = runId, ts = T0, data = data)

    /** v1.1 快照行：10 字段（无 sessionKey/sessionId/lifecycleRevision）。 */
    private fun fixtureSnapshot() = SnapshotResponse(
        snapshotWatermark = WM,
        generatedAt = T0,
        gateways = listOf(GatewaySummary(gatewayId = GW, name = "mini", online = false, agents = listOf(AgentRef("main", "Main")))),
        conversations = listOf(
            ConversationRow(
                conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                lastMessagePreview = "hi", lastSeq = 2L, lastActiveAt = T0,
                unreadCount = 2, hasActiveRun = false, reconciling = false,
            ),
        ),
        messages = mapOf(
            CONV to listOf(
                MessageRow(messageId = "01JMSG00000000000000000001", seq = 1L, role = "assistant", content = "hi", state = "final"),
                MessageRow(messageId = "01JMSG00000000000000000002", seq = 2L, role = "user", content = "hello", state = "final"),
            ),
        ),
        readCursors = mapOf(CONV to 1L),
    )

    companion object {
        const val GW = "01JGW000000000000000000000"
        const val CONV = "01JCONV00000000000000000000"
        const val SK = "sk-main"
        const val WM = "01JAAA0000000000000000000000"
        const val T0 = "2026-11-03T08:00:00.000Z"
    }
}

/**
 * 同步层 stub API。wp-10 相位测试注入两个可运行面：`snapshot`（bootstrap/重建用）与
 * `events`（catchUp 追平判据：空页 + nextCursor == currentWatermark 即判追平）、
 * `conversations`（R4 校准）。其余端点保持 TODO（对应单测不触网）。
 */
private open class StubHubApi(
    private val snapshot: SnapshotResponse? = null,
    private val eventsWatermark: String = "",
) : HubApi {
    override suspend fun login(req: dev.sharpxia.agentreins.hub.auth.LoginRequest) = TODO()
    override suspend fun refresh(req: dev.sharpxia.agentreins.hub.auth.RefreshRequest) = TODO()
    override suspend fun registerDevice(req: dev.sharpxia.agentreins.hub.auth.DeviceRegistrationRequest) = TODO()
    override suspend fun listDevices() = TODO()
    override suspend fun deleteDevice(deviceId: String) = TODO()
    override suspend fun registerApnsToken(req: dev.sharpxia.agentreins.hub.auth.ApnsTokenRequest) = TODO()
    override suspend fun gateways() = TODO()
    override suspend fun conversations(limit: Int?, cursor: String?) =
        ConversationsPage(conversations = emptyList())
    override suspend fun messages(conversationId: String, before: Long?, limit: Int?) = TODO()
    override suspend fun sendMessage(conversationId: String, req: dev.sharpxia.agentreins.hub.projection.SendMessageRequest) = TODO()
    override suspend fun uploadMedia(conversationId: String, bytes: ByteArray, mime: String, fileName: String?, width: Int?, height: Int?) = TODO()
    override suspend fun fetchMediaContent(mediaId: String) = TODO() // #24 桩补齐（2026-11-09 多模态轮，此前缺桩 shared 测试编译不过）
    override suspend fun commands(conversationId: String) = TODO() // #21/#22 桩补齐（2026-11-09 多模态轮顺手修复，此前缺桩 shared 测试编译不过）
    override suspend fun models(conversationId: String) = TODO()
    override suspend fun markRead(conversationId: String, req: dev.sharpxia.agentreins.hub.projection.ReadCursorRequest) = TODO()
    override suspend fun createConversation(gatewayId: String, agentId: String, req: CreateConversationRequest) = TODO()
    override suspend fun compactConversation(conversationId: String) = TODO()
    override suspend fun agentStatus(gatewayId: String, agentId: String): AgentStatusResponse = TODO()
    override suspend fun renameConversation(conversationId: String, req: RenameConversationRequest) = TODO()
    override suspend fun cancelRun(runId: String, req: dev.sharpxia.agentreins.hub.projection.CancelRunRequest) = TODO()
    override suspend fun decideApproval(approvalId: String, req: dev.sharpxia.agentreins.hub.projection.ApprovalDecisionRequest) = TODO()
    override suspend fun snapshot(): SnapshotResponse = snapshot ?: TODO()
    // v1.3.0 网关供给面 stub（测试 fake 未覆盖管理面，恒不触达）
    override suspend fun createGateway(req: dev.sharpxia.agentreins.hub.projection.CreateGatewayRequest): dev.sharpxia.agentreins.hub.projection.GatewayCreatedResponse = TODO()
    override suspend fun rotateBridgeToken(gatewayId: String): dev.sharpxia.agentreins.hub.projection.BridgeTokenIssuedResponse = TODO()
    override suspend fun deleteGateway(gatewayId: String) = TODO()
    override suspend fun events(cursor: String, limit: Int?) =
        EventsPage(events = emptyList(), nextCursor = cursor, hasMore = false, currentWatermark = eventsWatermark)
}

private open class StubAuth : TokenManager {
    override suspend fun login(username: String, password: String, mfaCode: String?) = TODO()
    override suspend fun registerCurrentDevice(displayName: String, platform: String, model: String?, appVersion: String?) = TODO()
    override suspend fun restoreFromStoredRefreshToken() = false
    override suspend fun <T> withBearer(block: suspend (String) -> T): T = block("wp10-test-token")
    override fun currentAccessToken(): String? = null
    override suspend fun clearCredentials() {}
}

/** wp-10 相位测试用 WSS 假件：帧经 MutableSharedFlow 投喂（无 replay，先订阅后投喂）。 */
private class PhaseFakeWs : HubWsClient {
    private val outgoing = MutableSharedFlow<HubServerFrame>(extraBufferCapacity = 16)
    override val closed = MutableStateFlow<HubWsClosed?>(null)
    // 传输层活性计数（FLOW-5）：emit 即计活，与真件「任意到达帧刷活性」同语义
    override val transportActivity = MutableStateFlow(0L)
    override suspend fun connect(cursor: String) {}
    override suspend fun close() {}
    override fun frames(): Flow<HubServerFrame> = outgoing

    fun emit(frame: HubServerFrame) {
        check(outgoing.tryEmit(frame)) { "fake ws emit buffer overflow" }
        transportActivity.value += 1
    }
}
