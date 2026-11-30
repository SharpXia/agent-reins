package dev.sharpxia.agentreins.desktopui

import dev.sharpxia.agentreins.hub.UiMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 指令回复判定 + 失败行重发判据（desktopApp jvmTest，2026-11-30 直出/失败排序轮；
 * iOS HubStore.commandReplyIds 同式镜像——单端改判据必须双端同步）。
 */
class MessageActionsRulesTest {

    private fun msg(
        id: String,
        role: String,
        content: String,
        uiState: String? = null,
        state: String = "final",
    ) = UiMessage(
        messageId = id, seq = 1L, role = role, content = content,
        state = state, uiState = uiState, ts = null, errorKind = null, attachments = emptyList(),
    )

    @Test
    fun slashPrecededAssistantRowsAreCommandReplies() {
        val messages = listOf(
            msg("u1", "user", "/model"),
            msg("a1", "assistant", "Current: cpa/local-fast\nThink: off"),
            msg("a2", "assistant", "补充说明"),
            msg("u2", "user", "普通提问"),
            msg("a3", "assistant", "普通回复"),
        )
        assertEquals(setOf("a1", "a2"), commandReplyIdsOf(messages), "/ 前置的两条连续助手行都算指令回复")
    }

    @Test
    fun nonSlashUserMessageDoesNotFlagFollowingAssistantRows() {
        val messages = listOf(
            msg("u1", "user", "什么是 /model 命令？"), // 不以 / 开头（正文提及不算）
            msg("a1", "assistant", "回复"),
        )
        assertTrue(commandReplyIdsOf(messages).isEmpty())
    }

    @Test
    fun slashPrefixIsTrimTolerant() {
        val messages = listOf(
            msg("u1", "user", "  /status  "),
            msg("a1", "assistant", "回复"),
        )
        assertEquals(setOf("a1"), commandReplyIdsOf(messages))
    }

    @Test
    fun resendableRequiresFailedUserRowWithContent() {
        assertTrue(isResendable(msg("m1", "user", "内容", uiState = "failed")))
        assertTrue(isResendable(msg("m2", "user", "内容", state = "failed")))
        assertFalse(isResendable(msg("m3", "user", "内容", uiState = "delivered")))
        assertFalse(isResendable(msg("m4", "assistant", "内容", uiState = "failed")), "助手失败行无命令面不可重发")
        assertFalse(isResendable(msg("m5", "user", "", uiState = "failed")), "空正文不可重发")
    }
}
