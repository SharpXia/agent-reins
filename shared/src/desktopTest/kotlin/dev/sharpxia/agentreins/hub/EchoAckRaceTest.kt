package dev.sharpxia.agentreins.hub

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.sharpxia.agentreins.hub.projection.AgentRef
import dev.sharpxia.agentreins.hub.projection.ConversationRow
import dev.sharpxia.agentreins.hub.projection.DefaultEventProjector
import dev.sharpxia.agentreins.hub.projection.EventEnvelope
import dev.sharpxia.agentreins.hub.projection.GatewaySummary
import dev.sharpxia.agentreins.hub.projection.SnapshotResponse
import dev.sharpxia.agentreins.hubdb.HubDatabase
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 回显-ack 竞态与 queued 释放（desktopTest，2026-11-29 重复绘制修复轮）：
 *
 * 现象面（服务端事件表实锤 + 用户截图，2026-11-29 13:20 /status 复现）：网关快回显先于
 * command.acked(GATEWAY_ACKED) 到达（实测 echo 13:20:23.917 < ack 13:20:24.029）时乐观行
 * 还在 sending 态，旧「只清 delivered」回显去重清不掉它，ack 随后把它翻成 delivered =
 * 权威行 + 乐观行永久双气泡（用户观感「第一条消息发送状态两次、回复两次，实际第二条
 * /status 一直在排队」）。修法：
 * ① 回显无键 → 同会话同正文在途乐观行（sending/queued）按最旧优先内容对位整体提升
 *    （selectOptimisticIdemByContent + promoteLocalEcho）；
 * ② run 活跃期发送的 queued 行新增第二释放点 = 真实 assistant 行落地——/status 类网关
 *    即时应答 run 全程零 run.* 事件（事件表实查全史无 run.*），原单一释放点 run 终态
 *    永远不来，queued 永不释放。
 */
class EchoAckRaceTest {

    private fun newDb(): HubDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        HubDatabase.Schema.create(driver)
        return HubDatabase(driver)
    }

    private fun rows(db: HubDatabase) =
        db.hubQueries.selectMessages(CONV).executeAsList().sortedBy { it.seq }

    private fun projector(db: HubDatabase): DefaultEventProjector {
        val p = DefaultEventProjector(db)
        p.applySnapshot(fixtureSnapshot(lastSeq = 0L))
        db.hubQueries.upsertConvKey(GW, SK, CONV) // 自学习映射直连
        return p
    }

    private fun createdEv(
        id: String,
        messageId: String,
        role: String,
        content: String,
        seq: Long? = null,
        commandId: String? = null,
    ) = EventEnvelope(
        id = id, seq = 1L, type = EventEnvelope.MESSAGE_CREATED, gatewayId = GW,
        sessionKey = SK, runId = null, ts = T1,
        data = buildJsonObject {
            put("messageId", messageId)
            put("role", role)
            put("content", content)
            if (seq != null) put("sourceMessageSeq", seq)
            if (commandId != null) put("commandId", commandId)
        },
    )

    private fun ackedEv(id: String, status: String, idempotencyKey: String) = EventEnvelope(
        id = id, seq = 1L, type = EventEnvelope.COMMAND_ACKED, gatewayId = GW,
        sessionKey = SK, runId = null, ts = T1,
        data = buildJsonObject {
            put("commandId", "cmd-$idempotencyKey")
            put("status", status)
            put("idempotencyKey", idempotencyKey)
            put("commandType", "message.send")
        },
    )

    private fun upsertOptimistic(
        db: HubDatabase,
        idem: String,
        content: String,
        uiState: String,
        ts: String = T0,
    ) {
        db.hubQueries.upsertMessage(
            messageId = "opti-$idem", conversationId = CONV, seq = Long.MAX_VALUE,
            role = "user", content = content, state = "final", reason = null,
            uiState = uiState, commandId = null, idempotencyKey = idem, ts = ts,
            attachments = null,
        )
    }

    /** ① 竞态主修复：echo(无键) 先于 ack 到达 + sending 乐观行同文 → 内容对位提升，无双行。 */
    @Test
    fun fastEchoPromotesSendingOptimisticByContent() {
        val db = newDb()
        val p = projector(db)
        upsertOptimistic(db, "idem-b", "/status", uiState = "sending")

        // 协议次序倒挂形态：echo 先到（此时 ack 未到，乐观行 sending）
        p.applyEvent(createdEv(E1, "srv-echo-b", "user", "/status", seq = 1L))
        // ack 后到：对已提升行不得再产生第二行
        p.applyEvent(ackedEv(E2, "GATEWAY_ACKED", "idem-b"))

        val list = rows(db)
        assertEquals(1, list.size, "快回显必须按内容对位提升乐观行，ack 后到不得产生双行")
        val row = list.single()
        assertEquals("srv-echo-b", row.messageId)
        assertEquals(1L, row.seq)
        assertEquals("delivered", row.uiState)
        assertEquals("idem-b", row.idempotencyKey) // 提升不清幂等键列（对账留痕）
    }

    /** ② queued 乐观行同文对位提升：保留排队徽标（释放语义不变），真位次 + 权威 messageId。 */
    @Test
    fun echoPromotesQueuedOptimisticKeepingQueuedBadge() {
        val db = newDb()
        val p = projector(db)
        db.hubQueries.setConversationActiveRun(hasActiveRun = 1L, activeRunId = "run-x", conversationId = CONV)
        upsertOptimistic(db, "idem-q", "/status", uiState = "queued")

        p.applyEvent(createdEv(E1, "srv-echo-q", "user", "/status", seq = 2L))

        val list = rows(db)
        assertEquals(1, list.size)
        val row = list.single()
        assertEquals("srv-echo-q", row.messageId)
        assertEquals(2L, row.seq)
        assertEquals("queued", row.uiState, "排队事实由 run 终态/assistant 落地释放，回显不提前翻")
    }

    /** ③ 同文双发 FIFO 配对：两 echo 到达序=发送序，逐条提升两行，零双行零丢行。 */
    @Test
    fun doubleSameContentSendPairsFifoAcrossTwoEchoes() {
        val db = newDb()
        val p = projector(db)
        upsertOptimistic(db, "idem-1", "/status", uiState = "delivered", ts = T0)
        upsertOptimistic(db, "idem-2", "/status", uiState = "sending", ts = T1)

        p.applyEvent(createdEv(E1, "srv-echo-1", "user", "/status", seq = 1L))
        p.applyEvent(createdEv(E2, "srv-echo-2", "user", "/status", seq = 2L))

        val list = rows(db)
        assertEquals(2, list.size, "两次发送两条权威行，无双行")
        assertEquals(listOf("srv-echo-1", "srv-echo-2"), list.map { it.messageId })
        assertEquals(listOf(1L, 2L), list.map { it.seq })
        assertTrue(list.all { it.uiState == "delivered" })
    }

    /** ④ queued 行随真实 assistant 行落地释放（run 零事件形态——原单一释放点永远不来的补位）。 */
    @Test
    fun assistantFinalReleasesQueuedRows() {
        val db = newDb()
        val p = projector(db)
        db.hubQueries.setConversationActiveRun(hasActiveRun = 1L, activeRunId = "run-x", conversationId = CONV)
        upsertOptimistic(db, "idem-q", "/status", uiState = "queued")

        p.applyEvent(createdEv(E1, "srv-reply", "assistant", "状态回复", seq = 3L))

        val row = rows(db).single { it.idempotencyKey == "idem-q" }
        assertEquals("delivered", row.uiState, "assistant 行落地 = 队列前进，queued 行释放")
    }

    /** ⑤ 合成心跳行（role=''）不释放 queued——只有真实网关产出算队列前进。 */
    @Test
    fun syntheticRowDoesNotReleaseQueuedRows() {
        val db = newDb()
        val p = projector(db)
        db.hubQueries.setConversationActiveRun(hasActiveRun = 1L, activeRunId = "run-x", conversationId = CONV)
        upsertOptimistic(db, "idem-q", "/status", uiState = "queued")

        p.applyEvent(createdEv(E1, "syn-1", "", "无回复", seq = 3L))

        val row = rows(db).single { it.idempotencyKey == "idem-q" }
        assertEquals("queued", row.uiState, "合成行不算队列前进，queued 保持")
    }

    /** ⑥ 无在途同文行回落旧路径：权威行落库 + delivered 乐观行清理；异文 SENDING 行不动。 */
    @Test
    fun unmatchedEchoFallsBackToInsertAndDeliveredSweep() {
        val db = newDb()
        val p = projector(db)
        upsertOptimistic(db, "idem-old", "先发", uiState = "delivered")
        upsertOptimistic(db, "idem-live", "后发", uiState = "sending")

        p.applyEvent(createdEv(E1, "srv-echo-1", "user", "先发"))

        val ids = rows(db).map { it.messageId }
        assertTrue("srv-echo-1" in ids, "权威回显行落库")
        assertTrue("opti-idem-old" !in ids, "已 DELIVERED 同文乐观行被权威行取代")
        assertTrue("opti-idem-live" in ids, "异文在途 SENDING 行不得误清")
    }

    private fun fixtureSnapshot(lastSeq: Long) = SnapshotResponse(
        snapshotWatermark = WM,
        generatedAt = T0,
        gateways = listOf(GatewaySummary(gatewayId = GW, name = "mini", online = false, agents = listOf(AgentRef("main", "Main")))),
        conversations = listOf(
            ConversationRow(
                conversationId = CONV, gatewayId = GW, label = "主线", agentId = "main",
                lastMessagePreview = "", lastSeq = lastSeq, lastActiveAt = T0,
                unreadCount = 0, hasActiveRun = false, reconciling = false,
            ),
        ),
        messages = emptyMap(),
        readCursors = emptyMap(),
    )

    companion object {
        const val GW = "01JGW000000000000000000000"
        const val CONV = "01JCONV00000000000000000001"
        const val SK = "agent:main:main"
        const val WM = "01JAAA0000000000000000000000"
        const val T0 = "2026-11-29T05:20:16.000Z"
        const val T1 = "2026-11-29T05:20:24.000Z"
        const val E1 = "01JFIX00000000000000000011"
        const val E2 = "01JFIX00000000000000000012"
    }
}
