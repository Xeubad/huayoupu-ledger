package net.ankio.ledger.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import net.ankio.ledger.R

/**
 * 向系统分享面板发布「直接分享」目标。
 *
 * 系统不允许应用指定自己在分享列表中的位置，唯一能靠前的方式是发布一个长效快捷方式，
 * 由系统按使用频率把它放进分享面板顶部那一行。intent 必须能解析到本应用带 SEND 过滤器的
 * activity，因此这里指向 manifest 里的 ShareRecognition alias，并保持图片类型一致。
 */
object ShareTargets {
    private const val ID = "share_recognition"

    fun publish(context: Context) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            setClassName(context.packageName, "net.ankio.ledger.ShareRecognition")
            type = "image/*"
        }
        val shortcut = ShortcutInfoCompat.Builder(context, ID)
            .setShortLabel("花有谱识别")
            .setLongLabel("用花有谱识别这张图片")
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent)
            // Android 11 起只有 long-lived 快捷方式才会被当作分享目标
            .setLongLived(true)
            .build()
        // 部分 ROM 会限制快捷方式数量或直接在后台拒绝，失败不影响应用启动
        runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }
    }
}
