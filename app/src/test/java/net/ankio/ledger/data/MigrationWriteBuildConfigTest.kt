package net.ankio.ledger.data

import net.ankio.ledger.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class MigrationWriteBuildConfigTest {
    @Test fun nativeGateUsesGeneratedFlag() {
        assertEquals(BuildConfig.LEDGER_MIGRATION_WRITES, MIGRATION_WRITES_ENABLED)
    }

    @Test fun flagMatchesBuildVariantAndExplicitMatrixExpectation() {
        val sandboxDebug = BuildConfig.BUILD_TYPE == "debug" &&
            BuildConfig.APPLICATION_ID == "asia.xeu.shizhang.deviceqa"
        // 正式包（debug 与 release）开启迁移写入；隔离 QA 沙盒默认关闭，仅显式传参时开启。
        // 矩阵命令可传入独立期望，分别检验 QA 默认关态和显式开态。
        val expected = System.getenv("LEDGER_TEST_EXPECT_MIGRATION_WRITES")?.toBooleanStrict() ?: !sandboxDebug
        assertEquals(expected, BuildConfig.LEDGER_MIGRATION_WRITES)
    }
}
