package net.ankio.ledger.capture

import android.animation.ValueAnimator
import net.ankio.ledger.data.CategoryNode
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isEmpty
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible

internal data class ResultCardModel(
    val signedAmount: String,
    val merchant: String,
    val categoryLabel: String,
    val categoryIcon: String?,
    val accountLabel: String,
    val accountIcon: String,
    val reimbursement: Boolean,
    val categoryEditable: Boolean,
    val accountEditable: Boolean,
    val reimbursementEditable: Boolean,
    val merchantIcon: Bitmap? = null,
    val timeLabel: String = "",
    val channelLabel: String = "",
)

internal interface ResultCardActions {
    fun onAccount(anchor: TextView)
    fun onCategory(anchor: TextView)
    fun onReimbursement(checked: Boolean)
}

/** 仅由试播或真实结果在代码中构建，必须传入对应的操作回调，不能由 XML 创建。 */
@SuppressLint("ViewConstructor")
internal class ResultCardView(context: Context, private val actions: ResultCardActions) : LinearLayout(context) {
    private val colors = ResultColors(context)
    private fun dp(value: Int) = colors.dp(value)
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private val surface = colors.background(colors.surface, 0)
    private val body = column()
    private val viewport = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        addView(body)
    }
    private val menu = column().apply { tag = "account-menu-host" }
    private val operations = column().apply { tag = "result-operations" }
    private val toggle = row().apply { tag = "result-expand" }
    private val summary = colors.text("", 16, true).apply { tag = "result-summary"; maxLines = 1 }
    private val shortName = colors.text("", 16).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END }
    private val hint = colors.text("", 14).apply { setTextColor(colors.primary) }
    private val header = row()
    private val status = colors.text("", 14, true).apply { tag = "result-status"; setTextColor(colors.secondary) }
    private val countdown = colors.text("", 14).apply { tag = "result-countdown"; setTextColor(colors.secondary) }
    private val amount = colors.text("", 30, true).apply { tag = "result-amount"; gravity = Gravity.CENTER; maxLines = 1 }
    private val time = colors.text("", 16).apply { tag = "result-time"; gravity = Gravity.CENTER; setTextColor(colors.secondary) }
    private val details = row()
    private val merchant = row().apply { tag = "result-merchant"; gravity = Gravity.CENTER }
    private val logo = ImageView(context).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val name = colors.text("", 16).apply { ellipsize = TextUtils.TruncateAt.END }
    private val category = colors.action("").apply { tag = "result-category" }
    private val buttons = row()
    private val account = colors.action("").apply {
        tag = "result-account"
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(colors.ink)
        background = colors.ripple(android.graphics.drawable.InsetDrawable(colors.background(colors.selection, 14), 0, dp(4), 0, dp(4)))
    }
    private val reimbursement = colors.reimbursementSwitch(false).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, 0, 0)
    }
    private val error = colors.text("", 14).apply {
        tag = "result-error"
        setTextColor(colors.error)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }
    private var template = ResultTemplate.B
    private var style = ResultPopupConfig.defaultStyle(template)
    internal var model: ResultCardModel? = null
        private set
    private var expansion = ResultExpansion()
    private var disposed = false
    private var iconDp = 20
    private var maxHeightPx = Int.MAX_VALUE
    // 垂直布局先测量提示，再测量面板。换行后优先保证确认区完整。
    internal val pickerErrorHeightPx: Int
        get() = if (error.isVisible) error.measuredHeight else 0
    internal var cardWidthPx = 0
        private set
    private val secondsFormat = MeasureFormat.getInstance(resources.configuration.locales[0], MeasureFormat.FormatWidth.NARROW)
    private lateinit var timer: ResultCountdown
    private var running = false
    internal var onExpiryChanged: ((Long?) -> Unit)? = null
    internal var onCategoryPanelChanged: ((Boolean) -> Unit)? = null
    private val tick = Runnable { updateCountdown() }

    init {
        orientation = VERTICAL
        background = surface
        clipToOutline = true
        elevation = dp(12).toFloat()
        isClickable = true
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        // 仅上半部参与溢出滚动，选择器列表与确认按钮保持独立可达。
        addView(viewport, LayoutParams(-1, -2, 1f))
        // 失败时用户可能仍停在长内容中部，提示固定在滚动区与选择器之间。
        addView(error, LayoutParams(-1, -2))
        addView(menu, LayoutParams(-1, -2))
        body.addView(toggle, LayoutParams(-1, -2))
        toggle.minimumHeight = dp(48)
        toggle.background = colors.ripple()
        toggle.addView(summary, LayoutParams(-2, -2))
        toggle.addView(shortName, LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        toggle.addView(hint, LayoutParams(-2, -2).apply { marginStart = dp(4) })
        toggle.setOnClickListener {
            if (!disposed && template == ResultTemplate.A && menu.isEmpty()) {
                animateResultLayout(this)
                expansion.toggle()
                showOperations()
            }
        }
        body.addView(operations)
        operations.addView(header)
        header.addView(status, LayoutParams(0, -2, 1f))
        header.addView(countdown)
        operations.addView(amount)
        operations.addView(time)
        operations.addView(details)
        details.addView(merchant)
        merchant.addView(logo)
        merchant.addView(name, LayoutParams(-2, -2).apply { marginStart = dp(6) })
        details.addView(category)
        operations.addView(View(context).apply { setBackgroundColor(colors.line) }, LayoutParams(-1, dp(1)))
        operations.addView(buttons)
        buttons.addView(account)
        buttons.addView(reimbursement)
        account.setOnClickListener { if (editable() && account.isEnabled) actions.onAccount(account) }
        category.setOnClickListener { if (editable() && category.isEnabled) actions.onCategory(category) }
    }

    private var categoryPanel: CategoryPickerView? = null
    internal val categoryPanelOpen get() = categoryPanel != null

    private fun editable() = !disposed && operations.isVisible && !categoryPanelOpen

    internal fun showCategories(
        nodes: List<CategoryNode>, selected: String, choose: (CategoryNode) -> String?,
    ): Boolean {
        if (!editable() || !category.isEnabled || menu.isNotEmpty() || nodes.isEmpty()) return false
        val panel = CategoryPickerView(context)
        categoryPanel = panel
        panel.open(nodes, selected, style.textSp, onConfirm = { node ->
            if (disposed || categoryPanel !== panel) null else {
                val problem = choose(node)
                if (problem == null && categoryPanel === panel) closeCategories()
                problem
            }
        }, onCancel = { if (categoryPanel === panel) closeCategories() })
        animateResultLayout(this)
        showError(null)
        viewport.visibility = GONE
        menu.addView(panel, LayoutParams(-1, -2))
        panelChanged(true)
        onCategoryPanelChanged?.invoke(true)
        return true
    }

    internal fun closeCategories(): Boolean {
        val panel = categoryPanel ?: return false
        val restoreFocus = panel.hasFocus()
        categoryPanel = null
        animateResultLayout(this)
        menu.removeView(panel)
        viewport.visibility = VISIBLE
        panelChanged(false)
        onCategoryPanelChanged?.invoke(false)
        if (restoreFocus) category.requestFocus()
        return true
    }

    fun bind(model: ResultCardModel) {
        if (disposed) return
        this.model = model
        summary.text = model.signedAmount
        amount.text = model.signedAmount
        name.text = model.merchant
        shortName.text = model.merchant
        status.text = listOf("已记账", model.channelLabel).filter { it.isNotBlank() }.joinToString(" · ")
        time.text = model.timeLabel
        if (model.merchantIcon == null) logo.setImageDrawable(colors.pictogram("merchant"))
        else logo.setImageBitmap(model.merchantIcon)
        fun label(view: TextView, text: String, description: String, icon: android.graphics.drawable.Drawable, enabled: Boolean) {
            view.text = text
            view.isEnabled = enabled
            view.isClickable = enabled
            view.contentDescription = "$description，$text" + if (enabled) "，点击更换" else ""
            icon.setBounds(0, 0, dp(iconDp), dp(iconDp))
            val arrow = if (enabled) colors.symbol("chevron").apply { setBounds(0, 0, dp(12), dp(12)) } else null
            view.setCompoundDrawablesRelative(icon, null, arrow, null)
            view.compoundDrawablePadding = dp(4)
        }
        label(account, model.accountLabel, "当前扣款账户", colors.pictogram(model.accountIcon), model.accountEditable)
        label(category, model.categoryLabel, "当前类别", colors.categoryPictogram(context, model.categoryLabel, model.categoryIcon), model.categoryEditable)
        reimbursement.setOnCheckedChangeListener(null)
        reimbursement.isEnabled = model.reimbursementEditable
        reimbursement.isChecked = model.reimbursement
        reimbursement.jumpDrawablesToCurrentState()
        reimbursement.setOnCheckedChangeListener { button, checked ->
            if (editable() && button.isEnabled) actions.onReimbursement(checked)
            else if (button.isChecked != model.reimbursement) button.isChecked = model.reimbursement
        }
        showOperations()
    }

    fun applyStyle(template: ResultTemplate, style: ResultStyle, safeWidthPx: Int, safeHeightPx: Int) {
        if (disposed) return
        if (this.template != template) {
            expansion = ResultExpansion()
            viewport.scrollTo(0, 0)
        }
        this.template = template
        this.style = style
        val spacing = when (style.size) {
            ResultSize.SMALL -> 2
            ResultSize.STANDARD -> 4
            ResultSize.LARGE -> 7
        }
        iconDp = 16 + spacing
        val inset = dp(8 + spacing)
        setPadding(inset, dp(spacing), inset, dp(spacing))
        val fontPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.textSp.toFloat(), resources.displayMetrics)
        val minimum = if (template == ResultTemplate.A) dp(82) + 9 * fontPx else dp(96) + 10 * fontPx
        cardWidthPx = resultWidth(safeWidthPx.coerceAtLeast(1), style, minimum.toInt())
        maxHeightPx = safeHeightPx.coerceAtLeast(1)
        val available = (cardWidthPx - 2 * inset).coerceAtLeast(1)
        val full = template == ResultTemplate.C
        val stacked = full || available < dp(88) + 10 * fontPx
        for (label in listOf(name, shortName, time, account, category, reimbursement)) label.textSize = style.textSp.toFloat()
        for (label in listOf(status, hint, countdown, error)) label.textSize = (style.textSp - 2).toFloat()
        amount.setAutoSizeTextTypeUniformWithConfiguration(10, (style.textSp * 1.85f).toInt(), 1, TypedValue.COMPLEX_UNIT_SP)
        // 胶囊为展开提示和商户短名留出空间，长金额优先保持完整单行。
        summary.maxWidth = (available - dp(10) - 4 * fontPx).toInt().coerceAtLeast(available / 2)
        summary.setAutoSizeTextTypeUniformWithConfiguration(8, style.textSp + 4, 1, TypedValue.COMPLEX_UNIT_SP)
        amount.setPadding(0, dp(spacing), 0, 0)
        logo.layoutParams = LayoutParams(dp(iconDp), dp(iconDp))
        details.orientation = if (stacked) VERTICAL else HORIZONTAL
        buttons.orientation = details.orientation
        merchant.layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
        name.maxLines = if (full) Int.MAX_VALUE else 1
        category.layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(-2, -2)
        category.maxWidth = if (stacked) available else available / 2
        category.setSingleLine(!stacked)
        category.ellipsize = TextUtils.TruncateAt.END
        account.layoutParams = if (stacked) LayoutParams(-1, -2) else LayoutParams(0, -2, 1f)
        account.setSingleLine(!full)
        account.ellipsize = if (full) null else TextUtils.TruncateAt.MIDDLE
        reimbursement.text = if (stacked) "标记为待报销" else "待报销"
        reimbursement.layoutParams = LayoutParams(if (stacked) -1 else -2, -2)
        updateCountdown()
        model?.let(::bind)
        showOperations()
        requestLayout()
    }

    private fun showOperations() {
        val capsule = template == ResultTemplate.A
        toggle.visibility = if (capsule) VISIBLE else GONE
        operations.visibility = if (!capsule || expansion.expanded) VISIBLE else GONE
        hint.text = if (expansion.expanded) "收起" else "展开"
        toggle.contentDescription = "${summary.text}，${shortName.text}，${hint.text}"
        header.visibility = if (capsule) GONE else VISIBLE
        amount.visibility = header.visibility
        time.visibility = if (template == ResultTemplate.C && time.text.isNotEmpty()) VISIBLE else GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) cardWidthPx
            else minOf(cardWidthPx, MeasureSpec.getSize(widthMeasureSpec))
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeightPx
            else minOf(maxHeightPx, MeasureSpec.getSize(heightMeasureSpec))
        val errorLimit = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        if (error.maxHeight != errorLimit) error.maxHeight = errorLimit
        // 提示高度变化时，面板自身的 MeasureSpec 可能相同，不能复用旧列表高度。
        menu.getChildAt(0)?.let { panel ->
            menu.forceLayout()
            panel.forceLayout()
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        val radius = resultRadius(dp(style.radiusDp), measuredWidth, measuredHeight)
        if (surface.cornerRadius != radius) surface.cornerRadius = radius
    }

    fun showError(message: String?) {
        error.text = message.orEmpty()
        error.visibility = if (message.isNullOrBlank()) GONE else VISIBLE
    }

    fun reveal() {
        if (disposed || running) return
        animate().cancel()
        if (ValueAnimator.areAnimatorsEnabled()) {
            alpha = 0f
            animate().alpha(1f).setDuration(150).start()
        } else alpha = 1f
        val now = SystemClock.elapsedRealtime()
        timer = ResultCountdown(style.durationSeconds * 1000L)
        timer.start(now)
        if (menu.isNotEmpty()) timer.panel(true, now)
        running = true
        reschedule()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (disposed) return false
        if (running && event.actionMasked == MotionEvent.ACTION_DOWN) {
            timer.touch(true, SystemClock.elapsedRealtime())
            reschedule()
        }
        val handled = super.dispatchTouchEvent(event)
        if (running && (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            timer.touch(false, SystemClock.elapsedRealtime())
            reschedule()
        }
        return handled
    }

    internal fun panelChanged(open: Boolean) {
        if (!running) return
        timer.panel(open, SystemClock.elapsedRealtime())
        reschedule()
    }

    private fun reschedule() {
        onExpiryChanged?.invoke(if (timer.paused) null else timer.remaining(SystemClock.elapsedRealtime()))
        updateCountdown()
    }

    private fun updateCountdown() {
        removeCallbacks(tick)
        if (template == ResultTemplate.A) return
        val remaining = if (running) timer.remaining(SystemClock.elapsedRealtime()) else style.durationSeconds * 1000L
        countdown.text = secondsFormat.formatMeasures(Measure((remaining + 999) / 1000, MeasureUnit.SECOND))
        if (running && !timer.paused && remaining > 0) postDelayed(tick, (remaining - 1) % 1000 + 1)
    }

    fun dispose() {
        disposed = true
        categoryPanel = null
        running = false
        onExpiryChanged = null
        onCategoryPanelChanged = null
        removeCallbacks(tick)
        animate().cancel()
        android.transition.TransitionManager.endTransitions(this)
    }
}
