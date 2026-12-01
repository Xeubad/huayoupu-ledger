package net.ankio.ledger.capture

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** Kept separate from package lookup: a known owner does not prove readable safe content. */
internal suspend fun readManualCapturePage(read:suspend ()->CaptureProbeResult<net.ankio.ledger.core.PaymentPage>):CaptureProbeResult<net.ankio.ledger.core.PaymentPage> =
    withTimeoutOrNull(2_600) {
        var result=CaptureProbeResult<net.ankio.ledger.core.PaymentPage>(null,"query_empty")
        repeat(8) { attempt ->
            result=read()
            val page=result.value
            // Never turn a sensitive page into permission by waiting for another page.
            if(page!=null && (net.ankio.ledger.core.CapturePrivacy.manualAllowed(page) ||
                    net.ankio.ledger.core.CapturePrivacy.sensitive(page) ||
                    !net.ankio.ledger.core.CapturePrivacy.manualPackageAllowed(page.packageName)))return@withTimeoutOrNull result
            if(result.outcome=="query_closed")return@withTimeoutOrNull result
            if(attempt<7)delay(150)
        }
        result
    }?:CaptureProbeResult(null,"query_timeout")

/** Window roots can briefly be absent during the first Activity transition. */
internal suspend fun resolveCaptureTarget(read: suspend () -> String?): String? = withTimeoutOrNull(3_000) {
    repeat(12) { attempt ->
        val pkg=read()
        if(net.ankio.ledger.core.CapturePrivacy.manualPackageAllowed(pkg)) return@withTimeoutOrNull pkg
        // A first window snapshot can still belong to the previous Activity. Retry it
        // within this shake; never accept that package as permission to capture.
        if(attempt<11) delay(180)
    }
    null
}

internal suspend fun resolveShortcutTarget(
    expectedWindow:Int,
    dismiss:suspend ()->Boolean,
    read:suspend ()->List<CaptureWindow>?
):CaptureWindow? = withTimeoutOrNull(3_000) {
    val before=read()?:return@withTimeoutOrNull null
    if(selectCaptureWindow(before)?.type!=android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM || !dismiss())
        return@withTimeoutOrNull null
    // 以时间上限等待面板退场，不要因查询较快而提前耗尽重试次数。
    while(currentCoroutineContext().isActive) {
        val windows=read()
        val target=windows?.let(::selectCaptureWindow)
        if(target?.type==android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
            // 面板收起后若焦点已交给其他窗口，即使同属一个应用也不继续。
            if(target.id!=expectedWindow)return@withTimeoutOrNull null
            if(windows.shortcutWindowClear(target))return@withTimeoutOrNull target
        }
        delay(120)
    }
    null
}
