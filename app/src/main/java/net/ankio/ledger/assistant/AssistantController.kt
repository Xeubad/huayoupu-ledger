package net.ankio.ledger.assistant

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.ledger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 助手在本机的唯一运行入口：全应用同时最多一轮，
 * 负责授权检查、历史裁剪、卡片收集与轮次落盘。
 */
class AssistantController(private val app: LedgerApp) {
    val settings by lazy { AssistantSettings(app) }
    val sessions by lazy { AssistantSessionStore(app) }
    private val query by lazy { AssistantQueryService(app.store) }
    // 测试可替换为假传输。
    @Volatile var transport: AssistantTransport = HttpAssistantTransport()

    @Volatile private var job: Job? = null
    @Volatile var runningSession: String? = null
        private set

    val isRunning: Boolean get() = job?.isActive == true

    fun cancel() {
        job?.cancel()
        job = null
        runningSession = null
        app.changed()
    }

    /** 启动一轮；返回错误文案表示未能开始。[selection] 用于澄清后继续原查询。 */
    @Synchronized fun ask(sessionId: String, question: String, selection: JSONObject? = null): String? {
        val text = question.trim()
        if (text.isEmpty()) return "请输入问题"
        if (text.length > MAX_QUESTION) return "问题过长"
        if (isRunning) return "正在查询，请稍候"
        val shared = app.visionSettings
        if (!settings.allows(shared)) return "请先在设置中开启账本助手并同意发送对话"
        val config = settings.config()
        val service = shared.config()
        val apiKey = shared.apiKey() ?: return "API Key 无法读取，请重新填写"
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val index = sessions.startTurn(sessionId, text)
        if (index < 0) return "会话不存在"

        // 追问继承：取最近一轮已完成查询的条件，条件只在本地使用。
        val previous = lastCarry(session)
        val history = history(session)
        // 模型可能连着查好几个工具；同类卡片只留最后一张，并限制总数，避免一次回答堆满屏幕。
        val collected = mutableListOf<JSONObject>()
        // 本轮用于作答的查询条件，独立于卡片保存：明细不出卡时追问仍能继承。
        var carry: JSONObject? = null
        // 条件有多个匹配时记下候选，页面据此渲染澄清卡。
        var choice: JSONObject? = null
        // 增量文本累积在内存里，按固定间隔落盘，避免每个字都重写整份会话。
        val streamed = StringBuilder()
        var lastWrite = 0L
        runningSession = sessionId
        job = app.scope.launch {
            val result = try {
                AssistantRuntime(query, transport).run(
                    baseUrl = service.baseUrl,
                    apiKey = apiKey,
                    model = config.model,
                    question = text,
                    history = history,
                    previous = previous,
                    selection = selection,
                    onCard = { card ->
                        val key = card.optString("kind") + ":" + card.optString("groupBy", "")
                        collected.removeAll { it.optString("kind") + ":" + it.optString("groupBy", "") == key }
                        collected += card
                        if (collected.size > MAX_CARDS) collected.removeAt(0)
                        // 卡片的数字本地就能算出来，不必等解释文本写完再显示。
                        sessions.cardsTurn(sessionId, index, JSONArray(collected.toList()))
                        app.changed()
                    },
                    onText = { delta ->
                        streamed.append(delta)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastWrite >= STREAM_WRITE_MS) {
                            lastWrite = now
                            sessions.streamTurn(sessionId, index, streamed.toString())
                            app.changed()
                        }
                    },
                    onCarry = { latest -> carry = latest },
                    onChoice = { latest -> choice = latest },
                )
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                // 总预算超时也走失败态，否则轮次会一直停在运行中。
                AssistantResult(status = "failed", error = "模型服务响应超时，请重试", detail = "Timeout")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                // 原始异常只进日志，页面只看到按类型翻译过的文案，避免暴露传输层术语。
                android.util.Log.w("Assistant", "查询失败: ${error.javaClass.simpleName}", error)
                AssistantResult(status = "failed", error = failureText(error), detail = diagnostic(error))
            }
            val state = when {
                result.status == "failed" -> "failed"
                else -> "completed"
            }
            sessions.finishTurn(sessionId, index, JSONObject()
                .put("question", text)
                .put("state", state)
                .put("status", result.status)
                .put("cards", JSONArray(collected.toList()))
                // 追问条件跟着轮次保存，明细不出卡时也能继承。
                .put("carry", carry ?: JSONObject.NULL)
                // 澄清候选跟着轮次保存，页面刷新后仍能点选。
                .put("choice", choice ?: JSONObject.NULL)
                .put("explanation", result.explanation)
                .put("error", result.error)
                .put("errorDetail", result.detail)
                .put("createdAt", System.currentTimeMillis()))
            runningSession = null
            job = null
            app.changed()
        }
        app.changed()
        return null
    }

    fun reportRecords(detail: JSONObject, category: String?, beforeAt: Long, beforeId: Long): JSONObject =
        query.reportRecords(detail, category, beforeAt, beforeId)

    /** 用户在澄清卡上点了候选：用原问句加选定条件重跑一轮。 */
    fun choose(sessionId: String, field: String, value: String): String? {
        if (field !in setOf("merchant", "account")) return "不支持的澄清字段"
        val session = sessions.load(sessionId) ?: return "会话不存在"
        val turns = session.optJSONArray("turns") ?: return "没有可澄清的问题"
        val question = (turns.length() - 1 downTo 0).asSequence()
            .mapNotNull { turns.optJSONObject(it) }
            .firstOrNull { it.optJSONObject("choice") != null }
            ?.optString("question")?.takeIf { it.isNotBlank() }
            ?: return "没有可澄清的问题"
        return ask(sessionId, question, JSONObject().put("filters", JSONObject().put(field, value)))
    }

    /** 取消后本轮标记为已中断，晚到结果不会写回。 */
    fun interrupt(sessionId: String) {
        val session = sessions.load(sessionId) ?: return
        val turns = session.optJSONArray("turns") ?: return
        if (turns.length() == 0) return
        val last = turns.optJSONObject(turns.length() - 1) ?: return
        if (last.optString("state") != "running") return
        sessions.finishTurn(sessionId, turns.length() - 1, JSONObject(last.toString()).put("state", "interrupted"))
    }

    /** 把底层异常翻译成用户能照着处理的一句话；细节仍只进日志。 */
    private fun failureText(error: Exception): String = when (error) {
        is AssistantHttpException -> when (error.code) {
            401, 403 -> "模型服务拒绝访问，请检查 API Key"
            404 -> "服务地址或模型名不对，请到 AI 设置中核对"
            408 -> "模型服务响应超时，请重试"
            429 -> "模型服务请求太频繁，稍后再试"
            in 500..599 -> "模型服务暂时不可用，稍后再试"
            else -> "模型服务返回错误（HTTP ${error.code}）"
        }
        is AssistantServiceException -> "模型服务返回错误：${error.message?.take(60) ?: ""}"
        is AssistantProtocolException -> "返回内容无法识别，请检查 API 地址是否以 /v1 结尾"
        is com.google.adk.kt.agents.LlmCallsLimitExceededException ->
            "查询步骤太多，没能给出结论，换个更具体的问法试试"
        is java.net.SocketTimeoutException -> "模型服务响应超时，请重试"
        is java.net.UnknownHostException, is java.net.ConnectException -> "网络不通，请检查网络或服务地址"
        is java.io.IOException -> "网络连接中断，请重试"
        else -> "查询中断，请重试"
    }

    /** 诊断码：异常类名加上项目内的第一个栈帧，页面一屏就能看全。 */
    private fun diagnostic(error: Exception): String {
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("net.ankio") }
            ?: error.stackTrace.firstOrNull()
        val at = frame?.let { "${it.fileName ?: it.className}:${it.lineNumber}" }.orEmpty()
        return (error.javaClass.simpleName + if (at.isBlank()) "" else " @ $at").take(80)
    }

    /** 可回放上下文：只保留问句与受控状态。 */
    private fun history(session: JSONObject): List<Pair<String, String>> {
        val turns = session.optJSONArray("turns") ?: return emptyList()
        return (0 until turns.length()).mapNotNull { i ->
            val turn = turns.optJSONObject(i) ?: return@mapNotNull null
            if (turn.optString("state") != "completed") return@mapNotNull null
            turn.optString("question").takeIf { it.isNotBlank() }?.let { it to turn.optString("status", "ok") }
        }
    }

    /** 最近一轮保存的继承条件；旧会话没有该字段时回退到卡片里的 carry。 */
    private fun lastCarry(session: JSONObject): JSONObject? {
        val turns = session.optJSONArray("turns") ?: return null
        for (i in turns.length() - 1 downTo 0) {
            val turn = turns.optJSONObject(i) ?: continue
            if (turn.optString("state") != "completed") continue
            turn.optJSONObject("carry")?.let { return it }
            val cards = turn.optJSONArray("cards") ?: continue
            val card = cards.optJSONObject(cards.length() - 1) ?: continue
            card.optJSONObject("detail")?.optJSONObject("carry")?.let { return it }
        }
        return null
    }

    private companion object {
        const val MAX_QUESTION = 500
        // 一轮最多展示两张卡：通常对应「总览 + 明细维度」，再多就变成报表。
        const val MAX_CARDS = 2
        // 约 4 次/秒，页面轮询周期比它稍长，肉眼看到的是连续添字。
        const val STREAM_WRITE_MS = 250L
    }
}
