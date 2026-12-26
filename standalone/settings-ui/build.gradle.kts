plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}
val revision = System.getenv("GITHUB_SHA")
    ?: rootProject.file("source-revision.txt").takeIf { it.isFile }?.readText()?.trim().orEmpty()
require(revision.isEmpty() || revision.matches(Regex("[a-f0-9]{40,64}")))
android {
    namespace = "com.gernalix.common.settings"
    buildFeatures {
        compose = true
        buildConfig = true
    }
    defaultConfig {
        buildConfigField("String", "SOURCE_REVISION", "\"$revision\"")
    }
}
dependencies {
    api(project(":backup"))
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
