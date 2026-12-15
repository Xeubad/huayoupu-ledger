package net.ankio.ledger.capture

import kotlinx.coroutines.CancellationException

/** 截图请求只取一次代次。开关重新打开也不能恢复旧请求的授权。 */
internal class RecognitionAuthorization(
    private val channelGeneration: () -> Long,
    private val sessionGeneration: () -> Long,
    private val permitted: () -> Boolean
) {
    private val channel = channelGeneration()
    private val session = sessionGeneration()

    fun valid() = permitted() && channelGeneration() == channel && sessionGeneration() == session

    fun persist(acquiring: () -> Boolean, save: () -> Boolean) {
        requireRecognitionActive { acquiring() && valid() }
        if (!save()) throw CancellationException("识别记录已删除")
        requireRecognitionActive { acquiring() && valid() }
    }
}

internal inline fun requireRecognitionActive(allowed: () -> Boolean) {
    if (!allowed()) throw CancellationException("识别授权已关闭")
}
