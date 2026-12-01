package net.ankio.ledger.ui

import android.content.Intent
import android.net.Uri
import android.os.Build

/** 从系统分享 intent 里取出图片 Uri，只取第一张。
 *  各应用传法不一致：ACTION_SEND 用 EXTRA_STREAM 单个 Uri，ACTION_SEND_MULTIPLE 用列表，
 *  个别应用只填 ClipData，所以三条路都要兜底。 */
internal fun shareUris(intent: Intent): List<Uri> {
    val action = intent.action
    val fromExtra: List<Uri> = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.streamExtra())
        Intent.ACTION_SEND_MULTIPLE -> intent.streamExtras()
        else -> emptyList()
    }
    if (fromExtra.isNotEmpty()) return fromExtra
    // ClipData 兜底：有些应用分享时不写 EXTRA_STREAM
    val clip = intent.clipData ?: return emptyList()
    return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
}

private fun Intent.streamExtra(): Uri? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(Intent.EXTRA_STREAM)

private fun Intent.streamExtras(): List<Uri> =
    if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
    else @Suppress("DEPRECATION") getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
