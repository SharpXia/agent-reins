package dev.sharpxia.agentreins.hub.projection

import dev.sharpxia.agentreins.hubdb.HubDatabase
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.concurrent.Volatile

// ── 事件载荷 DTO（hub-wss-frames-v1.schema.json $defs/Data* 镜像，v1.1；宽松解析，未知字段忽略） ──

@Serializable
private data class DataMessageDelta(
    val messageId: String,
    val deltaText: String,
    val replace: Boolean? = null,
    /**
     * 2026-11-21 流式单行归一轮 additive（开放对象 additive 键，宽松解析纪律；桥侧两实现现网
     * 均发送：openclaw normalize/index.ts 恒 dstream:<runId>、hermes normalize.ts 逐窗发送）：
     * true = 本帧 messageId 是 run 域合成锚（无锚 chat.delta 的合并产物），投影行键可按信封
     * runId 归一（见 onMessageDelta）。缺省/缺信封 runId = 旧行为（按 d.messageId 建行）。
     */
    val runScoped: Boolean? = null,
)

/** v1.1：openclawId/sessionId 已撤（App 面禁出 openclaw 锚字段，02 R7）。
 *  2026-11-06 真机修复：sourceMessageSeq 契约必填（hub-wss-frames-v1 DataMessageCreated required），
 *  但 eventlog 存量行（bridge 修复前入库）不带该字段——必填解码整帧失败 → message.created
 *  族静默 skip，除冷启动快照外任何消息进不了详情页（真机 0.5.4 根因）。改为缺省 0 + 落库时
 *  兜底（见 onMessageCreated），宽松解析纪律与全文件一致。 */
@Serializable
private data class DataMessageCreated(
    val messageId: String,
    val role: String,
    val content: String,
    val sourceMessageSeq: Long = 0,
    val commandId: String? = null,
    val idempotencyKey: String? = null,
    /**
     * v1.2.0 additive（多模态 v1，设计稿 §3 事件面）：行级媒体附件（MessageAttachment[] 同形，
     * source=hub 行 mediaId 必带、source=external 行 url 必带）。载荷为开放对象 additive 键
     * （08 §10.1），此处以原始 JsonElement 承载、onMessageCreated 内再解码——**坏形状降级空清单
     * 而不整帧丢弃**：attachments 是展示面，解码失败不应让消息正文一起丢失（与本文件「宽松
     * 解析、缺键降级」纪律同源）。老桥/老 Hub 载荷无此字段即 null。
     */
    val attachments: JsonElement? = null,
)

@Serializable
private data class DataMessageReplaced(val messageId: String, val content: String)

/** reason 可选（v1.1 载荷仅在携带 errorKind 时透传，bridge/src/normalize/index.ts chat.error）：
 *  缺省不整帧丢弃——失败终态照落，reason 列置 NULL。 */
@Serializable
private data class DataMessageFailed(val messageId: String, val reason: String? = null)

@Serializable
private data class DataSessionCreated(
    /** 容缺（2026-11-06，同 DataSessionUpdated）：桥现网载荷身份字段在信封、其余常缺省。 */
    val sessionKey: String = "",
    val agentId: String,
    val label: String = "",
)

/** v1.1：sessionId 已撤；lifecycleRevision 保留 = 化身更替信号（客户端据此失效本地缓存，05 §3.10）。 */
@Serializable
private data class DataSessionUpdated(
    val sessionKey: String = "",
    val agentId: String,
    /** 可选（2026-11-06 容缺）：桥现网载荷不挂数据内 label/sessionKey/lifecycleRevision
     *  （sessionKey 走信封；label 仅有 chat.title 变更帧携带；revision 从不出场）——必填
     *  解码曾整族失败 → session.updated 全 drop，两跳暂存/归属学习在真机从未生效。缺省
     *  语义：label="" = 不变更（upsert NULLIF 守卫）；revision=null = 不变更（COALESCE）。 */
    val label: String = "",
    val lifecycleRevision: Long? = null,
)

@Serializable
private data class DataSessionRemoved(val sessionKey: String)

@Serializable
private data class DataApprovalRequested(
    val runId: String,
    val approvalId: String,
    val toolName: String,
    val payloadSummary: String,
)

@Serializable
private data class DataApprovalResolved(
    val runId: String,
    val approvalId: String,
    val decision: String,
    val decidedBy: String,
    val decisionRaw: JsonElement? = null,
)

@Serializable
private data class DataCommandAcked(
    val commandId: String,
    val idempotencyKey: String,
    val commandType: String,
    val status: String,
    val previousStatus: String,
)

@Serializable
private data class DataCommandFailed(
    val commandId: String,
    val idempotencyKey: String,
    val commandType: String,
    val status: String,
    val previousStatus: String,
    val errorCode: String,
    val retryable: Boolean? = null,
)

@Serializable
private data class DataReadUpdated(val conversationId: String, val reader: String, val readUpTo: Long)

/** wp-15 可选项：run.status 载荷（additive 06 §3.2）。phase 期望为 Gateway 启动阶段枚举，
 *  宽松解析为字符串——异常 phase 不整帧丢弃（未知字段容忍纪律）。 */
@Serializable
private data class DataRunStatus(
    val phase: String? = null,
    val retry: DataRunStatusRetry? = null,
    val errorMessage: String? = null,
    val stopReason: String? = null,
    /** 2026-11-07：Bridge 对子 Agent 会话键（agent:<id>:subagent:*）帧附加的呈现说明（'子 Agent 执行中'）。 */
    val detail: String? = null,
)

@Serializable
private data class DataRunStatusRetry(val attempt: Int? = null, val maxAttempts: Int? = null, val reason: String? = null)

/**
 * wp-15：tool.* 载荷（双形状宽松解码）。契约注册形状（hub-wss-frames-v1.schema.json
 * DataToolStarted：toolName/toolCallKey/inputSummary）与 Bridge 实际透传形状
 * （normalize/index.ts normalizeToolEvent：name/toolCallId/args/result）并存——
 * 投影取并集键宽容解析，缺键降级（toolName 空串、summary null），不整帧丢弃：
 * 事件内容是非权威呈现面（计数与状态优先于名称），丢弃反而制造缺失。
 */
@Serializable
private data class DataToolEvent(
    val toolName: String? = null,
    val name: String? = null,
    val toolCallKey: String? = null,
    val toolCallId: String? = null,
    val inputSummary: String? = null,
) {
    /** 取名称：契约键优先、Bridge 键兜底；两者皆缺 = ''（UI 兜底呈现，不虚构）。 */
    val resolvedName: String get() = toolName ?: name ?: ""
    /** 取调用关联键：契约键优先、Bridge 键兜底；两者皆缺 = null（该帧不可定位调用，跳过）。 */
    val resolvedKey: String? get() = toolCallKey ?: toolCallId
}

/** 快照落定 / 事件应用时投影仪对外可见的统计（验收取证用）。 */
class ProjectionStats {
    @Volatile var eventsApplied: Int = 0
    @Volatile var eventsSkipped: Int = 0 // 载荷解析失败/目标行缺失而忽略内容（游标照常推进）
    @Volatile var snapshotsApplied: Int = 0
}

/**
 * [EventProjector] 的 SQLite 落库实现（05 §3.11 合并规则，契约 v1.1 路由）。
 *
 * 路由模型（Hub.sq v4/v7 文件头）：卡片主键 = conversationId（快照/列表是卡片唯一来源）；
 * 事件→卡片经 hubConvKeys 映射 (gatewayId, sessionKey) → conversationId。映射三条学习通道：
 * ① 自发送回执链（message.created 的 idempotencyKey → 命令队列/乐观行携带的 conversationId）；
 * ② 自命令 ack（信封 sessionKey + 队列条目）；③ 两跳归属（v7 wp-4）——session.created/updated
 * 载荷 (sessionKey, agentId) 未映射时暂存 hubSessionAgents，卡片行 (gatewayId, agentId) 到位后
 * 连结写 hubConvKeys（twoHop=1）。**两跳行分域消费**：只供 run 终态通知与
 * approval.requested 的归属面；message.*（时间线/未读）、session.updated 身份（label/
 * 化身）、run.started 活跃翻转、tool.* 与 run.status 捕获只认自学习行——同 agent 的 channel/TG
 * 会话与任务会话由此不混入主线卡（app 主会话隔离，2026-11-06 聚合轮 allowlist 收口的客户端
 * 对位；ADR-14 不解析键形态，以「学习通道」作隔离边界）。
 * 未映射事件不建卡：skip 并靠 R4 周期校准兜底。
 * 幂等性边界（INV-1）：本类所有写路径除 delta append/占位行创建外均为 upsert/幂等 UPDATE；
 * delta 的重复防护由调用方（事件 id 去重 + 水位裁决）承担。
 */
class DefaultEventProjector(
    private val db: HubDatabase,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
    },
    /**
     * 出投影层回调（v1.3.0 additive，多网关轮设计稿 §3.1/§3.2）：GATEWAY_AGENTS_CHANGED
     * （agent 首见边沿）投影事务**提交成功后**触发，入参 = 载荷 gatewayId——事务失败/回滚
     * 不触发（服务端 ApplyTx 后逐边沿回调同形态）。事件只带 {gatewayId} 无投影写面，回调
     * 是本分支唯一动作；回调方（DefaultHubClient.refreshGateways）必须非阻塞（接 2s 防抖
     * 回拉 GET /v1/gateways，行级 upsert 回投影库）。缺省 null = 零行为变化（既有装配与
     * 全部测试不受影响）；老服务端不发本类型，缺省走 else 忽略分支语义不变（06 §12.2）。
     */
    private val onGatewayAgentsChanged: ((gatewayId: String) -> Unit)? = null,
) : EventProjector {

    val stats = ProjectionStats()

    // Hub 的 runs 终态只读。连接期记住最近终态，挡住不同事件 id 的迟到 started/status。
    // 生命周期随本登录的 projector；重启后的权威基线由快照和列表提供。
    private val finishedRuns = LinkedHashSet<Pair<String, String>>()

    // FLOW-4 债清偿（2026-11-22）：终态转移节流计数（best-effort——投影事件流单协程消费，
    // 计数竞态最坏推迟一次剪枝，无害）。运行期挂点；启动兜底 = DefaultHubClient.start 尾部。
    private var terminalTransitions: Long = 0

    // ── 快照整体覆盖（05 §3.11 铁律：先覆盖基线，禁止 upsert 到已含事件的模型上） ──

    override fun applySnapshot(snapshot: SnapshotResponse) {
        db.transaction {
            db.hubQueries.clearGateways()
            snapshot.gateways.forEach { g ->
                db.hubQueries.insertGateway(
                    gatewayId = g.gatewayId,
                    name = g.name,
                    online = if (g.online) 1L else 0L,
                    lastSeenAt = g.lastSeenAt,
                    agentsJson = json.encodeToString(ListSerializerAgentRef, g.agents),
                    provider = g.provider ?: "", // v10：快照行 provider 透传（未知省略行落 ''）
                )
            }
            db.hubQueries.clearConversations()
            db.hubQueries.clearMessages()
            db.hubQueries.clearReadCursors()
            snapshot.conversations.forEach { c ->
                val run = c.activeRunId?.takeIf { c.hasActiveRun && it.isNotBlank() }
                db.hubQueries.upsertConversation(
                    conversationId = c.conversationId,
                    gatewayId = c.gatewayId, // v5（wp-11）：required 字段落库，不再投影即丢
                    label = c.label,
                    agentId = c.agentId,
                    lastMessagePreview = c.lastMessagePreview,
                    lastSeq = c.lastSeq,
                    lastActiveAt = c.lastActiveAt,
                    unreadCount = c.unreadCount.toLong(),
                    hasActiveRun = if (run != null) 1L else 0L,
                    activeRunId = run,
                    reconciling = if (c.reconciling) 1L else 0L,
                )
                snapshot.messages[c.conversationId]?.forEach { m ->
                    db.hubQueries.upsertMessage(
                        messageId = m.messageId,
                        conversationId = c.conversationId,
                        seq = m.seq,
                        role = m.role,
                        content = m.content,
                        state = m.state,
                        reason = m.errorKind, // v4：wp-4 additive errorKind → reason 列（事件路径共用，冷启动失败行由此获得原因）
                        uiState = m.uiState,
                        commandId = m.commandId,
                        idempotencyKey = m.idempotencyKey,
                        ts = m.timestamp,
                        attachments = encodeAttachments(m.attachments.orEmpty()), // v9：快照行附件 → JSON 列（老行缺省空清单落 NULL）
                    )
                }
                snapshot.readCursors[c.conversationId]?.let { up ->
                    db.hubQueries.upsertReadCursor(c.conversationId, up)
                }
            }
            // 映射表跨重建保留（conversationId 化身更替后不变），失效项（卡已不存在）清掉；
            // 两跳暂存行（跨重建保留）按快照卡行 (gatewayId, agentId) 再连结——快照后映射即全量可用，
            // 不等下一次 R4 校准
            joinStagedSessionAgents(snapshot.conversations)
            db.hubQueries.clearConvKeysOrphan()
        }
        stats.snapshotsApplied++
    }

    /** 会话列表校准（08 §4.2）：upsert 合并，不清表、不碰自学习映射（跨校准保留）；
     *  两跳暂存行按校准卡行 (gatewayId, agentId) 连结（v7 wp-4——新卡首条 run/审批由此即刻有归属）。 */
    override fun applyConversations(rows: List<ConversationRow>, complete: Boolean) {
        db.transaction {
            val previouslyActive = db.hubQueries.selectActiveConversationIds().executeAsList().toSet()
            if (complete) {
                // 仅淘汰列表投影。历史消息、游标、发送队列和服务器 session 不随换卡删除。
                val returned = rows.mapTo(mutableSetOf()) { it.conversationId }
                db.hubQueries.selectConversations().executeAsList().forEach { cached ->
                    if (cached.conversationId !in returned) db.hubQueries.deleteConversation(cached.conversationId)
                }
            }
            rows.forEach { incoming ->
                // 列表投影尚未追上终态时只保护运行字段，仍接收新卡、名称和未读数等独立信息。
                val stale = incoming.activeRunId != null && (incoming.gatewayId to incoming.activeRunId) in finishedRuns
                val run = when {
                    stale || (!complete && incoming.hasActiveRun && incoming.activeRunId == null) ->
                        db.hubQueries.selectConversation(incoming.conversationId).executeAsOneOrNull()
                            ?.takeIf { it.hasActiveRun == 1L }?.activeRunId
                    incoming.hasActiveRun -> incoming.activeRunId
                    else -> null
                }?.takeIf { it.isNotBlank() }
                val c = incoming.copy(hasActiveRun = run != null, activeRunId = run)
                if (!c.hasActiveRun && c.conversationId in previouslyActive) {
                    // 漏掉终态后，权威校准也要解除排队并清掉残留阶段。已有部分正文留作静态阅读。
                    db.hubQueries.releaseQueuedRows(c.conversationId)
                    db.hubQueries.deleteRunStatusByConversation(c.conversationId)
                }
                db.hubQueries.upsertConversation(
                    conversationId = c.conversationId,
                    gatewayId = c.gatewayId, // v5（wp-11）：校准行同路径透出
                    label = c.label,
                    agentId = c.agentId,
                    lastMessagePreview = c.lastMessagePreview,
                    lastSeq = c.lastSeq,
                    lastActiveAt = c.lastActiveAt,
                    unreadCount = c.unreadCount.toLong(),
                    hasActiveRun = if (c.hasActiveRun) 1L else 0L,
                    // v6（wp-3）：校准路径同口径回填 activeRunId（快照路径同注释）
                    activeRunId = c.activeRunId,
                    reconciling = if (c.reconciling) 1L else 0L,
                )
            }
            joinStagedSessionAgents(rows)
            db.hubQueries.clearConvKeysOrphan()
        }
    }

    // ── 事件应用（05 §3.11 表；载荷解析失败/目标行缺失 → 忽略内容，游标由调用方照常推进） ──

    override fun applyEvent(envelope: EventEnvelope) {
        // v1.3.0（gateway.agents_changed 边沿出投影层）：本事件无投影写面（data 只带
        // {gatewayId}，roster 权威在 REST 快照面）——分支内只记账，事务提交成功后经
        // [onGatewayAgentsChanged] 出投影层（回滚不触发；缺省回调 null 时无任何动作）。
        var gatewayAgentsEdge: String? = null
        db.transaction {
            when (envelope.type) {
                EventEnvelope.MESSAGE_DELTA -> onMessageDelta(envelope)
                EventEnvelope.MESSAGE_CREATED -> onMessageCreated(envelope)
                EventEnvelope.MESSAGE_REPLACED -> onMessageReplaced(envelope)
                EventEnvelope.MESSAGE_FAILED -> onMessageFailed(envelope)
                // run.started 只认自学习映射（v7 分域）：两跳归属的他端/channel run 不得翻转卡片
                // 活跃态（hasActiveRun/activeRunId 是本端 Stop 按钮与活跃标记的权威面）
                EventEnvelope.RUN_STARTED -> setRun(envelope, true)
                // run 终态允许两跳归属（通知面消费；写面由 setRun 终态守卫保护本地在途 run 状态）
                EventEnvelope.RUN_COMPLETED,
                EventEnvelope.RUN_FAILED,
                EventEnvelope.RUN_ABORTED,
                -> setRun(envelope, false)
                // wp-15 可选项（additive）：run.status = Bridge chat status/aborted 变体的 Run 阶段帧
                //（06 §3.2 additive 注册）；老服务端不发本类型，缺省走 else 忽略分支语义不变。
                EventEnvelope.RUN_STATUS -> onRunStatus(envelope)
                // wp-15：tool.* 本地捕获（v6 hubToolEvents）——Hub 无工具投影表、断线窗口不补发
                //（06 §10.2），会话页「工作过程」披露条只呈现本地已捕获部分，不承诺完整。
                EventEnvelope.TOOL_STARTED -> onToolStarted(envelope)
                EventEnvelope.TOOL_COMPLETED -> onToolFinished(envelope, "completed")
                EventEnvelope.TOOL_FAILED -> onToolFinished(envelope, "failed")
                EventEnvelope.SESSION_CREATED -> onSessionCreated(envelope)
                EventEnvelope.SESSION_UPDATED -> onSessionUpdated(envelope)
                EventEnvelope.SESSION_REMOVED -> onSessionRemoved(envelope)
                EventEnvelope.GATEWAY_ONLINE, EventEnvelope.GATEWAY_OFFLINE -> {
                    val gw = envelope.data.jsonObject["gatewayId"]?.toString()?.trim('"')
                    if (gw != null) {
                        db.hubQueries.setGatewayOnline(
                            online = if (envelope.type == EventEnvelope.GATEWAY_ONLINE) 1L else 0L,
                            lastSeenAt = envelope.ts,
                            gatewayId = gw,
                        )
                    }
                }
                // v1.3.0 additive（gateway 域扩，分支形状镜像上方 online/offline）：agent 首见
                // 边沿通知——data 只带 {gatewayId}、不携带 roster 全量（06 §3.5），投影库零写入；
                // roster 权威 = GET /v1/gateways / 快照，由出投影层回调（缺省 null）驱动防抖回拉。
                // gatewayId 缺省 = 毒帧按忽略处理（不出回调），游标照常推进（调用方义务）。
                EventEnvelope.GATEWAY_AGENTS_CHANGED ->
                    gatewayAgentsEdge = envelope.data.jsonObject["gatewayId"]?.toString()?.trim('"')
                        ?.takeIf { it.isNotEmpty() }
                EventEnvelope.APPROVAL_REQUESTED -> onApprovalRequested(envelope)
                EventEnvelope.APPROVAL_RESOLVED -> onApprovalResolved(envelope)
                EventEnvelope.COMMAND_ACKED -> onCommandAcked(envelope)
                EventEnvelope.COMMAND_FAILED -> onCommandFailed(envelope)
                EventEnvelope.READ_UPDATED -> onReadUpdated(envelope)
                else -> Unit // 未注册类型：忽略内容，照常推进游标（06 §12.2 义务 2）
            }
        }
        // 事务提交成功后才出投影层回调（设计稿 §3.1 出站装配形态：终态返回、已落库之后触发）
        gatewayAgentsEdge?.let { gw -> onGatewayAgentsChanged?.invoke(gw) }
        stats.eventsApplied++
    }

    // ── message 域 ───────────────────────────────────────────────────────────

    private fun onMessageDelta(envelope: EventEnvelope) {
        val d = decode(DataMessageDelta.serializer(), envelope.data) ?: return skip()
        // 行键归一（2026-11-21 流式单行归一轮）：runScoped=true 且信封 runId 在场时，行键统一取
        // dstream:<envelope.runId>——run 域单行不变量：同一 run 流式期间投影库至多一条 streaming
        // 行，增量数据原地追加。OpenClaw 无锚路径 messageId 现值即 dstream:<runId>，归一后同串
        // 零行为差；Hermes 合并器每 2s 窗给异锚 messageId（dstream:<admissionId>:<seq> 哈希），
        // 归一前每窗新建一行（多行并存、created 才合成一条），归一后各窗收口为单行追加。
        // 缺 runId（退化形态，如 dstream:unknown:<seq>）回退 d.messageId = 旧行为。
        val rowKey =
            if (d.runScoped == true && !envelope.runId.isNullOrEmpty()) "dstream:" + envelope.runId
            else d.messageId
        if (envelope.runId != null && (envelope.gatewayId to envelope.runId) in finishedRuns) return skip()
        val row = db.hubQueries.selectMessage(rowKey).executeAsOneOrNull()
        if (row == null) {
            // 缺行建 streaming 占位行（v4，wp-5①）：wp-1 探针定档「无锚」——本宿主 Gateway 的
            // chat.delta 不带 __openclaw 信封，合并产物 messageId = dstream:<runId>（run 域合成
            // 身份），与 created 行 messageId（displayRowId 26hex）**异锚**——缺行不再是边缘而是
            // 主路径，直接 skip 即流式面上游缺口。门卫：仅会话存在活跃 run 时建占位（run.started
            // 先于 delta 同序到达/快照 hasActiveRun=1）；无活跃 run 的缺行 delta = 迟到重放噪声
            // （合并器 final 后抑制驱逐兜底放行/run 终态清除后再到），skip 防幽灵气泡复活。
            // 只认自学习映射（v7 分域）：两跳行是同 agent 其它会话（channel/任务），不得写入主线卡时间线
            val convId = resolveConversation(envelope, null, allowTwoHop = false) ?: return skip() // 未映射不建卡（卡片唯一来源 = 快照/校准）
            val conv = db.hubQueries.selectConversation(convId).executeAsOneOrNull() ?: return skip()
            if (conv.hasActiveRun == 0L) return skip()
            db.hubQueries.upsertMessage(
                messageId = rowKey,
                conversationId = convId,
                // 占位行 seq 取当前权威 lastSeq+1（显示序压到末尾；服务端消息 seq 口径不被污染——
                // 不推进 lastSeq。禁止 MAX(messages.seq)+1：乐观用户行 seq=Long.MAX_VALUE 会溢出）。
                // run 域单行不变量：行键按 run 归一后，同 run 各窗 delta 命中本行原地追加；
                // 仅退化形态（runScoped 帧缺信封 runId）回退旧行为、多占位行可能并列（终态清除兜底）。
                seq = conv.lastSeq + 1L,
                role = "assistant",
                content = if (d.replace == true) d.deltaText else "",
                state = STATE_STREAMING,
                reason = null,
                uiState = null,
                commandId = null,
                idempotencyKey = null,
                ts = envelope.ts,
                attachments = null, // 流式占位行无附件语义；权威 created 行落定时由终态清除收敛为单条 final
            )
            if (d.replace != true) {
                db.hubQueries.appendMessageContent(d.deltaText, rowKey)
            }
            return
        }
        if (d.replace == true) {
            db.hubQueries.replaceMessageContent(d.deltaText, rowKey)
        } else {
            db.hubQueries.appendMessageContent(d.deltaText, rowKey)
        }
    }

    private fun onMessageCreated(envelope: EventEnvelope) {
        val d = decode(DataMessageCreated.serializer(), envelope.data) ?: return skip()
        // v9 多模态：载荷 attachments（开放对象 additive 原始 JsonElement）独立解码——坏形状
        // 降级空清单、不整帧丢弃（附件是展示面，解码失败不得连坐消息正文；DTO 注释）。
        // 空清单落列 NULL（与存量无附件行同形，encodeAttachments）。
        val attachments = decodeAttachmentsElement(d.attachments)
        // 只认自学习映射（v7 分域，注释同 onMessageDelta）：同 agent 的 channel/任务会话消息
        // 不得写入主线卡时间线、不得推未读（app 主会话隔离）
        val convId = resolveConversation(envelope, d.idempotencyKey, allowTwoHop = false) ?: return skip()
        // seq 兜底（2026-11-06 真机修复，DTO 注释）：存量事件行不带 sourceMessageSeq（=0）时，
        // 按当前权威 lastSeq+1 顺延——与 delta 占位行同款兜底口径（服务端 seq 口径不被污染：
        // 不回写 lastSeq 之外的服务端语义）。卡片行缺失（快照/校准未到）且无载荷 seq → 保守 skip。
        val seq = if (d.sourceMessageSeq > 0L) d.sourceMessageSeq else {
            db.hubQueries.selectConversation(convId).executeAsOneOrNull()?.lastSeq?.plus(1L)
                ?: return skip()
        }
        val isUser = d.role == "user"
        // 用户行回执：同 idempotencyKey 的本地乐观行（PENDING_LOCAL 期 messageId=幂等键）整体提升，
        // 避免乐观行与服务端行双行并存（05 §3.9 义务 4 的 UI 翻转语义）
        if (isUser && d.idempotencyKey != null &&
            db.hubQueries.selectMessageByIdem(d.idempotencyKey).executeAsOneOrNull() != null
        ) {
            db.hubQueries.promoteLocalEcho(
                messageId = d.messageId,
                content = d.content,
                seq = seq,
                commandId = d.commandId,
                ts = envelope.ts,
                idempotencyKey = d.idempotencyKey,
            )
            db.hubQueries.touchConversationPreview(
                preview = d.content.take(PREVIEW_MAX),
                seq = seq,
                lastActiveAt = envelope.ts,
                conversationId = convId,
            )
            return
        }
        if (!isUser) {
            // 异锚收敛清除（v4，wp-5①主分支，评审阻塞项 1③）：非用户权威行落定时清除同会话
            // 其余流式占位行（messageId ≠ 本行）——无锚 delta 占位行（dstream:<runId>）与 created
            // 行异锚，不清除即「流式幽灵气泡 + 重复 final 气泡」。同锚分支（未来 Gateway 回锚）
            // 下占位行即本行（被 ≠ 排除），随后 INSERT OR REPLACE 同键覆盖收敛，防御性保留。
            db.hubQueries.deleteStreamingPlaceholdersExcept(convId, d.messageId)
            // 排队释放第二支点（2026-11-29 重复绘制修复轮）：run 活跃期发送的 queued 乐观行
            // 原单一释放点 = run 终态事件（setRun releaseQueuedRows）；/status 类网关即时应答
            // run 全程零 run.* 事件（事件表实查该会话全史无 run.*），终态不来 = queued 永不
            // 释放「一直在排队」。网关产出真实 assistant 行 = 队列前进的地面证据，随行释放
            // 本会话 queued 行（幂等：仅 queued→delivered 单向翻转，合成心跳行不计）。
            if (d.role != ROLE_SYNTHETIC) {
                db.hubQueries.releaseQueuedRows(convId)
            }
        } else if (d.idempotencyKey == null) {
            // 内容对位提升（2026-11-29 重复绘制修复轮）：回显不带幂等键时，同会话同正文的
            // 在途乐观行（sending/queued）按最旧优先整体提升为权威行——网关快回显先于
            // GATEWAY_ACKED 到达时乐观行还在 sending 态，下方「只清 delivered」去重清不掉它，
            // ack 随后把它翻成 delivered = 权威行+乐观行永久双气泡（服务端事件表实锤：
            // echo 13:20:23.917 < ack 13:20:24.029，用户可见「消息发送两次/回复两次」）。
            // 对位基准从幂等键放宽到正文（回显契约缺口 bridge 无法回填键）：同文多行按
            // FIFO 逐条配对，显示零差异；提升保留乐观行附件列（promoteLocalEcho 不触列）。
            val echoMatch = db.hubQueries.selectOptimisticIdemByContent(convId, d.content)
                .executeAsOneOrNull()?.idempotencyKey
            if (echoMatch != null) {
                db.hubQueries.promoteLocalEcho(
                    messageId = d.messageId,
                    content = d.content,
                    seq = seq,
                    commandId = d.commandId,
                    ts = envelope.ts,
                    idempotencyKey = echoMatch,
                )
                // 清残留的已 DELIVERED 乐观行（同文多行交错场景：旧行已 delivered、新行
                // sending 被本回显提升——promote 不清旁行，兜底扫一遍防双气泡）。
                db.hubQueries.deleteDeliveredOptimisticExcept(convId, d.messageId)
                db.hubQueries.touchConversationPreview(
                    preview = d.content.take(PREVIEW_MAX),
                    seq = seq,
                    lastActiveAt = envelope.ts,
                    conversationId = convId,
                )
                return
            }
        }
        // v9.1 附件兜底（2026-11-10 真机 418 修复轮）：hub 侧 artifacts.message_id 绑定修复
        // 之前，网关回显 user 行的事件富化恒无附件（孤儿附件行按 message_id 聚合查不到）——
        // 权威建行直接落空清单即「乐观行带图 → 回声落库图消失」。服务端空清单时取同会话
        // 乐观行（seq=Long.MAX 哨兵）的上传引用兜底落列；服务端非空 = 权威覆盖（幂等，
        // hub 修复上线后服务端清单恒非空，本查询自然短路）。正文等值优先、其次 ts 最新
        //（多图连发正文可区分时精确对位；纯图连发空正文取最新，已知边角见 Hub.sq 查询注）。
        val carriedAttachments = if (isUser && attachments.isEmpty()) {
            decodeAttachments(
                db.hubQueries.selectEchoCarryAttachments(convId, d.content).executeAsOneOrNull(),
            )
        } else {
            emptyList()
        }
        db.hubQueries.upsertMessage(
            messageId = d.messageId,
            conversationId = convId,
            seq = seq,
            role = d.role,
            content = d.content,
            state = STATE_FINAL,
            reason = null,
            uiState = if (isUser) UI_DELIVERED else null,
            commandId = d.commandId,
            idempotencyKey = d.idempotencyKey,
            ts = envelope.ts,
            // v9：事件路径附件落列；promoteLocalEcho 分支不触列，本地乐观行附件保留。
            // v9.1：服务端空清单 + 本地乐观行带图 → 以乐观行引用兜底（回声后图片不消失）。
            attachments = encodeAttachments(carriedAttachments.ifEmpty { attachments }),
        )
        if (isUser) {
            // 发送方乐观行翻转（05 §3.9 义务 4）：幂等键命中的本地行 sending → delivered
            if (d.idempotencyKey != null) {
                db.hubQueries.setMessageUiStateByIdem(UI_DELIVERED, d.idempotencyKey)
            } else {
                // 回显不带幂等键（bridge 契约缺口：用户行 required commandId/idempotencyKey，
                // Gateway 载荷不携带、bridge 无法回填）——同会话在途乐观行已被本权威行取代，
                // 不清除即「已送达权威行 + seq=MAX 乐观行」双气泡并存（协议次序 ack→echo，
                // 此处仅清已过 DELIVERED 态的行；仍在途 SENDING 行不动）。
                db.hubQueries.deleteDeliveredOptimisticExcept(convId, d.messageId)
            }
        }
        db.hubQueries.touchConversationPreview(
            preview = d.content.take(PREVIEW_MAX),
            seq = seq,
            lastActiveAt = envelope.ts,
            conversationId = convId,
        )
        // 本地未读增量（05 §3.7 义务 3，与 Hub 同口径：当前化身 seq>readUpTo 的 assistant final 行；
        // role="" 合成行不计）。2026-11-13 假未读修复轮：增量改 countUnread 重算单源——旧盲目
        // +1 不带闭值过滤（assistant 空正文/「无回复」行，Hub.sq selectMessages 同规则隐藏），
        // 行在时间线不可见 → maxRenderedSeq 不推进 → 无 read.updated 回声 → 无重算自愈，
        // 假未读挂到重进会话（resetPagingState 重发同值游标 → 服务端无条件回声 → 重算清零）。
        // 重算天然幂等，顺带收敛历史已累积的虚高值。
        if (!isUser && d.role != ROLE_SYNTHETIC) {
            val readUpTo = db.hubQueries.selectReadCursor(convId).executeAsOneOrNull() ?: 0L
            if (seq > readUpTo) {
                db.hubQueries.setConversationUnread(
                    db.hubQueries.countUnread(convId, readUpTo).executeAsOne(),
                    convId,
                )
            }
        }
    }

    private fun onMessageReplaced(envelope: EventEnvelope) {
        val d = decode(DataMessageReplaced.serializer(), envelope.data) ?: return skip()
        val row = db.hubQueries.selectMessage(d.messageId).executeAsOneOrNull() ?: return skip()
        db.hubQueries.replaceMessageContent(d.content, d.messageId)
        db.hubQueries.setMessageState(STATE_FINAL, d.messageId)
    }

    private fun onMessageFailed(envelope: EventEnvelope) {
        val d = decode(DataMessageFailed.serializer(), envelope.data) ?: return skip()
        db.hubQueries.selectMessage(d.messageId).executeAsOneOrNull() ?: return skip()
        // reason 落库（v4，wp-5②）：载荷 reason = 脱敏 errorKind 闭集（06 §3.1.4），此前只翻
        // state 丢 reason——快照重建前失败行徽标无因。缺省载荷（未分类）写 NULL，不虚构。
        db.hubQueries.setMessageStateReason(STATE_FAILED, d.reason, d.messageId)
    }

    // ── run / session 域 ─────────────────────────────────────────────────────

    /**
     * run.* 事件：hasActiveRun 翻转 + 当前活跃 runId 捕获/清空（wp-8 Stop 按钮取值）。
     * run.started 只走自学习映射；终态按网关和运行 ID 精确回收。两跳归属只供通知。
     */
    private fun setRun(envelope: EventEnvelope, active: Boolean) {
        // v4（wp-5③）：捕获当前活跃 runId（wp-8 Stop 按钮 → REST #11 run.cancel 路径参数必带
        // runId，hub-api-v1.yaml:500-511）。信封 run 域必带 runId（06 §2.2）；防御性再读
        // data.runId（与 Hub 引擎 applyRun 同序）。终态一律置 NULL——hasActiveRun=0 的写路径
        // 不残留死 runId。
        val runId = envelope.runId?.takeIf { it.isNotBlank() } ?: dataRunId(envelope) ?: return skip()
        val key = envelope.gatewayId to runId
        val convId = if (active) {
            if (key in finishedRuns) return
            resolveConversation(envelope, null, allowTwoHop = false) ?: return
        } else {
            finishedRuns.add(key)
            if (finishedRuns.size > 512) finishedRuns.remove(finishedRuns.first())
            // 子任务阶段可展示在主卡，终态却可能没有该子任务的会话映射。
            db.hubQueries.deleteRunStatusByRunId(envelope.gatewayId, runId)
            // 快照先于映射、同 agent 多主会话时，精确 run 键优先于两跳猜测。
            // 未命中时只允许自学习键关闭旧服务端未带 runId 的活跃行。
            db.hubQueries.selectConversationByActiveRun(envelope.gatewayId, runId).executeAsOneOrNull()
                ?: resolveConversation(envelope, null, allowTwoHop = false)?.takeIf { id ->
                    val row = db.hubQueries.selectConversation(id).executeAsOneOrNull()
                    row?.hasActiveRun == 1L && row.activeRunId == null
                } ?: return
        }
        db.hubQueries.setConversationActiveRun(
            hasActiveRun = if (active) 1L else 0L,
            activeRunId = if (active) runId else null,
            conversationId = convId,
        )
        if (!active) {
            // #3（2026-11-08）：排队释放——run 终态（hasActiveRun 1→0）= 阻塞 run 结束，
            // 该会话全部 queued 用户行（发送时 run 活跃而置 queued 的行，DefaultCommandClient
            // 乐观行落库口径）翻 delivered。促发回执（promote）、
            // ack（setMessageUiStateDeliveredByIdem）均不提前翻排队行。
            db.hubQueries.releaseQueuedRows(convId)
            // run 终态清除（v4）：失败/中止 run 无 message 终态事件可收敛其占位行（异锚身份），
            // 活跃 run 结束即清会话全部流式行——正常完成时占位行已被 created 清除，此处兜底
            // 防幽灵流式气泡；单活跃 run 模型下终态时刻不存在合法在途流。
            db.hubQueries.deleteStreamingRows(convId)
        }
    }

    /** run 域载荷 runId 兜底（信封缺省时；与 Hub 引擎 applyRun 的取序一致）。 */
    private fun dataRunId(envelope: EventEnvelope): String? =
        ((envelope.data as? JsonObject)?.get("runId") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    // ── tool / run.status 域（wp-15 v6：本地捕获，已知丢失面 06 §10.2——不补发不承诺完整） ──

    /** tool.started：建 running 行（同键重报不改状态，防重复投递把已完成调用翻回在途）。
     *  只认自学习映射（v7 分域）：channel/任务会话的工具活动不挂进主线卡「工作过程」。 */
    private fun onToolStarted(envelope: EventEnvelope) {
        val d = decode(DataToolEvent.serializer(), envelope.data) ?: return skip()
        val callKey = d.resolvedKey ?: return skip() // 无调用关联键无法串联三态，跳过（丢弃计数）
        val convId = resolveConversation(envelope, null, allowTwoHop = false, workActivityFallback = true)
        db.hubQueries.upsertToolStarted(
            gatewayId = envelope.gatewayId,
            runId = envelope.runId ?: return skip(), // tool 域信封必带 runId（06 §2.2）；缺即毒帧跳过
            toolCallKey = callKey,
            conversationId = convId,
            toolName = d.resolvedName,
            summary = toolSummary(envelope.data),
            firstTs = envelope.ts,
            lastTs = envelope.ts,
        )
        pruneToolEvents(convId)
    }

    /** tool.completed/failed：状态翻转；started 缺失（丢失面）时落终态行——计数不缺项，名称缺省 ''。 */
    private fun onToolFinished(envelope: EventEnvelope, status: String) {
        val d = decode(DataToolEvent.serializer(), envelope.data) ?: return skip()
        val callKey = d.resolvedKey ?: return skip()
        val convId = resolveConversation(envelope, null, allowTwoHop = false, workActivityFallback = true)
        db.hubQueries.upsertToolFinished(
            gatewayId = envelope.gatewayId,
            runId = envelope.runId ?: return skip(),
            toolCallKey = callKey,
            conversationId = convId,
            toolName = d.resolvedName,
            status = status,
            firstTs = envelope.ts,
            lastTs = envelope.ts,
        )
        pruneToolEvents(convId)
    }

    /** wp-15 可选项：run.status（Bridge chat status/aborted 变体）→ 每 run 最新阶段帧。
     *  只认自学习映射（v7 分域，同 tool.* 注释）；2026-11-07 起子 Agent 会话键回落归属主线卡
     *  （workActivityFallback，仅本域与 tool.*——消息域不经此）。 */
    private fun onRunStatus(envelope: EventEnvelope) {
        val d = decode(DataRunStatus.serializer(), envelope.data) ?: return skip()
        val runId = envelope.runId ?: dataRunId(envelope) ?: return skip()
        if ((envelope.gatewayId to runId) in finishedRuns) return
        val convId = resolveConversation(envelope, null, allowTwoHop = false, workActivityFallback = true)
        db.hubQueries.upsertRunStatus(
            gatewayId = envelope.gatewayId,
            runId = runId,
            conversationId = convId,
            phase = d.phase ?: "",
            detail = runStatusDetail(d),
            ts = envelope.ts,
        )
    }

    /** run.status 附加说明（有界）：retry 重试 > aborted/错误说明 > stopReason；皆缺省 NULL。 */
    private fun runStatusDetail(d: DataRunStatus): String? {
        d.retry?.let { r ->
            if (r.attempt != null && r.maxAttempts != null) {
                return ("重试 ${r.attempt}/${r.maxAttempts}" + (r.reason?.let { "（$it）" } ?: "")).take(SUMMARY_MAX)
            }
        }
        d.errorMessage?.let { return it.take(SUMMARY_MAX) }
        d.stopReason?.let { return it.take(SUMMARY_MAX) }
        // 2026-11-07：Bridge 子 Agent 帧附加说明（'子 Agent 执行中'）——优先级低于重试/错误，
        // 高于无说明（retry/errorMessage 与它不会同时出现：子 Agent 帧是干净状态帧）。
        d.detail?.let { return it.take(SUMMARY_MAX) }
        return null
    }

    /**
     * tool 入参摘要（有界）：契约 inputSummary 字符串优先；Bridge 实际形状 args 对象在
     * 序列化后截断（呈现面非权威，截断不破坏正确性）。皆缺省 NULL（行可无摘要）。
     */
    private fun toolSummary(data: JsonElement): String? {
        val obj = runCatching { data.jsonObject }.getOrNull() ?: return null
        (obj["inputSummary"] as? JsonPrimitive)?.takeIf { it.isString }?.let { return it.content.take(SUMMARY_MAX) }
        val args = obj["args"] as? JsonObject ?: return null
        return args.toString().take(SUMMARY_MAX) // JsonElement.toString() 即 JSON 文本
    }

    /** 每会话累积上限（防无界增长）：只保留最近 TOOL_EVENTS_MAX_PER_CONV 行。 */
    private fun pruneToolEvents(convId: String?) {
        if (convId != null) db.hubQueries.pruneToolEvents(convId, TOOL_EVENTS_MAX_PER_CONV)
    }

    /**
     * session.created（v7 wp-4 两跳学习）：不建卡（卡片唯一来源 = 快照/列表校准铁律不变），且
     * 新会话的 conversationId 未知——未映射时按载荷 (sessionKey, agentId) 暂存 hubSessionAgents
     * 并即时尝试连结（卡片已在则本事件即通，未到则等 applyConversations/applySnapshot 连结），
     * 卡片由 R4 校准拉入。
     */
    private fun onSessionCreated(envelope: EventEnvelope) {
        val d = decode(DataSessionCreated.serializer(), envelope.data) ?: return // 静默忽略（非解析失败，不计 skip）
        val sk = envelope.sessionKey ?: d.sessionKey
        stageAndJoinSessionAgent(envelope.gatewayId, sk, d.agentId)
    }

    private fun onSessionUpdated(envelope: EventEnvelope) {
        val d = decode(DataSessionUpdated.serializer(), envelope.data) ?: return skip()
        // 身份更新只认自学习映射（v7 分域）：channel/任务会话的 label/化身不得写入
        // 主线卡。未映射 → 暂存 + 尝试连结（两跳行只供 run 终态/审批归属面，身份更新仍 skip）。
        val convId = resolveConversation(envelope, null, allowTwoHop = false)
        if (convId == null) {
            val sk = envelope.sessionKey ?: d.sessionKey
            stageAndJoinSessionAgent(envelope.gatewayId, sk, d.agentId)
            return skip()
        }
        val existing = db.hubQueries.selectConversation(convId).executeAsOneOrNull() ?: return skip()
        // 化身更替（05 §3.10）：revision 持久基准（列，-1=未知/快照行）——基准未知时只记录不重置；
        // 已知且变化 = 更替：旧代次消息封存移出、seq 从 1 重计、未读清零、readCursor 重置。
        // 载荷缺 revision（桥现网形状，2026-11-06 容缺）= 不变更，不得与既有基准比较。
        val prior = existing.lifecycleRevision
        if (prior >= 0 && d.lifecycleRevision != null && prior != d.lifecycleRevision) {
            db.hubQueries.deleteMessagesByConversation(convId)
            db.hubQueries.deleteReadCursor(convId)
            db.hubQueries.resetConversationIncarnation(convId)
            // wp-15（v6）：化身更替与消息同口径——旧代次工具活动/阶段帧一并封存移出
            db.hubQueries.deleteToolEventsByConversation(convId)
            db.hubQueries.deleteRunStatusByConversation(convId)
        }
        // 与 Hub applySessionUpsert 同口径：roster 是瞬时采样，指令可能只有 true 没有
        // 对应 run，重连时 false 也可能早于真正的终态。仅 run 生命周期及快照/校准写运行态。
        db.hubQueries.updateConversationIdentity(
            label = d.label,
            revision = d.lifecycleRevision,
            conversationId = convId,
        )
    }

    /**
     * session.removed（v7 wp-4 调整）：暂存行无条件清（session 已移除，两跳暂存失效）；
     * 级联删卡**只对自学习行**——两跳连结行属于同 agent 的其它会话（channel/任务），若跟随删卡
     * 会把主线卡连带误删（TG 会话删除 = 主线卡消失）。两跳行此处清映射、卡片保留（卡片唯一来源
     * = 快照/校准，由服务端聚合口径收敛）。
     */
    private fun onSessionRemoved(envelope: EventEnvelope) {
        val d = decode(DataSessionRemoved.serializer(), envelope.data) ?: return skip()
        val g = envelope.gatewayId
        val sk = d.sessionKey.ifEmpty { envelope.sessionKey } ?: return skip()
        db.hubQueries.deleteSessionAgent(g, sk)
        val key = db.hubQueries.selectConversationByKey(g, sk).executeAsOneOrNull()
            ?: return skip()
        if (key.twoHop == 1L) {
            db.hubQueries.deleteConvKey(g, sk)
            return skip()
        }
        val convId = key.conversationId
        db.hubQueries.deleteConversation(convId)
        db.hubQueries.deleteMessagesByConversation(convId)
        db.hubQueries.deleteReadCursor(convId)
        db.hubQueries.deleteToolEventsByConversation(convId)
        db.hubQueries.deleteRunStatusByConversation(convId)
        db.hubQueries.deleteConvKey(g, sk)
    }

    // ── approval / command / read 域 ─────────────────────────────────────────

    /** approval.requested：允许两跳归属（v7 分域）——他端/channel run 的审批具行动性，
     *  归属到主线卡后通知/审批卡可带会话名且能按会话静音。 */
    private fun onApprovalRequested(envelope: EventEnvelope) {
        val d = decode(DataApprovalRequested.serializer(), envelope.data) ?: return skip()
        val convId = resolveConversation(envelope, null, allowTwoHop = true)
        db.hubQueries.upsertApproval(
            approvalId = d.approvalId,
            runId = d.runId,
            conversationId = convId,
            toolName = d.toolName,
            payloadSummary = d.payloadSummary,
            status = "pending",
            decidedBy = null,
            updatedAt = envelope.ts,
        )
    }

    private fun onApprovalResolved(envelope: EventEnvelope) {
        val d = decode(DataApprovalResolved.serializer(), envelope.data) ?: return skip()
        db.hubQueries.setApprovalStatus(d.decision, d.decidedBy, envelope.ts, d.approvalId)
    }

    private fun onCommandAcked(envelope: EventEnvelope) {
        val d = decode(DataCommandAcked.serializer(), envelope.data) ?: return skip()
        db.hubQueries.updateCommandState(d.status, null, envelope.ts, d.idempotencyKey)
        db.hubQueries.updateCommandId(d.commandId, envelope.ts, d.idempotencyKey)
        // 发送行 UI 翻转（2026-11-06 UX 轮 #6 修正）：此前任何 ack（含 PERSISTED/DELIVERING）
        // 一律翻 delivered——乐观行发出毫秒级即呈 ✓，「发送中」徽标从未可见；网关迟后报失败
        // （实测 chat 启动超时 ~15s，PERSISTED→DELIVERING→FAILED trigger=gateway）即成
        // 「✓ 又发送失败」观感。改为仅在网关确认后翻已投递：PERSISTED/DELIVERING 保持
        // sending（发送中徽标可见窗口），GATEWAY_ACKED/COMPLETED → delivered；COMPLETED
        // 语义仍由 message.created 权威内容收敛（此处只做保底）。
        // #3（2026-11-08）：delivered 翻转走 queued 豁免版——网关把命令收进队列
        // （GATEWAY_ACKED）≠ 排队释放，消息级 queued 行保持排队徽标直至 run 终态释放。
        when (d.status) {
            "GATEWAY_ACKED", "COMPLETED" ->
                db.hubQueries.setMessageUiStateDeliveredByIdem(d.idempotencyKey)
            else -> Unit
        }
        learnMappingFromCommand(envelope, d.idempotencyKey)
        noteTerminalTransition(d.status) // FLOW-4：终态行节流剪枝（四终态才计数，先学习后剪枝保映射消费序）
    }

    private fun onCommandFailed(envelope: EventEnvelope) {
        val d = decode(DataCommandFailed.serializer(), envelope.data) ?: return skip()
        db.hubQueries.updateCommandState(d.status, d.errorCode, envelope.ts, d.idempotencyKey)
        if (d.status == "FAILED") {
            db.hubQueries.setMessageUiStateByIdem(UI_FAILED, d.idempotencyKey)
        }
        learnMappingFromCommand(envelope, d.idempotencyKey)
        noteTerminalTransition(d.status) // FLOW-4：同 acked 口径
    }

    private fun onReadUpdated(envelope: EventEnvelope) {
        val d = decode(DataReadUpdated.serializer(), envelope.data) ?: return skip()
        // conversationId 直接可路由（read 域载荷自携带），无需映射
        db.hubQueries.selectConversation(d.conversationId).executeAsOneOrNull() ?: return skip()
        db.hubQueries.upsertReadCursor(d.conversationId, d.readUpTo) // INV-7 取 max
        val unread = db.hubQueries.countUnread(d.conversationId, d.readUpTo).executeAsOne()
        db.hubQueries.setConversationUnread(unread, d.conversationId)
    }

    // ── 内部 ─────────────────────────────────────────────────────────────────

    /**
     * 事件 → 卡片路由 + 映射学习：
     * ① hubConvKeys 直查（[allowTwoHop]=false 时两跳连结行不参与路由——分域消费，见类注释）；
     * ② 自发送回执链——message.created 的 idempotencyKey 在本地命令队列（或乐观行）中携带
     * conversationId，学习后写映射（自学习即翻回 twoHop=0）；③ 仍无 → null（skip，校准兜底）。
     */
    private fun resolveConversation(
        envelope: EventEnvelope,
        idempotencyKey: String?,
        allowTwoHop: Boolean,
        workActivityFallback: Boolean = false,
    ): String? {
        val sk = envelope.sessionKey ?: return null
        val g = envelope.gatewayId
        db.hubQueries.selectConversationByKey(g, sk).executeAsOneOrNull()?.let { row ->
            if (allowTwoHop || row.twoHop == 0L) return row.conversationId
        }
        if (idempotencyKey != null) {
            db.hubQueries.selectCommandByKey(idempotencyKey).executeAsOneOrNull()?.conversationId
                ?.let { convId ->
                    db.hubQueries.upsertConvKey(g, sk, convId)
                    return convId
                }
            db.hubQueries.selectMessageByIdem(idempotencyKey).executeAsOneOrNull()?.conversationId
                ?.let { convId ->
                    db.hubQueries.upsertConvKey(g, sk, convId)
                    return convId
                }
        }
        if (workActivityFallback) {
            // 2026-11-07 x总拍板（子 Agent 执行中提示）：子 Agent 会话键（agent:<id>:subagent:*）
            // 的工作过程事件（tool.*/run.status 二域）归属到同 agent 主线卡——主卡工作条可见
            // 「任务在子 Agent 上进行」（配 Bridge detail='子 Agent 执行中'）。仅呈现级归属：
            // 不落 conv key 行（键不建卡）、消息域不经此（子 Agent 转录不污染主线卡时间线）。
            val parts = sk.split(':')
            if (parts.size >= 4 && parts[0] == "agent" && parts[2] == "subagent") {
                val mainKey = "agent:${parts[1]}:main"
                db.hubQueries.selectConversationByKey(g, mainKey).executeAsOneOrNull()
                    ?.takeIf { it.twoHop == 0L }
                    ?.let { return it.conversationId }
            }
        }
        return null
    }

    /**
     * v7 wp-4 两跳学习入口：未映射的 session 域载荷 (sessionKey, agentId) 暂存 hubSessionAgents，
     * 并即时尝试连结（同 (gatewayId, agentId) 卡片已在 → 映射立即可路由；未到则等
     * applyConversations/applySnapshot 连结）。
     */
    private fun stageAndJoinSessionAgent(gatewayId: String, sessionKey: String, agentId: String) {
        if (sessionKey.isEmpty() || agentId.isEmpty()) return
        db.hubQueries.upsertSessionAgent(gatewayId, sessionKey, agentId)
        db.hubQueries.selectConversationIdByAgent(gatewayId, agentId).executeAsOneOrNull()?.let { convId ->
            db.hubQueries.upsertConvKeyTwoHop(gatewayId, sessionKey, convId)
        }
    }

    /** 快照/校准卡行到位后的两跳批量连结（每张卡收编其同 (gatewayId, agentId) 暂存行）。 */
    private fun joinStagedSessionAgents(rows: List<ConversationRow>) {
        rows.map { it.gatewayId to it.agentId }.distinct().forEach { (gatewayId, agentId) ->
            val current = db.hubQueries.selectConversationIdByAgent(gatewayId, agentId).executeAsOneOrNull()
                ?: return@forEach
            db.hubQueries.selectSessionAgentsByCard(gatewayId, agentId).executeAsList().forEach { staged ->
                db.hubQueries.upsertConvKeyTwoHop(staged.gatewayId, staged.sessionKey, current)
            }
        }
    }

    /** 自命令 ack 的映射学习（通道②）：信封 (gatewayId, sessionKey) + 队列条目 conversationId。 */
    private fun learnMappingFromCommand(envelope: EventEnvelope, idempotencyKey: String) {
        val sk = envelope.sessionKey ?: return
        val convId = db.hubQueries.selectCommandByKey(idempotencyKey).executeAsOneOrNull()?.conversationId ?: return
        db.hubQueries.upsertConvKey(envelope.gatewayId, sk, convId)
    }

    /**
     * FLOW-4 债清偿（2026-11-22）：终态转移节流计数——每 32 次四终态转移跑一次
     * [pruneAgedTerminalCommands]。高频 read.mark 每条新消息渲染即推进一行终态
     * （DefaultCommandClient.markRead 每次新幂等键 INSERT），不宜每次终态都跑全表 DELETE；
     * 节流把摊还成本压平。DefaultCommandClient.submit 直写 FAILED（确定性拒绝，不经事件流）
     * 不计数——该行由下一次节流点/启动兜底顺带清掉（年龄剪枝对时点不敏感）。
     */
    private fun noteTerminalTransition(status: String) {
        if (status !in COMMAND_TERMINAL_STATES) return
        terminalTransitions += 1
        if (terminalTransitions % PRUNE_EVERY_TERMINAL_TRANSITIONS != 0L) return
        pruneAgedTerminalCommands()
    }

    /**
     * FLOW-4 债清偿（2026-11-22）：hubCommands 终态行年龄剪枝——删除 createdAt 早于 7 天保留窗的
     * 四终态行（CommandState.isTerminal 同名单，见 [COMMAND_TERMINAL_STATES]；此前终态行唯一
     * 出口 wipeLocalData 全表清空）。createdAt 为 epoch 毫秒数字串（唯一写入口径
     * DefaultCommandClient.nowText；updatedAt 会被事件路径覆写成 ISO 串，不可作数值判据），定长
     * 字串典序比较即数值序（13 位覆盖 2001→2286）。保留窗依据：message.send 终态行的
     * conversationId 供映射学习链（resolveConversation② selectCommandByKey）消费，响应映射发生在
     * 分钟级，7 天窗后无消费场景——message.send 终态同在被剪范围，窗口即其保留语义；仅剪终态行，
     * 非终态条目（retryUnfinished 与探针消费面）不受影响。internal = 启动兜底调用点
     * DefaultHubClient.start 尾部直调（nowMs 缺省真实钟；desktopTest 固定钟注入）。
     */
    internal fun pruneAgedTerminalCommands(nowMs: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()) {
        db.hubQueries.pruneTerminalCommandsBefore((nowMs - COMMAND_PRUNE_RETENTION_MS).toString())
    }

    private fun <T> decode(serializer: KSerializer<T>, data: JsonElement): T? =
        runCatching { json.decodeFromJsonElement(serializer, data.jsonObject) }.getOrNull()

    private fun skip() {
        stats.eventsSkipped++
    }

    companion object {
        internal const val STATE_FINAL = "final"
        internal const val STATE_STREAMING = "streaming"
        internal const val STATE_FAILED = "failed"
        internal const val UI_DELIVERED = "delivered"
        internal const val UI_FAILED = "failed"
        internal const val ROLE_SYNTHETIC = ""
        internal const val PREVIEW_MAX = 120

        /** wp-15：tool 入参摘要/run.status 说明的有界截断（呈现面非权威，与审批摘要同纪律）。 */
        internal const val SUMMARY_MAX = 300

        /** wp-15：每会话工具活动累积上限（「工作过程」披露条呈现的是近期工作，非全量账本）。 */
        internal const val TOOL_EVENTS_MAX_PER_CONV: Long = 200

        /** FLOW-4：hubCommands 终态剪枝保留窗 7 天（依据见 [DefaultEventProjector.pruneAgedTerminalCommands] 注）。 */
        private const val COMMAND_PRUNE_RETENTION_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** FLOW-4：终态转移节流步长（每 N 次终态转移跑一次剪枝，见 [DefaultEventProjector.noteTerminalTransition] 注）。 */
        private const val PRUNE_EVERY_TERMINAL_TRANSITIONS: Long = 32

        /** FLOW-4：四终态名单（= CommandState.isTerminal 闭集；Hub.sq 剪枝/非终态查询字面量同源）。 */
        private val COMMAND_TERMINAL_STATES = setOf("COMPLETED", "FAILED", "CANCELLED", "INDETERMINATE")

        private val ListSerializerAgentRef =
            kotlinx.serialization.builtins.ListSerializer(AgentRef.serializer())
    }
}
