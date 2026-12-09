package net.ankio.ledger.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 47×29dp 的胶囊开关，和 WebView 里的 `.switch` 同形，给原生弹窗用。
 * 只做一件事：画轨道和圆点，状态变化交给 [onCheckedChange]，动画自己管。
 */
class MintSwitch(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = value * density

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()
    private val trackOff = Color.parseColor("#C3C9D4")
    private val trackOn = Color.parseColor("#278E73")

    /** 0 关闭、1 打开；动画期间取中间值，所以轨道颜色和圆点位置都跟着它走。 */
    private var progress = 0f
    private var animator: ValueAnimator? = null

    var isChecked: Boolean = false
        private set

    var onCheckedChange: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "自动检查更新"
    }

    fun setChecked(checked: Boolean, animate: Boolean = true) {
        if (isChecked == checked && (animator == null || !animate)) {
            isChecked = checked
            progress = if (checked) 1f else 0f
            invalidate()
            return
        }
        isChecked = checked
        val target = if (checked) 1f else 0f
        if (!animate) {
            animator?.cancel()
            progress = target
            invalidate()
            return
        }
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 180
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun toggle() {
        setChecked(!isChecked)
        onCheckedChange?.invoke(isChecked)
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED)
    }

    override fun performClick(): Boolean {
        toggle()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val height = height.toFloat()
        val radius = height / 2f
        rect.set(0f, 0f, width.toFloat(), height)
        track.color = blend(trackOff, trackOn, progress)
        canvas.drawRoundRect(rect, radius, radius, track)

        val inset = dp(3)
        val diameter = height - inset * 2
        val travel = width - diameter - inset * 2
        val left = inset + travel * progress
        canvas.drawCircle(left + diameter / 2f, height / 2f, diameter / 2f, knob)
    }

    private fun blend(from: Int, to: Int, ratio: Float): Int {
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * ratio).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * ratio).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * ratio).toInt()
        return Color.rgb(r, g, b)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = isChecked
        info.text = contentDescription
    }
}
