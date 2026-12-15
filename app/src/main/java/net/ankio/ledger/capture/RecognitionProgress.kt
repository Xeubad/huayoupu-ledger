package net.ankio.ledger.capture

/** 系统进度通知共用一个 ID。主线程按实际发布顺序维护所有权，服务重连也不能复用旧凭据。 */
internal object RecognitionProgress {
    data class Owner(val taskId: Long, val generation: Int, val publisher: Any)
    private var current: Owner? = null

    fun display(owner: Owner?) {
        current = owner
    }

    fun withdraw(owner: Owner): Boolean {
        if (current != owner) return false
        current = null
        return true
    }
}
