plugins {
    id("com.android.application") version "9.3.1" apply false
    id("com.android.library") version "9.3.1" apply false
    // AGP 9 内置 Kotlin，Android 模块不再声明 kotlin("android")；JVM 模块需与内置 KGP 对齐。
    kotlin("jvm") version "2.2.10" apply false
}
