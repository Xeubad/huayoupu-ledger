package net.ankio.ledger.ui

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.launch
import net.ankio.ledger.R
import net.ankio.ledger.capture.ResultCardActions
import net.ankio.ledger.capture.ResultCardView
import net.ankio.ledger.capture.ResultColors
import net.ankio.ledger.capture.ResultPopupConfig
import net.ankio.ledger.capture.ResultSize
import net.ankio.ledger.capture.ResultStyle
import net.ankio.ledger.capture.ResultTemplate

internal class PopupEditor(
    private val activity: MainActivity,
    initial: ResultPopupConfig,
    private val save: suspend (ResultPopupConfig) -> Boolean,
) {
    private val colors = ResultColors(activity)
    private val sheet = MintDialog(activity, "自动记账弹窗", closable = false)
    private val form = sheet.content
    private val scroll = form.parent as ScrollView
    private val root = scroll.parent as LinearLayout
    private val preview = FrameLayout(activity)
    private val card = ResultCardView(activity, object : ResultCardActions {
        override fun onAccount(anchor: TextView) = Unit
        override fun onCategory(anchor: TextView) = Unit
        override fun onReimbursement(checked: Boolean) = Unit
    })
    private val problem = colors.text("保存失败，请重试", 14).apply {
        tag = "popup-error"
        gravity = Gravity.CENTER
        setTextColor(colors.error)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    private var draft = initial
    private var rendering = false
    private var saving = false
    private var closed = false
    private val controls = mutableListOf<View>()
    private val refresh = mutableListOf<() -> Unit>()
    private fun dp(value: Int) = sheet.dp(value)

    fun show() {
        (root.background as GradientDrawable).setColor(colors.surface)
        val heading = root.findViewWithTag<LinearLayout>("mint-heading")
        (heading.getChildAt(0) as TextView).setTextColor(colors.ink)
        form.setPadding(dp(16), 0, dp(16), dp(8))
        addPreview()
        section("弹窗样式")
        choices("template", listOf(
            ResultTemplate.A to "A\n极简胶囊",
            ResultTemplate.B to "B\n灵动卡片",
            ResultTemplate.C to "C\n完整信息卡",
        ), { draft.selected }) { template ->
            draft = draft.copy(selected = template)
            render()
        }
        section("大小")
        choices("size", listOf(
            ResultSize.SMALL to "小", ResultSize.STANDARD to "标准", ResultSize.LARGE to "大",
        ), { draft.style().size }) { update(draft.style().copy(size = it)) }
        slider("width", "宽度", "%", 60..100, ResultStyle::widthPercent) { copy(widthPercent = it) }
        slider("text", "字号", " sp", 14..22, ResultStyle::textSp) { copy(textSp = it) }
        slider("radius", "圆角", " dp", 8..32, ResultStyle::radiusDp) { copy(radiusDp = it) }
        slider("duration", "停留时间", " 秒", 3..15, ResultStyle::durationSeconds) { copy(durationSeconds = it) }
        form.addView(action("reset", "恢复当前默认") { update(ResultPopupConfig.defaultStyle(draft.selected)) },
            LinearLayout.LayoutParams(-1, -2))
        root.addView(problem)
        val cancel = action("cancel", "取消") { sheet.dismiss() }.apply { setTextColor(colors.secondary) }
        val play = action("play", "试播") { activity.showPopupPreview(draft) }.apply {
            background = colors.ripple(colors.background(colors.selection, 16))
        }
        val commit = action("save", "保存") { commitDraft() }.apply {
            background = colors.ripple(colors.background(colors.primary, 16))
            setTextColor(colors.surface)
        }
        sheet.fixedActions(cancel, play, commit)
        for (button in listOf(cancel, play, commit)) button.layoutParams.height = -2
        sheet.onPageDismiss {
            closed = true
            activity.popupPreview?.dismiss()
            card.dispose()
        }
        render()
        sheet.showEmbedded(activity, null, pageTag = "popup-editor-page")
    }

    private fun addPreview() {
        val host = activity.pageHost
        val available = host.height - host.paddingTop - host.paddingBottom
        val height = (available / 3).coerceIn(dp(128), dp(248))
        preview.background = colors.background(colors.selection, 22)
        preview.tag = "popup-live-preview"
        preview.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        card.bind(popupSample().copy(categoryEditable = false, accountEditable = false, reimbursementEditable = false))
        preview.addOnLayoutChangeListener { view, _, _, _, _, left, top, right, bottom ->
            if (view.width != right - left || view.height != bottom - top) renderPreview()
        }
        // 短屏时让预览随表单滚动，给滑块和底部操作留出空间。
        if (available < dp(500)) {
            form.addView(preview, LinearLayout.LayoutParams(-1, height).apply { topMargin = dp(12) })
        } else {
            root.addView(preview, root.indexOfChild(scroll), LinearLayout.LayoutParams(-1, height).apply {
                setMargins(dp(12), dp(12), dp(12), dp(4))
            })
        }
    }

    private fun renderPreview() {
        if (preview.width > 0 && preview.height > 0) {
            card.applyStyle(draft.selected, draft.style(), preview.width, preview.height - dp(16))
        }
    }

    private fun section(label: String) {
        form.addView(colors.text(label, 15, true).apply {
            isAccessibilityHeading = true
            setPadding(dp(4), dp(14), 0, dp(8))
        })
    }

    private fun action(key: String, label: String, click: () -> Unit) = colors.action(label).apply {
        tag = "popup-$key"
        setPadding(dp(3), dp(8), dp(3), dp(8))
        setOnClickListener { if (!closed && !saving && activity.modelPage?.isClosing != true) click() }
        controls.add(this)
    }

    private fun <T> choices(key: String, items: List<Pair<T, String>>, current: () -> T, select: (T) -> Unit) {
        val row = LinearLayout(activity)
        form.addView(row, LinearLayout.LayoutParams(-1, -2))
        items.forEachIndexed { index, (value, label) ->
            val option = action("$key-$value", label) { select(value) }
            option.setSingleLine(false)
            if (value == ResultTemplate.B) option.contentDescription = "B 灵动卡片，默认模板"
            option.textSize = 14f
            row.addView(option, LinearLayout.LayoutParams(0, -1, 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
            var selected: Boolean? = null
            refresh.add {
                val chosen = current() == value
                if (selected != chosen) {
                    selected = chosen
                    option.isSelected = chosen
                    option.stateDescription = if (chosen) "已选中" else "未选中"
                    option.setTextColor(if (chosen) colors.primary else colors.secondary)
                    val fill = if (chosen) colors.selection else colors.surface
                    val border = if (chosen) activity.getColor(R.color.shizhang_caramel) else colors.line
                    option.background = colors.ripple(sheet.shape(fill, 16, border))
                }
            }
        }
    }

    private fun slider(
        key: String, label: String, unit: String, range: IntRange,
        value: (ResultStyle) -> Int, change: ResultStyle.(Int) -> ResultStyle,
    ) {
        val header = LinearLayout(activity).apply { setPadding(dp(4), dp(10), dp(4), 0) }
        val amount = colors.text("", 15, true).apply { setTextColor(colors.primary) }
        header.addView(colors.text(label, 15, true), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(amount)
        form.addView(header, LinearLayout.LayoutParams(-1, -2))
        val slider = SeekBar(activity).apply {
            tag = "popup-$key"
            contentDescription = label
            max = range.last
            min = range.first
            progressTintList = ColorStateList.valueOf(colors.primary)
            thumbTintList = progressTintList
            progressBackgroundTintList = ColorStateList.valueOf(colors.line)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!rendering && !saving && !closed) update(draft.style().change(progress))
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        controls.add(slider)
        form.addView(slider, LinearLayout.LayoutParams(-1, dp(48)))
        refresh.add {
            val progress = value(draft.style())
            if (slider.progress != progress) slider.progress = progress
            amount.text = String.format(activity.resources.configuration.locales[0], "%d%s", progress, unit)
            slider.stateDescription = amount.text
        }
    }

    private fun update(style: ResultStyle) {
        draft = draft.withStyle(draft.selected, style)
        render()
    }

    private fun render() {
        rendering = true
        refresh.forEach { it() }
        rendering = false
        renderPreview()
    }

    private fun commitDraft() {
        val snapshot = draft
        saving = true
        controls.forEach { it.isEnabled = false }
        problem.visibility = View.GONE
        activity.uiScope.launch {
            val saved = save(snapshot)
            if (closed || activity.modelPage?.isClosing == true) return@launch
            if (saved) sheet.dismiss() else {
                saving = false
                controls.forEach { it.isEnabled = true }
                problem.visibility = View.VISIBLE
            }
        }
    }
}
