package net.ankio.ledger.capture

import net.ankio.ledger.capture.RecognitionTiming.Stage
import org.junit.Assert.*
import org.junit.Test

class RecognitionBenchmarkTest {
    @Test fun fourGroupsUseNearestRankAndExcludeUnobservedFrames() {
        for (group in RecognitionBenchmark.Group.entries) {
            val benchmark = RecognitionBenchmark(group)
            for (i in 1..100) {
                var clock = 0L
                val timing = RecognitionTiming(0, 0) { clock }
                timing.enter(Stage.INFERENCE)
                clock += i
                timing.enter(Stage.FEEDBACK)
                clock += 10
                if (i == 100) timing.stop() else timing.visible()
                benchmark.record(timing.snapshot(), amountCorrect = i <= 97, merchantCorrect = i <= 93,
                    extraRecords = if (i == 1) 2 else 0, missed = i == 100, peakBytes = i * 1024L)
                if (i == 99) assertThrows(IllegalStateException::class.java) { benchmark.report() }
            }
            val result = benchmark.report()
            assertEquals(group, result.group)
            assertEquals(RecognitionBenchmark.Percentiles(100, 50, 95), result.stages[Stage.INFERENCE])
            assertFalse(result.stages.containsKey(Stage.INITIALIZATION))
            assertEquals(RecognitionBenchmark.Percentiles(99, 60, 105), result.endToEnd)
            assertEquals(0.97, result.amountAccuracy, 0.00001)
            assertEquals(0.93, result.merchantAccuracy, 0.00001)
            assertEquals(2, result.extraRecords)
            assertEquals(1, result.missed)
            assertEquals(102400L, result.peakBytes)
        }
    }
}
