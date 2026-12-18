package net.ankio.ledger.ocr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToLong

/** models.dev 的单模型价格（美元 / 百万 tokens）。 */
data class ModelDevPrice(val inputUsdPer1M: Double, val outputUsdPer1M: Double, val matchedId: String)

fun interface ModelsDevTransport {
    suspend fun get(url: String, ifNoneMatch: String?): FetchResult

    data class FetchResult(val statusCode: Int, val body: String, val etag: String?)
}

/**
 * 按需从 https://models.dev/api.json 查询当前已保存模型的价格：
 * - 只在用户保存模型配置或手动点击同步时触发，不在后台全量拉取/落盘。
 * - 使用 ETag (If-None-Match) 与 7 天本地新鲜度窗口减少流量；解析后只保留当前命中模型的单价。
 */
class ModelsDevPricing(
    context: Context,
    private val transport: ModelsDevTransport = HttpModelsDevTransport(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val prefs = context.applicationContext.getSharedPreferences("models_dev_pricing", Context.MODE_PRIVATE)

    suspend fun syncOnSaveIfNeeded(
        providerId: String,
        model: String,
        usageStore: AiTokenUsageStore,
        force: Boolean = false,
    ): SyncOutcome {
        val cleanModel = model.trim()
        if (cleanModel.isEmpty()) return SyncOutcome(updated = false, message = "请先填写模型名称")

        val now = clock()
        val lastModel = prefs.getString(KEY_LAST_MODEL, "") ?: ""
        val lastProvider = prefs.getString(KEY_LAST_PROVIDER, "") ?: ""
        val lastCheckedAt = prefs.getLong(KEY_LAST_CHECKED_AT, 0L)
        if (!force && lastModel == cleanModel && lastProvider == providerId &&
            lastCheckedAt > 0L && now - lastCheckedAt < REFRESH_WINDOW_MS
        ) {
            return SyncOutcome(updated = false, message = "当前模型价格近期已同步")
        }

        val etag = if (force) null else prefs.getString(KEY_ETAG, null)
        val result = transport.get(API_URL, etag)
        if (result.statusCode == 304) {
            prefs.edit()
                .putLong(KEY_LAST_CHECKED_AT, now)
                .putString(KEY_LAST_MODEL, cleanModel)
                .putString(KEY_LAST_PROVIDER, providerId)
                .apply()
            return SyncOutcome(updated = false, message = "models.dev 价格未变更")
        }
        if (result.statusCode !in 200..299 || result.body.isBlank()) {
            throw java.io.IOException("models.dev 返回 HTTP ${result.statusCode}")
        }

        val price = findModelPrice(result.body, providerId, cleanModel)
        prefs.edit().apply {
            if (!result.etag.isNullOrBlank()) putString(KEY_ETAG, result.etag)
            putLong(KEY_LAST_CHECKED_AT, now)
            putString(KEY_LAST_MODEL, cleanModel)
            putString(KEY_LAST_PROVIDER, providerId)
        }.apply()

        if (price == null) {
            return SyncOutcome(updated = false, message = "models.dev 暂未收录 $cleanModel 的价格")
        }

        val inputYuan = round4(price.inputUsdPer1M * USD_TO_CNY)
        val outputYuan = round4(price.outputUsdPer1M * USD_TO_CNY)
        val currentCap = usageStore.snapshot().optLong("monthlyCap", 0L).coerceAtLeast(0L)
        usageStore.savePricingAndCap(inputYuan, outputYuan, currentCap)
        return SyncOutcome(
            updated = true,
            inputYuanPer1M = inputYuan,
            outputYuanPer1M = outputYuan,
            message = "已按 models.dev 更新 $cleanModel 单价（¥$inputYuan / ¥$outputYuan 每百万）",
        )
    }

    data class SyncOutcome(
        val updated: Boolean,
        val inputYuanPer1M: Double = 0.0,
        val outputYuanPer1M: Double = 0.0,
        val message: String,
    )

    companion object {
        const val API_URL = "https://models.dev/api.json"
        const val USD_TO_CNY = 7.2
        private const val REFRESH_WINDOW_MS = 7L * 86_400_000L
        private const val KEY_ETAG = "etag"
        private const val KEY_LAST_CHECKED_AT = "last_checked_at"
        private const val KEY_LAST_MODEL = "last_model"
        private const val KEY_LAST_PROVIDER = "last_provider"

        private val PROVIDER_ALIASES = mapOf(
            "openai" to listOf("openai"),
            "deepseek" to listOf("deepseek"),
            "dashscope" to listOf("alibaba", "alibaba-cn"),
            "zhipu" to listOf("zhipuai"),
            "ark" to listOf("volcengine"),
            "openrouter" to listOf("openrouter"),
        )

        /** 仅从响应体中提取目标模型的输入/输出价格（USD/1M），不保留其余目录。 */
        internal fun findModelPrice(rawJson: String, providerId: String, model: String): ModelDevPrice? {
            val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val target = model.trim()
            if (target.isEmpty()) return null
            val shortTarget = target.substringAfterLast('/')

            val preferredProviders = PROVIDER_ALIASES[providerId].orEmpty()
            for (pid in preferredProviders) {
                val models = root.optJSONObject(pid)?.optJSONObject("models") ?: continue
                matchInModels(models, target, shortTarget)?.let { return it }
            }

            val keys = root.keys()
            while (keys.hasNext()) {
                val pid = keys.next()
                if (pid in preferredProviders) continue
                val models = root.optJSONObject(pid)?.optJSONObject("models") ?: continue
                matchInModels(models, target, shortTarget)?.let { return it }
            }
            return null
        }

        private fun matchInModels(models: JSONObject, target: String, shortTarget: String): ModelDevPrice? {
            val candidates = listOf(target, shortTarget).distinct()
            for (candidate in candidates) {
                extractCost(models.optJSONObject(candidate), candidate)?.let { return it }
            }
            val keys = models.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                if (id.equals(target, ignoreCase = true) ||
                    id.substringAfterLast('/').equals(shortTarget, ignoreCase = true)
                ) {
                    extractCost(models.optJSONObject(id), id)?.let { return it }
                }
            }
            return null
        }

        private fun extractCost(modelObj: JSONObject?, id: String): ModelDevPrice? {
            val cost = modelObj?.optJSONObject("cost") ?: return null
            val input = cost.optDouble("input", Double.NaN)
            val output = cost.optDouble("output", Double.NaN)
            if (!input.isFinite() || !output.isFinite() || input < 0.0 || output < 0.0) return null
            return ModelDevPrice(input, output, id)
        }

        private fun round4(value: Double): Double = (value * 10000.0).roundToLong() / 10000.0
    }
}

private class HttpModelsDevTransport(private val timeoutMs: Int = 15_000) : ModelsDevTransport {
    override suspend fun get(url: String, ifNoneMatch: String?): ModelsDevTransport.FetchResult = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            if (!ifNoneMatch.isNullOrBlank()) setRequestProperty("If-None-Match", ifNoneMatch)
        }
        try {
            val code = connection.responseCode
            val etag = connection.getHeaderField("ETag")
            val body = if (code in 200..299) {
                connection.inputStream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            } else {
                ""
            }
            ModelsDevTransport.FetchResult(code, body, etag)
        } finally {
            connection.disconnect()
        }
    }
}
