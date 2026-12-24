plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

val personalHubVersion = rootProject.file("NV.txt").readText().trim().toInt()

// Only the maintainer's local builds know the host. Public QA uses fixtures.
val bankingHostFile = File(System.getProperty("user.home"), ".config/personalhub/banking-host")
val bankingHost = if (providers.environmentVariable("CI").orNull == "true" || !bankingHostFile.exists()) {
    "banking.invalid"
} else {
    bankingHostFile.readText().trim().also {
        require(it.length <= 253 && it.matches(Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}"""))) {
            "The local banking host must be a DNS name without a URL, port or credentials."
        }
    }
}

android {
    namespace = "com.gernalix.personalhub.soldi"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("int", "VERSION_CODE", personalHubVersion.toString())
        buildConfigField("String", "BANKING_HOST", "\"$bankingHost\"")
        buildConfigField("String", "VERSION_NAME", "\"$personalHubVersion\"")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
dependencies {
    implementation(project(":contracts:database"))
    implementation(project(":core:database"))
    implementation(project(":core:hub-context"))
    implementation(project(":core:alerts"))
    implementation(project(":core:ui"))
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.google.play.services.auth)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.onnxruntime.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime.retain)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.room.runtime)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
