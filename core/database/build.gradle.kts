plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}
android {
    namespace = "com.gernalix.personalhub.core.database"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        minSdk = 29
        val qaSuffix = providers.gradleProperty("personalhub.coreQaSuffix").getOrElse("")
        require(qaSuffix.isEmpty() || qaSuffix.matches(Regex("\\.qa[0-9]+"))) { "Core QA must use an isolated .qa<number> suffix" }
        testApplicationId = "com.gernalix.personalhub.core.database.test$qaSuffix"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") { kotlin.srcDir("third_party/kage/src/kotlin") }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
dependencies {
    implementation(project(":contracts:database"))
    api(libs.androidx.room.runtime)
    api(libs.androidx.room.ktx)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // Runtime dependencies of the pinned kage sources in third_party/kage.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation("at.favre.lib:hkdf:2.0.0")
    implementation("com.michael-bull.kotlin-result:kotlin-result:2.3.1")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
}
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

androidComponents { onVariants { variant ->
    variant.sources.assets?.addStaticSourceDirectory("schemas")
    val suffix = variant.name.replaceFirstChar { it.uppercase() }
    // Migration/transfer validation must package the schema from this compilation.
    tasks.matching { it.name == "merge${suffix}Assets" }.configureEach { dependsOn("ksp${suffix}Kotlin") }
} }
