plugins {
    alias(libs.plugins.android.application)
}

check(System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
    System.getenv("GITHUB_REPOSITORY") == "gernalix/PersonalHub")

// AndroidTest normally shares its target's classpath. The frozen QA app has
// already undergone R8, so package the test runtime independently instead.
android {
    namespace = "com.gernalix.personalhub.qa90.test"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        applicationId = "com.gernalix.personalhub.qa90.test"
        minSdk = 29
        targetSdk = 37
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.junit)
    implementation(libs.androidx.test.core)
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.uiautomator)
    implementation(libs.junit)
}
