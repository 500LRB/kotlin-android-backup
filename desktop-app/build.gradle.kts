import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":foundation"))
    implementation(compose.desktop.currentOs)
    implementation(libs.material3)
    implementation(libs.apkParser)
    implementation(libs.coroutines)
    testImplementation(libs.junit)
    testImplementation(libs.compose.ui.test.junit4)
    constraints {
        testImplementation(libs.guava) {
            because("Compose UI tests transitively select Guava versions affected by CVE-2020-8908, CVE-2023-2976, and CVE-2026-102554")
        }
    }
}

compose.desktop {
    application {
        mainClass = "local.androidbackup.desktop.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi)
            packageName = "android-backup"
            packageVersion = "0.1.0"
        }
    }
}
