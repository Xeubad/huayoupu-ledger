package net.ankio.ledger.capture

import net.ankio.ledger.capture.RecognitionTiming.Stage

/** 每组独立统计合成成功页。准确率以应记笔数为分母，缺失的阶段不补零。 */
internal class RecognitionBenchmark(private val group: Group) {
    enum class Group { COLD_SINGLE, COLD_SERIES, WARM_SINGLE, WARM_SERIES }
    data class Percentiles(val count: Int, val p50Ms: Long, val p95Ms: Long)
    data class Report(
        val group: Group, val count: Int, val stages: Map<Stage, Percentiles>,
        val endToEnd: Percentiles?, val amountAccuracy: Double, val merchantAccuracy: Double,
        val extraRecords: Int, val missed: Int, val peakBytes: Long
    )

    private val samples = mutableListOf<RecognitionTiming.Sample>()
    private var amounts = 0
    private var merchants = 0
    private var extras = 0
    private var misses = 0
    private var peak = 0L

    fun record(sample: RecognitionTiming.Sample, amountCorrect: Boolean, merchantCorrect: Boolean,
               extraRecords: Int, missed: Boolean, peakBytes: Long) {
        require(extraRecords >= 0 && peakBytes > 0)
        samples.add(sample)
        if (missed) misses++ else {
            if (amountCorrect) amounts++
            if (merchantCorrect) merchants++
        }
        extras += extraRecords
        peak = maxOf(peak, peakBytes)
    }

    fun report(): Report {
        val count = samples.size
        check(count >= 100)
        val stages = samples.flatMap { it.durationsMs.entries }
            .groupBy({ it.key }, { it.value }).mapValues { percentiles(it.value) }
        val complete = samples.mapNotNull { it.endToEndMs }
        return Report(group, count, stages, complete.takeIf { it.isNotEmpty() }?.let(::percentiles),
            amounts.toDouble() / count, merchants.toDouble() / count, extras, misses, peak)
    }

    private fun percentiles(values: List<Long>): Percentiles {
        val sorted = values.sorted()
        fun rank(percent: Int) = sorted[(sorted.size * percent - 1) / 100]
        return Percentiles(sorted.size, rank(50), rank(95))
    }
}
