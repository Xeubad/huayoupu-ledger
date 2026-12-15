package net.ankio.ledger.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import net.ankio.ledger.capture.ResultCardActions
import net.ankio.ledger.capture.ResultCardModel
import net.ankio.ledger.capture.ResultCardView
import net.ankio.ledger.capture.ResultColors
import net.ankio.ledger.capture.ResultPopupConfig
import net.ankio.ledger.core.Direction
import net.ankio.ledger.data.sampleCategories
import net.ankio.ledger.data.displayLabel

internal fun popupSample() = ResultCardModel(
    signedAmount = "−¥ 28.50",
    merchant = "示例咖啡馆",
    categoryLabel = "餐饮",
    categoryIcon = null,
    accountLabel = "现金",
    accountIcon = "cash",
    reimbursement = false,
    categoryEditable = true,
    accountEditable = true,
    reimbursementEditable = true,
    timeLabel = "今天 12:30",
    channelLabel = "示例支付",
)

/** 试播只持有内容区和本次示例，选择器与结果卡一起销毁。 */
internal class PopupPreview(
    private val host: FrameLayout,
    val config: ResultPopupConfig,
    private val context: Context = host.context,
    private val onDismiss: () -> Unit,
) : ResultCardActions {
    private val colors = ResultColors(context)
    private val expire = Runnable { dismiss() }
    private var closed = false
    private var picker: View? = null
    private val underneath = requireNotNull(host.getChildAt(host.childCount - 1))
    private val accessibility = underneath.importantForAccessibility
    private val card = ResultCardView(context, this)
    var model = popupSample()
        private set

    private val categories = sampleCategories(Direction.EXPENSE)
    private var selectedCategory = "餐饮"
    private val layer = FrameLayout(context)

    fun show() {
        underneath.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        layer.tag = "popup-preview"
        layer.accessibilityPaneTitle = "弹窗试播"
        layer.setBackgroundColor(0x77312620)
        layer.setOnClickListener { back() }
        val close = colors.action("结束试播").apply {
            background = colors.ripple(colors.background(colors.surface, 24))
            setPadding(colors.dp(20), colors.dp(6), colors.dp(20), colors.dp(6))
            setOnClickListener { dismiss() }
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, colors.dp(12), 0, colors.dp(12))
        }
        val area = FrameLayout(context)
        area.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        column.addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(close, LinearLayout.LayoutParams(-2, -2).apply { topMargin = colors.dp(8) })
        layer.addView(column, FrameLayout.LayoutParams(-1, -1))
        card.bind(model)
        card.onCategoryPanelChanged = { open ->
            val compact = open && area.height < colors.dp(180)
            val gap = if (compact) 0 else colors.dp(12)
            column.setPadding(0, gap, 0, gap)
            close.visibility = if (compact) View.GONE else View.VISIBLE
        }
        card.onExpiryChanged = { remaining ->
            layer.removeCallbacks(expire)
            if (!closed && remaining != null) layer.postDelayed(expire, remaining)
        }
        var revealed = false
        area.addOnLayoutChangeListener { _, _, _, _, _, left, top, right, bottom ->
            // 选择和展开也会请求布局，只有安全区尺寸变化才重新应用样式并起表。
            if (area.width == right - left && area.height == bottom - top) return@addOnLayoutChangeListener
            if (!closed && area.width > 0 && area.height > 0) {
                card.applyStyle(config.selected, config.style(), area.width, area.height)
                if (!revealed) {
                    revealed = true
                    card.reveal()
                }
                if (picker != null) card.panelChanged(true)
            }
        }
        host.addView(layer, FrameLayout.LayoutParams(-1, -1))
    }

    override fun onAccount(anchor: TextView) {
        choose("示例账户", listOf("现金", "零钱", "不关联"), model.accountLabel) { name ->
            model.copy(accountLabel = name, accountIcon = if (name == "零钱") "wechat" else "cash")
        }
    }

    override fun onCategory(anchor: TextView) {
        if (closed || picker != null) return
        card.showCategories(categories, selectedCategory) { node ->
            selectedCategory = node.key.path
            model = model.copy(categoryLabel = categories.displayLabel(node), categoryIcon = node.icon)
            card.bind(model)
            null
        }
    }

    override fun onReimbursement(checked: Boolean) {
        if (closed || model.reimbursement == checked) return
        model = model.copy(reimbursement = checked)
        card.bind(model)
    }

    private fun choose(title: String, options: List<String>, current: String, update: (String) -> ResultCardModel) {
        if (closed || picker != null) return
        card.panelChanged(true)
        val shade = FrameLayout(context).apply {
            setBackgroundColor(0x66312620)
            accessibilityPaneTitle = title
            setOnClickListener { back() }
        }
        val rows = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = colors.dp(16)
            setPadding(padding, padding, padding, padding)
            background = colors.background(colors.surface, 24)
            isClickable = true
            addView(colors.text(title, 17, true).apply { gravity = Gravity.CENTER })
        }
        options.forEachIndexed { index, name ->
            rows.addView(colors.action(name).apply {
                tag = "popup-option-$index"
                isSelected = name == current
                if (isSelected) background = colors.ripple(colors.background(colors.selection, 14))
                setOnClickListener {
                    if (picker !== shade) return@setOnClickListener
                    model = update(name)
                    back()
                    card.bind(model)
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        rows.addView(colors.action("取消").apply { setOnClickListener { back() } }, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(context).apply { addView(rows) }
        shade.addView(scroll, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            val gap = colors.dp(12)
            setMargins(gap, gap, gap, gap)
        })
        picker = shade
        for (i in 0 until layer.childCount) {
            layer.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        layer.addView(shade, FrameLayout.LayoutParams(-1, -1))
    }

    fun back() {
        if (card.closeCategories()) return
        val panel = picker ?: return dismiss()
        layer.removeView(panel)
        picker = null
        for (i in 0 until layer.childCount) {
            layer.getChildAt(i).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        card.panelChanged(false)
    }

    fun dismiss() {
        if (closed) return
        closed = true
        layer.removeCallbacks(expire)
        picker = null
        card.dispose()
        host.removeView(layer)
        underneath.importantForAccessibility = accessibility
        onDismiss()
    }
}
