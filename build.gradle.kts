plugins {
    // AGP 9 内置 Kotlin（KGP 2.2.10），不再应用 org.jetbrains.kotlin.android。
    // Play Vitals 要求 AGP 9+ 的 R8 优化，同时 Gradle 升到 9.1.0。
    id("com.android.application") version "9.0.1" apply false
}
