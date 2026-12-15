package net.ankio.ledger

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.capture.ResultCardView
import net.ankio.ledger.capture.ResultPopupConfig
import net.ankio.ledger.capture.ResultPopupPreferences
import net.ankio.ledger.capture.ResultSize
import net.ankio.ledger.capture.ResultStyle
import net.ankio.ledger.capture.ResultTemplate
import net.ankio.ledger.ui.MainActivity
import net.ankio.ledger.ui.PopupEditor
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PopupEditorTest {
    private val defaults = ResultPopupConfig.defaults()
    private val edited = ResultPopupConfig(
        ResultTemplate.B,
        ResultStyle(ResultSize.SMALL, 60, 14, 8, 3),
        ResultStyle(ResultSize.LARGE, 81, 18, 19, 9),
        ResultStyle(ResultSize.LARGE, 100, 22, 32, 15),
    )

    private fun scenario(): ActivityScenario<MainActivity> {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        requireDeviceQaTarget(target)
        check(!target.ledger.channels.captureEnabled()) { "仅允许在采集关闭的 deviceqa 中启动" }
        return ActivityScenario.launch(MainActivity::class.java)
    }

    private fun MainActivity.control(name: String): View =
        requireNotNull(pageHost.findViewWithTag<View>("popup-$name")) { name }

    private fun MainActivity.edit(template: ResultTemplate, style: ResultStyle) {
        control("template-$template").performClick()
        control("size-${style.size}").performClick()
        setSliders(style)
    }

    private fun MainActivity.setSliders(style: ResultStyle) {
        (control("width") as SeekBar).progress = style.widthPercent
        (control("text") as SeekBar).progress = style.textSp
        (control("radius") as SeekBar).progress = style.radiusDp
        (control("duration") as SeekBar).progress = style.durationSeconds
    }

    @Test fun savesAllFifteenValuesTogetherAndResetsOnlyCurrentDraft() {
        scenario().use { scenario ->
            val writes = mutableListOf<ResultPopupConfig>()
            scenario.onActivity { activity -> with(activity) {
                PopupEditor(this, defaults) { writes.add(it) }.show()
                for (template in ResultTemplate.entries) edit(template, edited.style(template))
                control("template-B").performClick()
                assertTrue(control("size-LARGE").isSelected)
                assertEquals(81, (control("width") as SeekBar).progress)
                assertTrue(writes.isEmpty())
                control("save").performClick()
                assertEquals(listOf(edited), writes)
                modelPage?.dismiss(false)
                PopupEditor(this, writes.single()) { writes.add(it) }.show()
                control("template-A").performClick()
                control("reset").performClick()
                assertEquals(70, (control("width") as SeekBar).progress)
                control("template-B").performClick()
                control("save").performClick()
                assertEquals(listOf(edited, edited.copy(a = defaults.a)), writes)
            } }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun failedSaveKeepsDraftAndCancelOrBackDoesNotWrite() {
        scenario().use { scenario ->
            scenario.onActivity { activity -> with(activity) {
                var attempts = 0
                PopupEditor(this, defaults) { attempts++; false }.show()
                edit(ResultTemplate.A, edited.a)
                control("save").performClick()
                assertEquals(View.VISIBLE, control("error").visibility)
                assertEquals(60, (control("width") as SeekBar).progress)
                control("cancel").performClick()
                assertTrue(modelPage?.isClosing != false)
                modelPage?.dismiss(false)
                PopupEditor(this, defaults) { attempts++; true }.show()
                assertTrue(control("template-B").isSelected)
                edit(ResultTemplate.C, edited.c)
                onBackPressed()
                assertTrue(modelPage?.isClosing != false)
                assertEquals(1, attempts)
            } }
        }
    }

    private class PopupContext(base: Context, file: String) : ContextWrapper(base) {
        init { requireDeviceQaTarget(base) }

        val calls = ConcurrentLinkedQueue<String>()
        val edits = AtomicInteger()
        val reads = AtomicInteger()
        val storage = base.getSharedPreferences(file, Context.MODE_PRIVATE)
        private val counted = object : SharedPreferences by storage {
            override fun getAll(): MutableMap<String, *> {
                reads.incrementAndGet()
                return storage.all.toMutableMap()
            }
            override fun edit(): SharedPreferences.Editor {
                edits.incrementAndGet()
                return storage.edit()
            }
        }
        private val windows by lazy {
            val system = requireNotNull(baseContext.getSystemService(WindowManager::class.java))
            object : WindowManager by system {
                override fun addView(view: View, params: ViewGroup.LayoutParams) {
                    calls.add("添加系统窗口")
                }
            }
        }

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name != "result_popup") calls.add("偏好 $name")
            return counted
        }

        // 防止试播从 Context.ledger 取得真实账本或学习仓库。
        override fun getApplicationContext(): Context = this
        override fun startActivity(intent: Intent) { calls.add("启动页面") }
        override fun startActivity(intent: Intent, options: Bundle?) = startActivity(intent)
        override fun startService(service: Intent): ComponentName? {
            calls.add("启动服务")
            return null
        }
        override fun startForegroundService(service: Intent) = startService(service)
        override fun getDatabasePath(name: String): java.io.File {
            calls.add("数据库")
            error("试播访问数据库")
        }
        override fun getSystemService(name: String): Any? {
            if (name == Context.WINDOW_SERVICE) return windows
            if (name == Context.MEDIA_PROJECTION_SERVICE || name == Context.CONNECTIVITY_SERVICE) {
                calls.add(name)
                return null
            }
            return super.getSystemService(name)
        }
    }

    @Test fun isolatedPreferencesReopenAllStylesAndRecoverOnlyInvalidField() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        fun isolated() = PopupContext(target, "qa_popup_roundtrip")
        val context = isolated()
        val expected = edited.copy(selected = ResultTemplate.C)
        assertTrue(runBlocking { ResultPopupPreferences(context).save(expected) })
        assertEquals(1, context.edits.get())
        assertEquals(expected, ResultPopupPreferences(isolated()).load())

        val damaged = JSONObject(requireNotNull(context.storage.getString("snapshot", null)))
        damaged.getJSONObject("B").put("textSp", 23)
        context.storage.edit(commit = true) { putString("snapshot", damaged.toString()) }
        val reopened = isolated()
        assertEquals(expected.copy(b = edited.b.copy(textSp = defaults.b.textSp)), ResultPopupPreferences(reopened).load())
        assertEquals(0, reopened.edits.get())
        assertEquals(damaged.toString(), reopened.storage.getString("snapshot", null))
    }

    private fun ActivityScenario<MainActivity>.prepare(file: String): PopupContext {
        lateinit var context: PopupContext
        onActivity { activity ->
            context = PopupContext(activity, file)
            activity.popupContext = context
        }
        assertTrue(runBlocking { ResultPopupPreferences(context).save(defaults) })
        WebUiProbe(this).apply {
            ready()
            run("go('settings')")
        }
        return context
    }

    private fun ActivityScenario<MainActivity>.openEntry(name: String) {
        val web = WebUiProbe(this)
        val button = "document.getElementById('popup-$name-entry')"
        web.await("$button && $button.offsetHeight > 0 && !$button.disabled")
        web.run("$button.scrollIntoView({block:'center',behavior:'instant'})")
        val center = """(() => {
            const el = $button, rect = el.getBoundingClientRect();
            const x = rect.left + rect.width / 2, y = rect.top + rect.height / 2;
            return el.contains(document.elementFromPoint(x,y)) && {x, y, width: innerWidth};
        })()""".trimIndent()
        web.await(center)
        nextFrame()
        val position = JSONObject(web.value(center))
        val point = Point()
        onActivity { activity ->
            val view = activity.webView
            val scale = view.width / position.getDouble("width")
            val x = (position.getDouble("x") * scale).toInt()
            val y = (position.getDouble("y") * scale).toInt()
            val visible = Rect()
            assertTrue(name, view.hasWindowFocus() && view.getLocalVisibleRect(visible) && visible.contains(x, y))
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            point.set(origin[0] + x, origin[1] + y)
        }
        touch(point)
        val tag = if (name == "editor") "popup-editor-page" else "popup-preview"
        awaitUi(tag) {
            val page = pageHost.findViewWithTag<View>(tag)
            page != null && page.isLaidOut && page.isShown && page.alpha == 1f && page.clipBounds == null
        }
    }

    private fun ActivityScenario<MainActivity>.awaitUi(label: String, ready: MainActivity.() -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            var done = false
            onActivity { done = it.ready() }
            if (done) return
            SystemClock.sleep(20)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("等待超时 $label")
    }

    private fun View.child(tag: String) = requireNotNull(findViewWithTag<View>(tag)) { tag }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun ActivityScenario<MainActivity>.nextFrame() {
        val frame = CountDownLatch(1)
        onActivity { it.pageHost.postOnAnimation { frame.countDown() } }
        assertTrue("等待界面下一帧", frame.await(2, TimeUnit.SECONDS))
        instrumentation.waitForIdleSync()
    }

    private fun ActivityScenario<MainActivity>.touch(point: Point, dragUp: Int = 0) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, y: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, point.y)
        if (dragUp > 0) {
            for (step in 1..8) {
                SystemClock.sleep(16)
                send(MotionEvent.ACTION_MOVE, point.y - dragUp * step / 8)
            }
            // 手指停稳再松开，避免后续点击被惯性滚动截获。
            SystemClock.sleep(120)
        }
        send(MotionEvent.ACTION_UP, point.y - dragUp)
        nextFrame()
    }

    // 从最上层查找，避免点到编辑页内同名的静态预览控件。
    private fun MainActivity.topTarget(tag: String): View? {
        val layer = pageHost.findViewWithTag<View>("popup-preview")
        if (tag.startsWith("result-") || tag.startsWith("popup-option-")) {
            return layer?.findViewWithTag<View>(tag)
        }
        return (layer ?: pageHost).findViewWithTag<View>(tag)
    }

    private fun ActivityScenario<MainActivity>.visibleTarget(tag: String, scrollIntoView: Boolean = true): Point {
        awaitUi("$tag 布局") {
            val view = topTarget(tag) ?: return@awaitUi false
            view.isShown && view.isEnabled && view.isClickable && view.isLaidOut &&
                !view.isLayoutRequested && view.width > 0 && view.height > 0 && view.hasWindowFocus()
        }
        if (scrollIntoView) onActivity { activity ->
            val view = requireNotNull(activity.topTarget(tag))
            view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        }
        var previous: Rect? = null
        val deadline = SystemClock.elapsedRealtime() + 3000
        do {
            nextFrame()
            var current: Rect? = null
            onActivity { activity ->
                val view = requireNotNull(activity.topTarget(tag))
                val rect = Rect()
                if (!view.isShown || !view.isClickable || !view.isEnabled || !view.hasWindowFocus()) return@onActivity
                if (generateSequence(view) { it.parent as? View }.any {
                        it.alpha < 1f || it.transitionAlpha < 1f || it.isLayoutRequested
                    }) return@onActivity
                if (!view.getLocalVisibleRect(rect)) return@onActivity
                if (!rect.contains(view.width / 2, view.height / 2)) return@onActivity
                val origin = IntArray(2)
                view.getLocationOnScreen(origin)
                rect.offset(origin[0], origin[1])
                current = rect
            }
            val bounds = current
            if (bounds != null && bounds == previous) return Point(bounds.centerX(), bounds.centerY())
            previous = bounds
        } while (SystemClock.elapsedRealtime() < deadline)
        error("$tag 滚动后仍不可见或位置未稳定，最后可见区域 $previous")
    }

    private fun ActivityScenario<MainActivity>.tap(tag: String) = touch(visibleTarget(tag))

    private fun ActivityScenario<MainActivity>.editByTouch(template: ResultTemplate, style: ResultStyle) {
        tap("popup-template-$template")
        tap("popup-size-${style.size}")
        onActivity { it.setSliders(style) }
    }

    @Suppress("DEPRECATION")
    private fun ActivityScenario<MainActivity>.exerciseCard(expected: ResultPopupConfig, isolated: PopupContext) {
        lateinit var layer: ViewGroup
        lateinit var card: ResultCardView
        var layerCount = 0
        val capsule = expected.selected == ResultTemplate.A
        awaitUi("试播卡片入场") {
            val root = pageHost.findViewWithTag<ViewGroup>("popup-preview") ?: return@awaitUi false
            val result = root.descendants.filterIsInstance<ResultCardView>().single()
            result.isLaidOut && result.width > 0 && result.height > 0 && result.alpha == 1f
        }
        onActivity { activity ->
            layer = activity.control("preview") as ViewGroup
            layerCount = activity.pageHost.childCount
            assertSame(layer, activity.pageHost.getChildAt(layerCount - 1))
            card = layer.descendants.filterIsInstance<ResultCardView>().single()
            assertSame(isolated, card.context)
            assertEquals(expected, activity.popupPreview?.config)
            assertNotNull(card.onExpiryChanged)
            assertEquals(capsule, layer.child("result-expand").isShown)
            assertEquals(!capsule, layer.child("result-operations").isShown)
        }
        if (capsule) tap("result-expand")
        awaitUi("展开卡片") { layer.child("result-operations").isShown }
        onActivity {
            assertEquals(expected.selected == ResultTemplate.C, layer.child("result-time").isShown)
            assertEquals("现金", (layer.child("result-account") as TextView).text.toString())
            assertEquals("餐饮", (layer.child("result-category") as TextView).text.toString())
            assertFalse((layer.child("result-reimbursement") as CompoundButton).isChecked)
        }
        tap("result-account")
        tap("popup-option-1")
        awaitUi("选择零钱") { (layer.child("result-account") as TextView).text.toString() == "零钱" }
        tap("result-category")
        visibleTarget("category-option:兴趣爱好")
        visibleTarget("category-option:会员/通讯")
        tap("category-option:购物")
        tap("category-only")
        onActivity { assertEquals("餐饮", it.popupPreview?.model?.categoryLabel) }
        tap("category-confirm")
        awaitUi("仅选购物一级") { (layer.child("result-category") as TextView).text.toString() == "购物" }
        tap("result-reimbursement")
        awaitUi("标记报销") {
            (layer.child("result-reimbursement") as CompoundButton).isChecked && popupPreview?.model?.reimbursement == true
        }
        tap("result-category")
        tap("category-option:餐饮")
        tap("category-option:餐饮/三餐")
        visibleTarget("category-cancel")
        onActivity { it.onBackPressed() }
        nextFrame()
        onActivity { activity ->
            assertSame(layer, activity.control("preview"))
            assertNotNull(activity.popupPreview)
            assertNull(layer.findViewWithTag<View>("category-confirm"))
            assertEquals("购物", activity.popupPreview?.model?.categoryLabel)
        }
        tap("result-category")
        tap("category-option:餐饮")
        tap("category-option:餐饮/三餐")
        tap("category-confirm")
        awaitUi("试播使用二级别名") { popupPreview?.model?.categoryLabel == "餐饮/一日三餐" }
        tap("result-category")
        visibleTarget("category-option:餐饮/三餐", scrollIntoView = false)
        onActivity { assertTrue(layer.child("category-option:餐饮/三餐").isSelected) }
        tap("category-only")
        tap("category-cancel")
        onActivity { activity ->
            assertEquals("餐饮/一日三餐", activity.popupPreview?.model?.categoryLabel)
            activity.onBackPressed()
        }
        nextFrame()
        onActivity { activity ->
            assertNull(activity.popupPreview)
            assertEquals(layerCount - 1, activity.pageHost.childCount)
            assertNull(activity.pageHost.findViewWithTag<View>("popup-preview"))
            assertNull(layer.parent)
            assertNull(card.onExpiryChanged)
            assertEquals(emptyList<String>(), isolated.calls.toList())
        }
    }

    @Test fun bothWebEntriesPlayAllTemplatesAndOnlySaveCommitsTheDraft() {
        scenario().use { scenario ->
            val isolated = scenario.prepare("qa_popup_entries")
            var saved = defaults
            var writes = isolated.edits.get()
            for (template in ResultTemplate.entries) {
                scenario.openEntry("editor")
                val beforePlay = isolated.reads.get()
                val draft = saved.withStyle(template, edited.style(template)).copy(selected = template)
                scenario.onActivity { activity ->
                    assertTrue(activity.control("template-${saved.selected}").isSelected)
                }
                scenario.editByTouch(template, edited.style(template))
                scenario.tap("popup-play")
                scenario.exerciseCard(draft, isolated)
                scenario.onActivity { activity ->
                    assertTrue(activity.control("template-$template").isSelected)
                    assertEquals(draft.style().widthPercent, (activity.control("width") as SeekBar).progress)
                }
                assertEquals(writes, isolated.edits.get())
                assertEquals(beforePlay, isolated.reads.get())
                assertEquals(saved, ResultPopupPreferences(isolated).load())
                scenario.tap("popup-save")
                scenario.awaitUi("保存关闭") { modelPage == null }
                saved = draft
                writes++
                assertEquals(writes, isolated.edits.get())
                assertEquals(saved, ResultPopupPreferences(isolated).load())
                val beforeDebug = isolated.reads.get()
                scenario.openEntry("debug")
                scenario.onActivity { assertNull(it.modelPage) }
                scenario.exerciseCard(saved, isolated)
                assertEquals(writes, isolated.edits.get())
                assertEquals(beforeDebug + 1, isolated.reads.get())
            }
        }
    }

    @Test fun cancelledDraftLeavesSavedBAndStoppingDisposesDebugPicker() {
        scenario().use { scenario ->
            val isolated = scenario.prepare("qa_popup_stop")
            scenario.openEntry("editor")
            scenario.editByTouch(ResultTemplate.A, edited.a)
            scenario.tap("popup-cancel")
            scenario.awaitUi("取消关闭") { modelPage == null }
            scenario.openEntry("debug")
            scenario.tap("result-account")
            scenario.visibleTarget("popup-option-1")
            lateinit var layer: View
            lateinit var option: View
            scenario.onActivity { activity ->
                assertEquals(defaults, activity.popupPreview?.config)
                layer = activity.control("preview")
                option = layer.child("popup-option-1")
                assertTrue(option.isAttachedToWindow)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertNull(layer.parent)
            assertFalse(option.isAttachedToWindow)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { assertNull(it.popupPreview) }
            assertEquals(1, isolated.edits.get())
            assertTrue(isolated.calls.isEmpty())
        }
    }

    @Test fun destroyingEditorDisposesDraftCardAndOpenPicker() {
        scenario().use { scenario ->
            val isolated = scenario.prepare("qa_popup_destroy")
            scenario.openEntry("editor")
            scenario.tap("popup-play")
            // 模拟紧凑窗口，先验证账户入口在可见区域外，再验证触摸滚动能到达它。
            lateinit var viewport: ScrollView
            scenario.awaitUi("草稿入场") {
                val layer = pageHost.findViewWithTag<ViewGroup>("popup-preview") ?: return@awaitUi false
                val card = layer.descendants.filterIsInstance<ResultCardView>().single()
                card.isLaidOut && card.width > 0 && card.alpha == 1f
            }
            scenario.onActivity { activity ->
                val layer = activity.control("preview") as ViewGroup
                val card = layer.descendants.filterIsInstance<ResultCardView>().single()
                viewport = card.descendants.filterIsInstance<ScrollView>().single()
                card.layoutParams = card.layoutParams.apply { height = (84 * card.resources.displayMetrics.density).toInt() }
            }
            scenario.nextFrame()
            val bounds = Rect()
            scenario.onActivity {
                val account = viewport.child("result-account")
                val visible = Rect()
                assertFalse(account.getLocalVisibleRect(visible) && visible.contains(account.width / 2, account.height / 2))
                assertTrue(viewport.canScrollVertically(1))
                assertTrue(viewport.getLocalVisibleRect(bounds))
                val origin = IntArray(2)
                viewport.getLocationOnScreen(origin)
                bounds.offset(origin[0], origin[1])
            }
            val start = Point(bounds.centerX(), bounds.bottom - bounds.height() / 8)
            for (attempt in 1..10) {
                scenario.touch(start, bounds.height() * 3 / 4)
                var reached = false
                scenario.onActivity {
                    assertTrue(viewport.scrollY > 0)
                    val account = viewport.child("result-account")
                    val rect = Rect()
                    reached = account.getLocalVisibleRect(rect) && rect.contains(account.width / 2, account.height / 2)
                }
                if (reached) break
            }
            scenario.touch(scenario.visibleTarget("result-account", scrollIntoView = false))
            scenario.visibleTarget("popup-option-1")
            lateinit var livePreview: View
            lateinit var layer: ViewGroup
            lateinit var card: ResultCardView
            lateinit var option: View
            scenario.onActivity { activity ->
                livePreview = activity.control("live-preview")
                assertTrue(livePreview.isAttachedToWindow)
                layer = activity.control("preview") as ViewGroup
                card = layer.descendants.filterIsInstance<ResultCardView>().single()
                assertNotNull(card.onExpiryChanged)
                option = layer.child("popup-option-1")
                assertTrue(option.isAttachedToWindow)
            }
            scenario.moveToState(Lifecycle.State.DESTROYED)
            assertFalse(livePreview.isAttachedToWindow)
            assertNull(layer.parent)
            assertFalse(option.isAttachedToWindow)
            assertNull(card.onExpiryChanged)
            assertEquals(1, isolated.edits.get())
            assertTrue(isolated.calls.isEmpty())
        }
    }
}
