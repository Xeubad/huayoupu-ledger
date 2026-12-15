package net.ankio.ledger

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.capture.*
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.CategoryTree
import net.ankio.ledger.data.CustomCategory
import net.ankio.ledger.data.sampleCategories
import net.ankio.ledger.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PopupResultTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val model = ResultCardModel(
        "− ¥ 12.34", "合成早餐铺", "餐饮/早餐", null, "合成账户", "custom", false,
        categoryEditable = true, accountEditable = true, reimbursementEditable = true,
        timeLabel = "12月14日 08:32", channelLabel = "支付宝",
    )

    private class Actions : ResultCardActions {
        val calls = mutableListOf<String>()
        override fun onAccount(anchor: TextView) { calls.add("account") }
        override fun onCategory(anchor: TextView) { calls.add("category") }
        override fun onReimbursement(checked: Boolean) { calls.add("reimbursement") }
    }

    @Test fun capsuleExpandsTemporarily() = verifyTemplate(ResultTemplate.A)
    @Test fun compactShowsCountdown() = verifyTemplate(ResultTemplate.B)
    @Test fun completeShowsTime() = verifyTemplate(ResultTemplate.C)

    private fun verifyTemplate(template: ResultTemplate) = instrumentation.runOnMainSync {
        val actions = Actions()
        val card = ResultCardView(instrumentation.targetContext, actions)
        card.bind(model)
        card.applyStyle(template, ResultPopupConfig.defaultStyle(template), 800, 640)
        card.reveal()
        if (!ValueAnimator.areAnimatorsEnabled()) assertEquals(1f, card.alpha, 0f)
        fun control(name: String) = card.findViewWithTag<View>("result-$name")
        if (template == ResultTemplate.A) {
            assertEquals(View.GONE, control("operations").visibility)
            control("expand").performClick()
            assertEquals(View.VISIBLE, control("operations").visibility)
            card.bind(model.copy(accountLabel = "另一合成账户"))
            assertEquals(View.VISIBLE, control("operations").visibility)
            control("expand").performClick()
            assertEquals(View.GONE, control("operations").visibility)
            control("expand").performClick()
        } else {
            assertTrue((control("status") as TextView).text.contains(model.channelLabel))
            if (template == ResultTemplate.C) assertEquals(model.timeLabel, (control("time") as TextView).text)
            else assertTrue((control("countdown") as TextView).text.any { it.digitToIntOrNull() == 6 })
        }
        val controls = listOf("account", "category", "reimbursement").map(::control)
        controls.forEach { it.performClick() }
        assertEquals(listOf("account", "category", "reimbursement"), actions.calls)
        card.bind(model.copy(categoryEditable = false, accountEditable = false, reimbursementEditable = false))
        controls.forEach { assertFalse(it.isEnabled); it.performClick() }
        card.bind(model)
        card.dispose()
        controls.forEach { it.performClick() }
        assertEquals(3, actions.calls.size)
    }

    private fun largeTextContext(base: Context): Context {
        val config = Configuration(base.resources.configuration).apply { fontScale = 1.5f }
        return ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
    }

    @Test fun narrowLargeTextAndTouchCancellation() = instrumentation.runOnMainSync {
        val context = largeTextContext(instrumentation.targetContext)
        val colors = ResultColors(context)
        val width = colors.dp(280)
        val height = colors.dp(320)
        val sample = model.copy(signedAmount = "− ¥ 999999999.99", merchant = "合成早餐铺".repeat(10),
            accountLabel = "测试账户".repeat(8), categoryLabel = "合成分类".repeat(8))
        for (template in ResultTemplate.entries) {
            val card = ResultCardView(context, Actions())
            val deadlines = mutableListOf<Long?>()
            card.onExpiryChanged = { deadlines.add(it) }
            card.bind(sample)
            val style = ResultStyle(ResultSize.LARGE, 60, 22, 32, 15)
            card.applyStyle(template, style, width, height)
            fun layoutCard() {
                card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
                card.layout(0, 0, card.measuredWidth, card.measuredHeight)
                assertTrue(card.width in 1..width && card.height in 1..height)
            }
            layoutCard()
            val capsule = template == ResultTemplate.A
            val amount = card.findViewWithTag<TextView>(if (capsule) "result-summary" else "result-amount")
            assertEquals(1, amount.lineCount)
            assertTrue(amount.paint.measureText(sample.signedAmount) <= amount.width + 1)
            if (capsule) card.findViewWithTag<View>("result-expand").performClick()
            layoutCard()
            for (tag in listOf("result-account", "result-category", "result-reimbursement")) {
                val target = card.findViewWithTag<View>(tag)
                assertTrue(target.width >= colors.dp(48) && target.height >= colors.dp(48))
            }
            card.reveal()
            val initial = deadlines.toList()
            card.applyStyle(template, style, width, height / 2)
            assertEquals(initial, deadlines)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
                val event = MotionEvent.obtain(now, now, action, 1f, 1f, 0)
                try { card.dispatchTouchEvent(event) } finally { event.recycle() }
                if (action == MotionEvent.ACTION_DOWN) {
                    card.applyStyle(template, style, width, height)
                }
                assertEquals(action == MotionEvent.ACTION_DOWN, deadlines.last() == null)
            }
            card.panelChanged(true)
            card.applyStyle(template, style, width, height / 2)
            assertNull(deadlines.last())
            card.panelChanged(false)
            assertTrue(deadlines.last()!! in 14900L..15000L)
            card.dispose()
        }
    }

    @Test fun mountedLargeTextCardKeepsErrorsVisibleAndActionsTouchable() {
        requireDeviceQaTarget(instrumentation.targetContext)
        val actions = Actions()
        lateinit var card: ResultCardView
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val mounted = CountDownLatch(1)
            scenario.onActivity { activity ->
                val context = largeTextContext(activity)
                val colors = ResultColors(context)
                card = ResultCardView(context, actions)
                card.bind(model.copy(merchant = "合成商户".repeat(12)))
                card.applyStyle(ResultTemplate.C, ResultStyle(ResultSize.LARGE, 100, 22, 32, 15),
                    colors.dp(280), colors.dp(180))
                card.doOnNextLayout { mounted.countDown() }
                activity.addContentView(card, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
            }
            assertTrue(mounted.await(3, TimeUnit.SECONDS))
            fun tapVisible(tag: String, fullyVisible: Boolean = false) {
                scenario.onActivity {
                    val target = card.findViewWithTag<View>(tag)
                    assertTrue(target.isAttachedToWindow && target.isShown)
                    if (!fullyVisible || tag.startsWith("category-option:")) target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), true)
                    val visible = Rect()
                    assertTrue(target.getGlobalVisibleRect(visible))
                    if (fullyVisible) {
                        assertTrue(target.isEnabled && target.isClickable)
                        assertEquals(target.height, visible.height())
                        assertEquals(target.width, visible.width())
                        assertTrue(target.height >= ResultColors(card.context).dp(48))
                    }
                    val origin = Point()
                    assertTrue(card.getGlobalVisibleRect(Rect(), origin))
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            visible.exactCenterX() - origin.x, visible.exactCenterY() - origin.y, 0)
                        try { assertTrue(card.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                }
                instrumentation.waitForIdleSync()
            }
            tapVisible("result-category")
            val attempts = mutableListOf<String?>()
            val problem = "更换分类失败，请重试"
            val panelLayout = CountDownLatch(1)
            val errorLayout = CountDownLatch(1)
            scenario.onActivity {
                assertEquals(1.5f, card.resources.configuration.fontScale, 0f)
                assertEquals(listOf("category"), actions.calls)
                val extra = (1..10).map { CustomCategory("示例长分类名称$it", Direction.EXPENSE) }
                val options = CategoryTree(custom = extra).tree(Direction.EXPENSE, false)
                card.doOnNextLayout { panelLayout.countDown() }
                assertTrue(card.showCategories(options, "餐饮") { node ->
                    attempts.add(node.key.path)
                    val failure = problem.takeIf { attempts.size == 1 }
                    if (failure != null) card.doOnNextLayout { errorLayout.countDown() }
                    failure
                })
            }
            assertTrue(panelLayout.await(3, TimeUnit.SECONDS))
            scenario.onActivity { android.transition.TransitionManager.endTransitions(card) }
            tapVisible("category-option:示例长分类名称10", fullyVisible = true)
            scenario.onActivity {
                assertTrue(card.findViewWithTag<View>("category-menu-scroll").scrollY > 0)
                assertTrue(card.findViewWithTag<View>("category-option:示例长分类名称10").isSelected)
            }
            tapVisible("category-confirm", fullyVisible = true)
            assertTrue(errorLayout.await(3, TimeUnit.SECONDS))
            scenario.onActivity {
                assertEquals(listOf("示例长分类名称10"), attempts)
                assertTrue(card.categoryPanelOpen)
                val error = card.findViewWithTag<TextView>("category-error")
                val visible = Rect()
                assertTrue(error.lineCount > 1 && error.height > ResultColors(card.context).dp(48))
                assertTrue(error.getGlobalVisibleRect(visible))
                val scroll = card.findViewWithTag<android.widget.ScrollView>("category-error-scroll")
                assertTrue(visible.height() == error.height || scroll.canScrollVertically(1))
                val menu = Rect()
                assertTrue(card.findViewWithTag<View>("category-menu-scroll").getGlobalVisibleRect(menu))
                assertTrue(visible.bottom <= menu.top)
                assertTrue(menu.height() >= ResultColors(card.context).dp(48))
                for (tag in listOf("category-cancel", "category-confirm")) {
                    val button = card.findViewWithTag<View>(tag)
                    val bounds = Rect()
                    assertTrue(button.getGlobalVisibleRect(bounds))
                    assertTrue(menu.bottom <= bounds.top)
                    assertEquals(button.height, bounds.height())
                    assertTrue(button.isEnabled && button.isClickable)
                }
                assertEquals(error.width, visible.width())
                assertEquals(problem, error.text.toString())
            }
            tapVisible("category-confirm", fullyVisible = true)
            val restored = CountDownLatch(1)
            scenario.onActivity {
                assertEquals(listOf("示例长分类名称10", "示例长分类名称10"), attempts)
                assertFalse(card.categoryPanelOpen)
                android.transition.TransitionManager.endTransitions(card)
                assertFalse(card.findViewWithTag<View>("result-error").isShown)
                card.doOnNextLayout { restored.countDown() }
                card.showError(problem)
            }
            assertTrue(restored.await(3, TimeUnit.SECONDS))
            tapVisible("result-account")
            tapVisible("result-reimbursement")
            scenario.onActivity {
                assertEquals(listOf("category", "account", "reimbursement"), actions.calls)
                card.showError(null)
                assertFalse(card.findViewWithTag<View>("result-error").isShown)
                card.dispose()
            }
        }
    }

    @Test fun categorySourceAndObsoleteOptions() = instrumentation.runOnMainSync {
        assertFalse(canChangeResultCategory(false, Direction.EXPENSE))
        assertFalse(canChangeResultCategory(true, null))
        assertTrue(canChangeResultCategory(true, Direction.INCOME))
        val context = instrumentation.targetContext
        val card = ResultCardView(context, Actions())
        card.applyStyle(ResultTemplate.B, ResultPopupConfig.defaults().b, 640, 800)
        card.bind(model)
        val picker = ResultPicker(context)
        val anchor = card.findViewWithTag<TextView>("result-account")
        var writes = 0
        fun open() = picker.show(listOf(ResultPicker.Option(null, "不关联账户")),
            null, card, anchor, choose = { writes++; null }, closed = {})
        assertTrue(open())
        val stale = card.findViewWithTag<View>("account-option:不关联账户")
        picker.close()
        assertTrue(open())
        stale.performClick()
        assertEquals(0, writes)
        assertTrue(picker.showing)
        card.findViewWithTag<View>("account-option:不关联账户").performClick()
        assertEquals(1, writes)
        assertFalse(picker.showing)
        val nodes = sampleCategories(Direction.EXPENSE)
        fun categories() = card.showCategories(nodes, "餐饮") { writes++; null }
        assertTrue(categories())
        val oldConfirm = card.findViewWithTag<View>("category-confirm")
        card.findViewWithTag<View>("category-cancel").performClick()
        assertFalse(card.categoryPanelOpen)
        assertTrue(categories())
        oldConfirm.performClick()
        assertEquals(1, writes)
        assertTrue(card.categoryPanelOpen)
        card.findViewWithTag<View>("category-confirm").performClick()
        assertEquals(2, writes)
        assertFalse(card.categoryPanelOpen)
        card.dispose()
    }
}
