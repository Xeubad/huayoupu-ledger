package net.ankio.ledger.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.LedgerApp
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 会话持久化、中断恢复与对话授权边界。 */
@RunWith(AndroidJUnit4::class)
class AssistantSessionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as LedgerApp
    private lateinit var store: AssistantSessionStore
    private val created = mutableListOf<String>()

    @Before fun setUp() {
        store = AssistantSessionStore(context)
        // 记下已有会话，结束后只清理本次新建的。
        store.sessions().forEach { created += it.getString("id") }
    }

    @After fun tearDown() {
        val keep = created.toSet()
        store.sessions().forEach { if (it.getString("id") !in keep) store.delete(it.getString("id")) }
    }

    @Test fun turnLifecycleAndRecovery() {
        val session = store.create()
        val id = session.getString("id")
        val index = store.startTurn(id, "这个月外卖花了多少")
        assertEquals(0, index)
        // 运行中未完成，重启后应恢复为已中断。
        store.recoverInterrupted()
        val recovered = store.load(id)!!
        val turn = recovered.getJSONArray("turns").getJSONObject(0)
        assertEquals("interrupted", turn.getString("state"))
        // 标题取首条问题，便于识别会话。
        assertEquals("这个月外卖花了多少", recovered.getString("title"))

        store.finishTurn(id, 0, JSONObject()
            .put("question", "这个月外卖花了多少").put("state", "completed").put("status", "ok")
            .put("cards", org.json.JSONArray()).put("createdAt", System.currentTimeMillis()))
        assertEquals("completed", store.load(id)!!.getJSONArray("turns").getJSONObject(0).getString("state"))
    }

    /** 手动改名覆盖自动标题，并同步出现在会话列表里。 */
    @Test fun renameReplacesAutoTitle() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "这个月外卖花了多少")
        assertTrue(store.rename(id, "外卖排查"))
        assertEquals("外卖排查", store.load(id)!!.getString("title"))
        assertEquals("外卖排查", store.sessions().first { it.getString("id") == id }.getString("title"))
        // 标题按抽屉宽度截断，未知会话不新增文件。
        assertTrue(store.rename(id, "长".repeat(40)))
        assertEquals(24, store.load(id)!!.getString("title").length)
        assertFalse(store.rename("missing-id", "x"))
    }

    @Test fun deleteRemovesSessionFile() {
        val session = store.create()
        val id = session.getString("id")
        store.startTurn(id, "hello")
        store.delete(id)
        assertNull(store.load(id))
        assertFalse(store.sessions().any { it.getString("id") == id })
    }

    @Test fun clearRemovesEverything() {
        val session = store.create()
        store.startTurn(session.getString("id"), "hello")
        store.clear()
        assertTrue(store.sessions().isEmpty())
        created.clear()
    }

    /** 旧版本或不认识的会话文件按不存在处理，不误读半份结构。 */
    @Test fun unknownVersionIsIgnored() {
        val session = store.create()
        val id = session.getString("id")
        val file = java.io.File(java.io.File(context.filesDir, "assistant"), "$id.json")
        file.writeText(JSONObject(session.toString()).put("version", 99).toString())
        // 新实例没有缓存，才真正读到磁盘上的旧版本文件。
        assertNull(AssistantSessionStore(context).load(id))
        file.delete()
    }

    /** 未授权时不得发送；地址变更后原授权失效。 */
    @Test fun consentIsBoundToDestination() {
        val vision = app.visionSettings
        val assistant = AssistantSettings(context)
        val savedVision = vision.config()
        val savedAssistant = assistant.config()
        try {
            vision.save(true, true, "custom", "https://old.example/v1", "vision-model", 0, "test-key")
            assistant.save(enabled = true, chatConsent = true, model = "text-model", baseUrl = "https://old.example/v1")
            assertTrue(assistant.allows(vision))

            // 换地址后必须重新授权，旧同意不延续到新目的地。
            vision.save(true, true, "custom", "https://new.example/v1", "vision-model", 0, null)
            assertFalse(assistant.allows(vision))

            // 未同意时即使配置完整也不能发送。
            assistant.save(enabled = true, chatConsent = false, model = "text-model", baseUrl = "https://new.example/v1")
            assertFalse(assistant.allows(vision))
        } finally {
            vision.save(savedVision.enabled, savedVision.consent, savedVision.provider, savedVision.baseUrl,
                savedVision.model, savedVision.retries, null)
            if (!savedVision.hasApiKey) vision.clearApiKey()
            assistant.save(savedAssistant.enabled, savedAssistant.chatConsent, savedAssistant.model, savedAssistant.consentBaseUrl)
        }
    }

    /** 未授权时 ask 直接返回错误，不会构造任何出站请求。 */
    @Test fun askRejectedWithoutConsent() {
        val assistant = AssistantSettings(context)
        val saved = assistant.config()
        try {
            assistant.save(false, false, "text-model", "")
            val session = store.create()
            val error = app.assistant.ask(session.getString("id"), "这个月花了多少")
            assertNotNull(error)
            assertTrue(error!!.contains("开启账本助手"))
        } finally {
            assistant.save(saved.enabled, saved.chatConsent, saved.model, saved.consentBaseUrl)
        }
    }
}
