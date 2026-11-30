plugins { alias(libs.plugins.kotlin.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(libs.coroutines)
    implementation(libs.json)
    implementation(libs.apksig)
    testImplementation(libs.junit)
}
