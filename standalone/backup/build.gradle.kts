plugins { id("com.android.library") }
android {
    namespace = "com.gernalix.common.backup"
    testOptions { unitTests.isIncludeAndroidResources = true }
    // The exported project contains the pinned upstream tree, including its licenses.
    val vendor = rootProject.file("third_party/kage/src/kotlin")
    check(vendor.isDirectory) { "Use the exported project with the pinned kage sources and licenses." }
    sourceSets.named("main") { kotlin.srcDir(vendor) }
}
dependencies {
    api(project(":storage"))
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation("at.favre.lib:hkdf:2.0.0")
    implementation("com.michael-bull.kotlin-result:kotlin-result:2.3.1")
}
