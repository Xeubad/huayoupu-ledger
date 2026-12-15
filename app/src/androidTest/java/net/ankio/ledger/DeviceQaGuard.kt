package net.ankio.ledger

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry

private const val DEVICE_QA_PACKAGE = "asia.xeu.shizhang.deviceqa"

internal fun requireDeviceQaTarget(context: Context) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    check(instrumentation.targetContext.packageName == DEVICE_QA_PACKAGE) {
        "测试目标必须是 $DEVICE_QA_PACKAGE，实际为 ${instrumentation.targetContext.packageName}"
    }
    check(context.packageName == DEVICE_QA_PACKAGE) {
        "测试上下文必须属于 $DEVICE_QA_PACKAGE，实际为 ${context.packageName}"
    }
    check(instrumentation.context.packageName == "$DEVICE_QA_PACKAGE.test") {
        "测试包必须是 $DEVICE_QA_PACKAGE.test，实际为 ${instrumentation.context.packageName}"
    }
}
