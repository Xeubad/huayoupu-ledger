package net.ankio.ledger.capture

import android.view.accessibility.AccessibilityWindowInfo

/** Only window ownership is inspected; no view text is needed to select a capture target. */
internal data class CaptureWindow(val id:Int,val type:Int,val active:Boolean,val focused:Boolean,val layer:Int,val packageName:String?,
    val pictureInPicture:Boolean=false,val bounds:android.graphics.Rect?=null)

internal fun List<CaptureWindow>.shortcutWindowClear(target:CaptureWindow):Boolean {
    if(!target.focused || !target.active)return false
    return none { window ->
        if(window.id==target.id || window.layer<=target.layer)return@none false
        val bounds=window.bounds
        val targetBounds=target.bounds
        if(window.active || window.focused || bounds==null || targetBounds==null)return@none true
        if(!android.graphics.Rect.intersects(bounds,targetBounds))return@none false
        // 收起动画中控制中心可能已经失焦。只放行屏幕边缘的窄条系统窗口。
        window.type!=AccessibilityWindowInfo.TYPE_SYSTEM || bounds.height()>targetBounds.height()/10 ||
            bounds.top>targetBounds.top && bounds.bottom<targetBounds.bottom
    }
}

internal fun selectCaptureWindow(windows:List<CaptureWindow>):CaptureWindow? {
    val candidates=windows.filter { !it.pictureInPicture && it.type in setOf(AccessibilityWindowInfo.TYPE_APPLICATION,AccessibilityWindowInfo.TYPE_SYSTEM) }
    return candidates.filter { it.focused }.maxByOrNull { it.layer }
        ?:candidates.filter { it.active }.maxByOrNull { it.layer }
}

internal fun captureForegroundPackage(windows:List<CaptureWindow>,activeRoot:String?,knownWindows:Map<Int,String> = emptyMap()):String? {
    if(windows.isEmpty())return activeRoot
    val current=selectCaptureWindow(windows) ?:return null
    if(current.type!=AccessibilityWindowInfo.TYPE_APPLICATION)return "com.android.systemui"
    // A cached event is useful only for this same, currently focused/active window ID.
    // Never authorize a visible background window or a stale root from another window.
    return current.packageName ?:knownWindows[current.id]
}
