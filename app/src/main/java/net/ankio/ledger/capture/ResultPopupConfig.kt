package net.ankio.ledger.capture

import android.content.Context
import net.ankio.ledger.data.MigrationGate
import android.annotation.SuppressLint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt

internal enum class ResultTemplate { A, B, C }
internal enum class ResultSize { SMALL, STANDARD, LARGE }

internal data class ResultStyle(
    val size: ResultSize,
    val widthPercent: Int,
    val textSp: Int,
    val radiusDp: Int,
    val durationSeconds: Int,
)

internal data class ResultPopupConfig(
    val selected: ResultTemplate,
    val a: ResultStyle,
    val b: ResultStyle,
    val c: ResultStyle,
) {
    fun style(template: ResultTemplate = selected): ResultStyle = when (template) {
        ResultTemplate.A -> a
        ResultTemplate.B -> b
        ResultTemplate.C -> c
    }

    fun withStyle(template: ResultTemplate, style: ResultStyle): ResultPopupConfig = when (template) {
        ResultTemplate.A -> copy(a = style)
        ResultTemplate.B -> copy(b = style)
        ResultTemplate.C -> copy(c = style)
    }

    fun encode(): String {
        val data = JSONObject().put("selected", selected.name)
        for (template in ResultTemplate.entries) {
            val style = style(template)
            data.put(template.name, JSONObject()
                .put("size", style.size.name)
                .put("widthPercent", style.widthPercent)
                .put("textSp", style.textSp)
                .put("radiusDp", style.radiusDp)
                .put("durationSeconds", style.durationSeconds))
        }
        return data.toString()
    }

    companion object {
        fun defaultStyle(template: ResultTemplate): ResultStyle = when (template) {
            ResultTemplate.A -> ResultStyle(ResultSize.STANDARD, 70, 16, 32, 6)
            ResultTemplate.B -> ResultStyle(ResultSize.STANDARD, 85, 16, 20, 6)
            ResultTemplate.C -> ResultStyle(ResultSize.STANDARD, 95, 16, 16, 6)
        }

        fun defaults(): ResultPopupConfig = ResultPopupConfig(
            ResultTemplate.B, defaultStyle(ResultTemplate.A), defaultStyle(ResultTemplate.B), defaultStyle(ResultTemplate.C),
        )

        fun decode(raw: String?): ResultPopupConfig {
            val data = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return defaults()
            val selected = ResultTemplate.entries.firstOrNull { it.name == data.opt("selected") } ?: ResultTemplate.B
            fun read(template: ResultTemplate): ResultStyle {
                val fallback = defaultStyle(template)
                val item = data.optJSONObject(template.name) ?: return fallback
                fun number(key: String, range: IntRange, default: Int) =
                    (item.opt(key) as? Int)?.takeIf { it in range } ?: default
                return ResultStyle(
                    ResultSize.entries.firstOrNull { it.name == item.opt("size") } ?: fallback.size,
                    number("widthPercent", 60..100, fallback.widthPercent),
                    number("textSp", 14..22, fallback.textSp),
                    number("radiusDp", 8..32, fallback.radiusDp),
                    number("durationSeconds", 3..15, fallback.durationSeconds),
                )
            }
            return ResultPopupConfig(selected, read(ResultTemplate.A), read(ResultTemplate.B), read(ResultTemplate.C))
        }
    }
}

internal class ResultPopupPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("result_popup", Context.MODE_PRIVATE)

    fun load(): ResultPopupConfig = synchronized(lock) {
        ResultPopupConfig.decode(preferences.all[KEY] as? String)
    }

    suspend fun save(config: ResultPopupConfig): Boolean {
        val gate = MigrationGate.process
        val ticket = gate.ticket() ?: return false
        return withContext(Dispatchers.IO) {
            gate.write(ticket) {
                synchronized(lock) {
                    val previous = preferences.all[KEY] as? String
                    if (write(config.encode())) true else {
                        // commit 失败时 SharedPreferences 的进程内值也可能已经更新。
                        write(previous)
                        false
                    }
                }
            }
        }
    }

    // KTX edit(commit = true) 返回 Unit，回滚需要原始 commit 的布尔结果。
    @SuppressLint("UseKtx")
    private fun write(value: String?): Boolean = runCatching {
        preferences.edit().putString(KEY, value).commit()
    }.getOrDefault(false)

    private companion object {
        const val KEY = "snapshot"
        val lock = Any()
    }
}

internal fun resultVerticalGap(available: Int, minimum: Int, preferred: Int): Int =
    (available - minimum).coerceIn(0, preferred)

internal fun resultWidth(safeWidth: Int, style: ResultStyle, minimum: Int): Int =
    (safeWidth * style.widthPercent / 100f).roundToInt().coerceAtLeast(minimum).coerceAtMost(safeWidth)

internal fun resultRadius(radius: Int, width: Int, height: Int): Float = minOf(radius.toFloat(), width / 2f, height / 2f)

internal fun resultPickerHeight(content: Int, error: Int, action: Int, footer: Int, limit: Int): Int =
    (content - maxOf(action, error) - footer).coerceAtLeast(minOf(action, content - footer - action)).coerceIn(0, limit)

internal class ResultExpansion {
    var expanded = false
        private set

    fun toggle() { expanded = !expanded }
}

/** 触摸与面板可以重叠。只有最后一个暂停原因消失时才重新起表。 */
internal class ResultCountdown(private val duration: Long) {
    private var touching = false
    private var selecting = false
    private var deadline: Long? = null
    private var frozen = duration
    val paused get() = touching || selecting

    fun start(now: Long) {
        if (deadline != null) return
        deadline = now + duration
    }

    fun remaining(now: Long): Long = if (paused) frozen else deadline?.let { (it - now).coerceAtLeast(0) } ?: duration

    fun touch(down: Boolean, now: Long) {
        frozen = remaining(now)
        touching = down
        if (!paused) deadline = now + frozen
    }

    fun panel(open: Boolean, now: Long) {
        frozen = if (!open && selecting) duration else remaining(now)
        selecting = open
        if (!paused) deadline = now + frozen
    }
}
