package dev.sharpxia.agentreins.hub

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.sharpxia.agentreins.hubdb.HubDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 失败行时序位（desktopTest，2026-11-30 发送失败排序修复轮）：乐观行 seq=Long.MAX 哨兵恒排
 * 底部，确定性拒绝（FAILED）后失败行沉到一切新消息之下（11-26 失败行沉到 11-28 内容下）。
 * 修 = 失败时落当前真实序列末位（DefaultCommandClient 失败分支 placeFailedRowSeq）+ 开屏
 * 对账兜历史（placeStuckFailedRows，幂等）；selectMessages 增 ts 次序 tiebreak 防 seq 平局
 * 乱序（失败行落位 N+1 后紧接的真实行 echo 同 seq）。
 */
class FailedRowOrderingTest {

    private fun newDb(): HubDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        HubDatabase.Schema.create(driver)
        return HubDatabase(driver)
    }

    private fun insertRow(
        db: HubDatabase,
        id: String,
        seq: Long,
        ts: String,
        uiState: String = "delivered",
        state: String = "final",
        idem: String? = null,
    ) {
        db.hubQueries.upsertMessage(
            messageId = id, conversationId = CONV, seq = seq, role = "user", content = "内容-$id",
            state = state, reason = null, uiState = uiState, commandId = null,
            idempotencyKey = idem, ts = ts, attachments = null,
        )
    }

    /** ① 失败行落当前真实序列末位：哨兵序挪到 MAX(非哨兵)+1，显示序回到消息时间位。 */
    @Test
    fun placeFailedRowSeqMovesSentinelToTimelineEnd() {
        val db = newDb()
        insertRow(db, "real-1", seq = 1L, ts = T_OLD)
        insertRow(db, "real-2", seq = 2L, ts = T_MID)
        insertRow(db, "failed-1", seq = Long.MAX_VALUE, ts = T_MID, uiState = "failed", idem = "idem-f1")

        db.hubQueries.placeFailedRowSeq(CONV, "idem-f1")

        val rows = db.hubQueries.selectMessages(CONV).executeAsList()
        assertEquals(listOf("real-1", "real-2", "failed-1"), rows.map { it.messageId }, "失败行排到当前末位而非恒沉底")
        assertEquals(3L, rows.last().seq)
    }

    /** ② 开屏兜历史：存量哨兵序失败行全部落位；已落位行幂等不动。 */
    @Test
    fun placeStuckFailedRowsRepairsLegacyAndIsIdempotent() {
        val db = newDb()
        insertRow(db, "real-1", seq = 1L, ts = T_OLD)
        insertRow(db, "stuck-a", seq = Long.MAX_VALUE, ts = T_MID, uiState = "failed", idem = "idem-a")
        insertRow(db, "stuck-b", seq = Long.MAX_VALUE, ts = T_MID, uiState = "failed", idem = "idem-b")
        insertRow(db, "sending", seq = Long.MAX_VALUE, ts = T_MID, uiState = "sending", idem = "idem-s")

        db.hubQueries.placeStuckFailedRows(CONV, CONV)

        val ids = db.hubQueries.selectMessages(CONV).executeAsList().map { it.messageId }
        assertTrue(ids.indexOf("stuck-a") > ids.indexOf("real-1"), "存量失败行 a 落位到真实行之后")
        assertTrue(ids.indexOf("stuck-b") > ids.indexOf("stuck-a"), "两行存量失败行严格递增")
        assertTrue(ids.indexOf("sending") > ids.indexOf("stuck-b"), "sending 乐观行保持哨兵序在末位（新于失败行）")

        // 幂等：再跑一遍不改变顺序（已非哨兵序的失败行不动）
        db.hubQueries.placeStuckFailedRows(CONV, CONV)
        assertEquals(ids, db.hubQueries.selectMessages(CONV).executeAsList().map { it.messageId })
    }

    /** ③ ts tiebreak：失败行落位 N+1 后紧接的真实行 echo 同 seq → 先发生者在前。 */
    @Test
    fun selectMessagesTieBreaksByTsOnEqualSeq() {
        val db = newDb()
        insertRow(db, "real-1", seq = 1L, ts = T_OLD)
        // 失败行落位 2（seq=2）后，真实行 echo 也取 seq=2 但时间更晚（epoch 毫秒串 vs RFC3339
        // 字典序恰好先发生者在前——真实行时间晚于失败行）
        insertRow(db, "failed-1", seq = 2L, ts = "1769433600000", uiState = "failed", idem = "idem-f")
        insertRow(db, "real-2", seq = 2L, ts = T_MID)

        val ids = db.hubQueries.selectMessages(CONV).executeAsList().map { it.messageId }
        assertEquals(listOf("real-1", "failed-1", "real-2"), ids, "seq 平局按 ts 稳定先后，失败行不越到新行之后")
    }

    /** ④ 非本会话行不参与落位计算（MAX 按会话隔离）。 */
    @Test
    fun placementIsScopedToConversation() {
        val db = newDb()
        insertRow(db, "real-1", seq = 1L, ts = T_OLD)
        db.hubQueries.upsertMessage(
            messageId = "other-conv", conversationId = "01JCONV00000000000000000002", seq = 50L,
            role = "user", content = "他会话行", state = "final", reason = null, uiState = "delivered",
            commandId = null, idempotencyKey = null, ts = T_OLD, attachments = null,
        )
        insertRow(db, "failed-1", seq = Long.MAX_VALUE, ts = T_MID, uiState = "failed", idem = "idem-f")

        db.hubQueries.placeFailedRowSeq(CONV, "idem-f")

        val seq = db.hubQueries.selectMessage("failed-1").executeAsOne().seq
        assertEquals(2L, seq, "落位只数本会话真实 seq（他会话的 50 不计入）")
    }

    companion object {
        const val CONV = "01JCONV00000000000000000001"
        const val T_OLD = "2026-11-26T03:20:00.000Z"
        const val T_MID = "2026-11-29T05:20:00.000Z"
    }
}
