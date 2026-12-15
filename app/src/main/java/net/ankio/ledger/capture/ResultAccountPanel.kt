package net.ankio.ledger.capture

import android.content.Context
import android.content.res.Configuration
import net.ankio.ledger.R
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Switch
import android.content.res.ColorStateList
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.withTranslation
import net.ankio.ledger.ui.MintScrollFrame

/** 账户使用结果卡内的列表，避免第二个窗口抢走焦点。 */
internal class ResultPicker(private val context:Context) {
    data class Option(val value:String?,val name:String,val detail:String?=null,val icon:String?=null)

    val showing get() = menu != null
    private var menu:View?=null
    private var onClose:(()->Unit)?=null
    private var trigger:View?=null

    fun show(choices:List<Option>,selected:String?,bar:LinearLayout,anchor:View,emptyHint:String?=null,
             choose:(String?)->String?,closed:()->Unit):Boolean {
        val colors=ResultColors(context)
        val target=bar.findViewWithTag<LinearLayout>("account-menu-host") ?: return false
        close(false)
        animateResultLayout(bar)
        val options=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL;background=colors.background(colors.surface,18)}
        val list=MintScrollFrame(context).apply {viewport.addView(options);viewport.tag="account-menu-scroll"}
        lateinit var panel:LinearLayout
        for(option in choices) {
            val chosen=option.value==selected
            val button=LinearLayout(context).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isSelected=chosen
                minimumHeight=colors.dp(40)
                isFocusable=true;isClickable=true
                background=colors.ripple(if(chosen)android.graphics.drawable.InsetDrawable(colors.background(colors.selection,12),0,colors.dp(2),0,colors.dp(2)) else null)
                setPadding(colors.dp(6),0,colors.dp(6),0)
                contentDescription=listOfNotNull(option.name,option.detail,"当前账户".takeIf {chosen}).joinToString("，")
                tag="account-option:${option.name}"
                setOnClickListener {
                    // 同一张卡片可能关闭后重开，旧选项不能作用于新一轮选择。
                    if(menu!==panel)return@setOnClickListener
                    val problem=choose(option.value)
                    if(menu===panel) {
                        if(problem==null)close() else announceForAccessibility(problem)
                    }
                }
            }
            option.icon?.let {icon ->
                button.addView(colors.accountGlyph(icon),LinearLayout.LayoutParams(colors.dp(18),colors.dp(18)).apply {rightMargin=colors.dp(6)})
            }
            val labels=LinearLayout(context).apply {orientation=LinearLayout.VERTICAL;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS}
            labels.addView(colors.text(option.name,13,chosen).apply {includeFontPadding=false;setSingleLine();ellipsize=android.text.TextUtils.TruncateAt.MIDDLE;tag="account-name:${option.name}"})
            button.addView(labels,LinearLayout.LayoutParams(0,-2,1f))
            button.addView(View(context).apply {background=if(chosen)colors.symbol("check") else null;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO;tag="account-selected"},
                LinearLayout.LayoutParams(colors.dp(16),colors.dp(16)).apply {leftMargin=colors.dp(8)})
            options.addView(button,LinearLayout.LayoutParams(-1,-2))
        }
        emptyHint?.let {options.addView(colors.text(it,14).apply {setTextColor(colors.secondary)})}
        options.measure(View.MeasureSpec.makeMeasureSpec((bar.width-bar.paddingLeft-bar.paddingRight).coerceAtLeast(colors.dp(180)),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        val maxHeight = minOf(options.measuredHeight, colors.dp(144))
        panel = object : LinearLayout(context) {
            init { orientation = VERTICAL }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (bar is ResultCardView && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                    val available = MeasureSpec.getSize(heightMeasureSpec)
                    val rows = (available - maxOf(colors.dp(48), bar.pickerErrorHeightPx)).coerceIn(0, maxHeight)
                    if (list.layoutParams.height != rows) {
                        list.layoutParams.height = rows
                        list.forceLayout()
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        panel.addView(list, LinearLayout.LayoutParams(-1, maxHeight))
        target.addView(panel,LinearLayout.LayoutParams(-1,-2))
        menu=panel;onClose=closed;trigger=anchor
        (bar as? ResultCardView)?.panelChanged(true)
        return true
    }
    fun close(notify:Boolean=true) {
        val list=menu ?: return
        val callback=onClose
        val anchor=trigger
        val restoreFocus=notify && list.hasFocus()
        menu=null;onClose=null;trigger=null
        val host=list.parent as? LinearLayout
        if(notify)(host?.parent as? android.view.ViewGroup)?.let(::animateResultLayout)
        host?.removeView(list)
        if(notify)(host?.parent as? ResultCardView)?.panelChanged(false)
        if(restoreFocus)anchor?.requestFocus()
        if(notify)callback?.invoke()
    }
}

internal fun animateResultLayout(parent: android.view.ViewGroup) {
    if (!parent.isLaidOut) return
    if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
        android.transition.TransitionManager.endTransitions(parent)
        return
    }
    val transition = android.transition.AutoTransition().apply {
        ordering = android.transition.TransitionSet.ORDERING_TOGETHER
        duration = 180
    }
    android.transition.TransitionManager.beginDelayedTransition(parent, transition)
}

/** 识别浮窗跟随系统明暗主题。 */
internal class ResultColors(private val context:Context) {
    val dark=context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES
    val surface = context.getColor(R.color.shizhang_surface)
    val ink = context.getColor(R.color.shizhang_ink)
    val secondary = context.getColor(R.color.shizhang_secondary)
    val primary = context.getColor(R.color.shizhang_accent)
    val selection = context.getColor(R.color.shizhang_selection)
    val line = context.getColor(R.color.shizhang_line)
    val mint = primary
    val control = secondary
    val error=if(dark)0xffffb4ab.toInt() else 0xffa82424.toInt()
    fun dp(value:Int)=(value*context.resources.displayMetrics.density).toInt()
    fun background(color:Int,radius:Int)=GradientDrawable().apply {setColor(color);cornerRadius=dp(radius).toFloat()}
    fun text(value:String,size:Int,bold:Boolean=false)=TextView(context).apply {
        text=value;textSize=size.toFloat();setTextColor(ink)
        if(bold)setTypeface(typeface,Typeface.BOLD)
    }
    fun ripple(content:Drawable?=null)=android.graphics.drawable.RippleDrawable(
        android.content.res.ColorStateList.valueOf(if(dark)0x33ffffff else 0x16000000),content,background(Color.WHITE,10))
    fun action(label:String)=Button(context).apply {
        text=label;textSize=15f;isAllCaps=false;minHeight=dp(48);minimumHeight=dp(48);minWidth=dp(48);minimumWidth=dp(48)
        includeFontPadding=false;setPadding(dp(8),dp(6),dp(8),dp(6));setTextColor(primary);stateListAnimator=null
        background=ripple()
    }
    fun reimbursementSwitch(checked:Boolean)=Switch(context).apply {
        text="";textSize=13f;setTextColor(ink);contentDescription="标记为待报销";tag="result-reimbursement"
        minimumHeight=dp(48);minHeight=dp(48);minimumWidth=dp(48);minWidth=dp(48);switchMinWidth=dp(40);switchPadding=dp(8)
        gravity=Gravity.BOTTOM;setPadding(0,0,0,dp(8));showText=false;splitTrack=false
        // The native switch owns hit testing and checked semantics; draw the whole track/knob
        // together so the off thumb never bleeds outside the track on OEM Switch variants.
        thumbDrawable=Color.TRANSPARENT.toDrawable()
        trackDrawable=object:Drawable() {
            val p=Paint(Paint.ANTI_ALIAS_FLAG)
            override fun draw(c:Canvas) {val b=android.graphics.RectF(bounds);p.color=if(isChecked)primary else control;c.drawRoundRect(b,b.height()/2,b.height()/2,p);p.color=surface;val r=(b.height()-dp(4))/2;val x=if(isChecked)b.right-r-dp(2) else b.left+r+dp(2);c.drawCircle(x,b.centerY(),r,p)}
            override fun getIntrinsicWidth()=dp(40);override fun getIntrinsicHeight()=dp(24)
            override fun setAlpha(a:Int){p.alpha=a};override fun setColorFilter(f:android.graphics.ColorFilter?){p.colorFilter=f};@Deprecated("Deprecated")override fun getOpacity()=PixelFormat.TRANSLUCENT
        };trackTintList=null;thumbTintList=null;isChecked=checked
    }
    fun accountGlyph(kind:String):View = View(context).apply {background=pictogram(kind);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO}
    fun pictogram(kind:String):Drawable {
        // The same unmodified official source images are shared with the assets page.
        if(kind=="wechat" || kind=="alipay") {
            val asset=if(kind=="alipay")"alipay-square.png" else "$kind.png"
            context.assets.open("web/payment-brands/$asset").use {android.graphics.drawable.Drawable.createFromStream(it,kind)}?.let {return it}
        }
        net.ankio.ledger.data.AccountBanks.entries.firstOrNull {it.kind==kind}?.let {bank ->
            runCatching {context.assets.open("web/${bank.icon}").use {android.graphics.drawable.Drawable.createFromStream(it,bank.icon)}}.getOrNull()?.let {return it}
        }
        return object:Drawable() {
        val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=primary;style=Paint.Style.STROKE;strokeWidth=2f;strokeJoin=Paint.Join.ROUND}
        override fun draw(c:Canvas) = c.withTranslation(bounds.left.toFloat(), bounds.top.toFloat()) {
            if(kind=="receipt") {val scale=minOf(bounds.width(),bounds.height())/32f;c.translate((bounds.width()-32*scale)/2,(bounds.height()-32*scale)/2);c.scale(scale,scale)}
            else c.scale(bounds.width()/32f,bounds.height()/32f)
            if(kind=="receipt") {
                pen.strokeWidth=2.1f;pen.strokeCap=Paint.Cap.ROUND
                pen.shader=android.graphics.LinearGradient(0f,3f,0f,28f,
                    intArrayOf(ink,line),null,android.graphics.Shader.TileMode.CLAMP)
                c.drawRoundRect(3f,2.5f,23.5f,28f,2.7f,2.7f,pen)
                val wave=android.graphics.Path().apply {moveTo(8.3f,9.2f);cubicTo(10f,11.2f,11.2f,11.2f,12.8f,9.6f);cubicTo(14.2f,11.1f,15.5f,11.1f,17.2f,9.2f)}
                pen.shader=null;pen.color=ink;c.drawPath(wave,pen)
                pen.color=secondary;c.drawLine(8.3f,16.2f,16.5f,16.2f,pen)
                val seal=android.graphics.Path().apply {
                    moveTo(23.5f,17f);cubicTo(25.9f,16.8f,25.8f,18.7f,27.6f,19.5f)
                    cubicTo(29.9f,20.5f,31f,21.1f,30.1f,23.5f);cubicTo(31f,26f,30.6f,26.9f,28.5f,28.3f)
                    cubicTo(27.3f,30.8f,26.7f,31.4f,24.2f,30.7f);cubicTo(21.7f,31.4f,20.7f,30.9f,19.5f,28.5f)
                    cubicTo(17.1f,27.3f,16.8f,26.3f,17.5f,23.9f);cubicTo(16.9f,21.5f,17.6f,20.5f,19.9f,19.4f)
                    cubicTo(20.8f,17.2f,21.3f,16.6f,23.5f,17f);close()
                }
                pen.style=Paint.Style.FILL;pen.shader=android.graphics.LinearGradient(18f,17f,30f,31f,intArrayOf(primary,context.getColor(R.color.shizhang_caramel)),null,android.graphics.Shader.TileMode.CLAMP);c.drawPath(seal,pen)
                val star=android.graphics.Path().apply {for(i in 0 until 10) {val angle=-Math.PI/2+i*Math.PI/5;val radius=if(i%2==0)4.8 else 2.05;val x=(23.8+Math.cos(angle)*radius).toFloat();val y=(24.1+Math.sin(angle)*radius).toFloat();if(i==0)moveTo(x,y) else lineTo(x,y)};close()}
                pen.shader=null;pen.color=surface;c.drawPath(star,pen);pen.style=Paint.Style.STROKE
            }
            else if(kind=="merchant") {pen.color=secondary;c.drawRoundRect(5f,12f,27f,28f,2f,2f,pen);c.drawLine(4f,12f,8f,5f,pen);c.drawLine(8f,5f,24f,5f,pen);c.drawLine(24f,5f,28f,12f,pen);c.drawRect(13f,19f,19f,28f,pen)}
            else {c.drawRoundRect(3f,6f,29f,26f,5f,5f,pen);c.drawLine(3f,13f,29f,13f,pen);c.drawLine(8f,21f,16f,21f,pen)}
        }
        override fun setAlpha(a:Int){pen.alpha=a};override fun setColorFilter(f:android.graphics.ColorFilter?){pen.colorFilter=f};@Deprecated("Deprecated")override fun getOpacity()=PixelFormat.TRANSLUCENT
    }
    }
    fun symbol(kind:String):Drawable=object:Drawable() {
        private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply {color=if(kind=="check")primary else secondary;style=Paint.Style.STROKE;strokeWidth=1.8f;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
        override fun draw(canvas:Canvas) = canvas.withTranslation(bounds.left.toFloat(), bounds.top.toFloat()) {
            canvas.scale(bounds.width()/20f,bounds.height()/20f)
            when(kind) {
                "check"->{canvas.drawLine(4f,10f,8f,14f,pen);canvas.drawLine(8f,14f,16f,6f,pen)}
                else->{canvas.drawLine(5f,8f,10f,13f,pen);canvas.drawLine(10f,13f,15f,8f,pen)}
            }
        }
        override fun setAlpha(alpha:Int){pen.alpha=alpha}
        override fun setColorFilter(filter:android.graphics.ColorFilter?){pen.colorFilter=filter}
        @Deprecated("Deprecated in Java") override fun getOpacity()=PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth()=dp(16)
        override fun getIntrinsicHeight()=dp(16)
    }
}
