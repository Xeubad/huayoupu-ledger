package net.ankio.ledger.data

/** 与 Store 共用同一进程边界。配置只在短临界区内写入，迁移期间不排队补写。 */
internal class MigrationGate {
    companion object {
        val process = MigrationGate()
    }

    private val monitor = Any()
    @Volatile private var epoch = 0L
    @Volatile private var busy = false
    @Volatile var locked = false
        private set

    fun ticket(): Long? = epoch.takeIf { !busy && !locked }
    fun valid(issued: Long?): Boolean = issued != null && issued == ticket()

    fun write(ticket: Long? = ticket(), block: () -> Boolean): Boolean = synchronized(monitor) {
        valid(ticket) && block()
    }

    fun lock() = synchronized(monitor) { locked = true }

    fun <T> exclusive(block: () -> T): T {
        synchronized(monitor) {
            check(!busy && !locked) { "迁移中或恢复待复核" }
            busy = true
            epoch++
        }
        try {
            return block()
        } catch (failure: Throwable) {
            lock()
            throw failure
        } finally {
            busy = false
        }
    }
}
