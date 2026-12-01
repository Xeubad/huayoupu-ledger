package net.ankio.ledger.capture

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import net.ankio.ledger.ledger

/** A momentary action. Listening to the panel must never start a capture. */
class BillRecognitionTile:TileService() {
    override fun onStartListening() {
        qsTile?.apply { state=Tile.STATE_INACTIVE;updateTile() }
    }

    override fun onTileAdded() {
        if(Build.VERSION.SDK_INT>=31 && ledger.channels.permitted(ChannelSettings.Channel.OCR)) {
            ledger.channels.setShortcutEnabled(true)
            ScreenCaptureService.current?.refreshShortcutWindow()
            CaptureRuntime.refreshHealth()
        }
    }

    override fun onTileRemoved() {
        ledger.channels.setShortcutEnabled(false)
        ScreenCaptureService.current?.cancelShortcut() ?: ledger.captureQueue.cancelShortcut()
        CaptureRuntime.refreshHealth()
        ledger.changed()
    }

    override fun onClick() {
        val service=ScreenCaptureService.current
        val message=when {
            Build.VERSION.SDK_INT<31 -> "需要 Android 12 或更新版本，请使用摇一摇或导入截图"
            isLocked -> "请先解锁手机，再打开账单详情识别"
            !ledger.channels.shortcutEnabled() || !ledger.channels.permitted(ChannelSettings.Channel.OCR) -> "请到花有谱「我的 → 控制中心识别」完成设置"
            service==null -> "页面识别服务尚未连接，请检查系统无障碍设置"
            else -> { service.captureOnShortcut();return }
        }
        Toast.makeText(this,message,Toast.LENGTH_LONG).show()
    }
}
