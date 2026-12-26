import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// A production distributor pins the read-only base externally. A public runner never has a live route.
val pinned = if (System.getenv("GITHUB_ACTIONS") == "true") "" else
    providers.gradleProperty("soldiMobileBase").orNull.orEmpty()
if (pinned.isNotEmpty()) {
    val value = URI(pinned)
    require(value.scheme == "https" && value.host != null && value.port == -1 && value.rawUserInfo == null &&
        value.rawQuery == null && value.rawFragment == null && value.normalize() == value &&
        value.rawPath.matches(Regex("(/[a-zA-Z0-9_-]+)*/api/v1")) && value.rawAuthority == value.host)
}
android {
    buildFeatures { compose = true; buildConfig = true }
    defaultConfig {
        buildConfigField("String", "BANK_SERVICE", "\"$pinned\"")
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
