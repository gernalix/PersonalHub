import com.android.build.api.artifact.SingleArtifact
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.gradle.api.configuration.BuildFeatures
import javax.inject.Inject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

abstract class SigningBuildFeatureAccess @Inject constructor(val features: BuildFeatures)

@Suppress("UNCHECKED_CAST")
val canonicalSigningValues = rootProject.extra["canonicalSigningValues"] as Map<String, String>
val playSigningSelected = rootProject.extra["playSigningSelected"] as Boolean
val cloudQaSigning = rootProject.extra["cloudQaSigning"] as Boolean
val hasCanonicalSigning = canonicalSigningValues.size == 4 && canonicalSigningValues.values.all { it.isNotBlank() }
val requestedTaskNames = gradle.startParameter.taskNames
    .map { it.substringAfterLast(":").lowercase() }
val signingArtifactRequested = requestedTaskNames.any { name ->
    name == "build" || name == "assemble" ||
        listOf("assemble", "bundle", "package", "install", "connected").any(name::startsWith) ||
        name.contains("androidtest")
}
val allowUnsignedPlayBundle = providers.gradleProperty("personalhub.allowUnsignedPlayBundle")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
val unsignedPlayPreflightTasks = setOf("processplaymainmanifest", "lintplay", "bundleplay")
val unsignedPlayBundlePreflight = allowUnsignedPlayBundle.get() &&
    "bundleplay" in requestedTaskNames &&
    requestedTaskNames.all { it in unsignedPlayPreflightTasks }
val allowCiEmulatorDebug = providers.gradleProperty("personalhub.allowCiEmulatorDebug")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
val ciLibraryTestPreparation = gradle.startParameter.taskNames.isNotEmpty() &&
    gradle.startParameter.taskNames.all { it in setOf(
        ":feature:luoghi:assembleDebugAndroidTest",
        ":feature:multitimetracker:assembleDebugAndroidTest",
        ":core:database:assembleDebugAndroidTest",
    ) }
val ciDebugInstrumentation = allowCiEmulatorDebug.get() &&
    System.getenv("CI")?.equals("true", ignoreCase = true) == true &&
    requestedTaskNames.isNotEmpty() &&
    (ciLibraryTestPreparation || requestedTaskNames.all {
        it == "connecteddebugandroidtest" || it == "connectedqaandroidtest" ||
            it == "assembleqa" || it == "assembleqaandroidtest"
    })
if (signingArtifactRequested && !unsignedPlayBundlePreflight && !ciDebugInstrumentation && !cloudQaSigning) {
    require(hasCanonicalSigning) {
        "APK/AAB/device tasks require the selected 1Password signing profile and all ANDROID_SHARED_* fields. " +
            "Only the isolated QA build, the Play preflight, or the legacy emulator test build may opt out of canonical signing."
    }
    require(!objects.newInstance<SigningBuildFeatureAccess>().features.configurationCache.active.get()) {
        "Signed APK/AAB/device tasks require --no-configuration-cache."
    }
}
if (hasCanonicalSigning) {
    val store = File(canonicalSigningValues.getValue("ANDROID_SHARED_STORE_FILE")!!)
    require(store.isFile && store.canRead()) { "Canonical Android signing keystore is missing or unreadable." }
    require(
        Files.getPosixFilePermissions(store.toPath()) == setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
        ),
    ) { "Canonical Android signing keystore must have mode 0600." }
}

val nvText = rootProject.file("NV.txt").readText()
require(Regex("[1-9][0-9]*\\n").matches(nvText)) { "NV.txt must contain a positive integer followed by one LF." }
val appVersion = nvText.trim().toInt()
val realPersonalHubPackage = "com.gernalix.personalhub"
val isolatedBenchmarkPackage = "$realPersonalHubPackage.benchmarktarget"
val realPackageDestructiveOptIn = providers.gradleProperty("personalhub.allowRealPackageDestructive")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

android {
    namespace = "com.gernalix.personalhub"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    signingConfigs {
        create("canonicalShared") {
            if (hasCanonicalSigning) {
                storeFile = file(canonicalSigningValues.getValue("ANDROID_SHARED_STORE_FILE")!!)
                storePassword = canonicalSigningValues.getValue("ANDROID_SHARED_STORE_PASSWORD")
                keyAlias = canonicalSigningValues.getValue("ANDROID_SHARED_KEY_ALIAS")
                keyPassword = canonicalSigningValues.getValue("ANDROID_SHARED_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.gernalix.personalhub"
        minSdk = 29
        targetSdk = 37
        buildConfigField("int", "NV", appVersion.toString())
        versionCode = appVersion
        versionName = appVersion.toString()
        testInstrumentationRunner = providers.gradleProperty("personalhub.frameworkRunner").getOrElse("androidx.test.runner.AndroidJUnitRunner")
    }

    androidResources {
        localeFilters += listOf("en")
    }

    testBuildType = providers.gradleProperty("personalhub.testBuildType").getOrElse("debug")

    buildTypes {
        debug {
            if (hasCanonicalSigning) signingConfig = signingConfigs.getByName("canonicalShared")
            // Final Pixel delivery uses the existing R8/signing pipeline; worker/test builds stay unchanged.
            if (providers.gradleProperty("personalhub.minifiedDebug").getOrElse("false").toBoolean()) {
                // AGP disables optimization/obfuscation when debuggable remains true.
                // Only the final opt-in is optimized; ordinary debug stays debuggable.
                isDebuggable = false
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
        }
        release {
            if (hasCanonicalSigning) signingConfig = signingConfigs.getByName("canonicalShared")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("play") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            // A Play artifact must never silently inherit the private/debug certificate.
            signingConfig = if (hasCanonicalSigning && playSigningSelected) signingConfigs.getByName("canonicalShared") else null
            isDebuggable = false
        }
        create("qa") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
            val qaSuffix = providers.gradleProperty("personalhub.qaSuffix").getOrElse(".qa")
            require(qaSuffix.matches(Regex("\\.qa[0-9]*"))) { "QA suffix must remain an isolated .qa package" }
            val pixelQa = providers.gradleProperty("personalhub.pixelQa").orNull == "true"
            val cloudQaX86 = providers.gradleProperty("personalhub.cloudQaX86").orNull == "true"
            require(!cloudQaX86 || (cloudQaSigning && !pixelQa)) {
                "personalhub.cloudQaX86 requires -Ppersonalhub.cloudQa=true and cannot be combined with pixelQa."
            }
            applicationIdSuffix = qaSuffix
            // QA supports 32-bit devices, the physical Pixel arm64, and the x86_64 emulator.
            // Ordinary QA stays debuggable even when the final debug opt-in is set.
            // Only the separate framework test can request a minified QA clone.
            val frozen = providers.gradleProperty("personalhub.cloudQaR8").orNull == "true"
            if (frozen) {
                require(cloudQaX86 && qaSuffix == ".qa90" &&
                    gradle.startParameter.taskNames == listOf(":app:assembleQa") &&
                    providers.environmentVariable("GITHUB_REPOSITORY").orNull == "gernalix/PersonalHub" &&
                    providers.environmentVariable("RUNNER_ENVIRONMENT").orNull == "github-hosted")
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
            isDebuggable = !frozen
            isMinifyEnabled = frozen
            isShrinkResources = frozen
            ndk {
                abiFilters += when {
                    cloudQaX86 -> listOf("x86_64")
                    pixelQa -> listOf("arm64-v8a")
                    else -> listOf("armeabi-v7a", "arm64-v8a", "x86_64")
                }
            }
        }
        // The offline review app is opt-in. Never add its data or permissions to a regular build.
        if (providers.gradleProperty("personalhub.previewB").orNull == "true") {
            create("previewB") {
                initWith(getByName("debug"))
                matchingFallbacks += listOf("debug")
                applicationIdSuffix = ".previewb"
                isDebuggable = false
                isMinifyEnabled = false
                isShrinkResources = false
                ndk { abiFilters += "arm64-v8a" }
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            applicationIdSuffix = ".benchmarktarget"
            if (hasCanonicalSigning) signingConfig = signingConfigs.getByName("canonicalShared")
            if (cloudQaSigning) {
                signingConfig = signingConfigs.getByName("debug")
                ndk { abiFilters += "x86_64" }
            }
            isDebuggable = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    sourceSets {
        named("androidTest") {
            kotlin.srcDir("src/reviewData/java")
            if (providers.gradleProperty("personalhub.cloudQaLinks").orNull == "true") {
                check(cloudQaSigning && providers.gradleProperty("personalhub.cloudQaX86").orNull == "true" &&
                    System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
                    System.getenv("GITHUB_REPOSITORY") == "gernalix/PersonalHub" &&
                    System.getenv("PH_SUITE") == "workflowy")
                manifest.srcFile("src/ciLinksTest/AndroidManifest.xml")
                java.srcDir("src/ciLinksTest/java")
            }
        }
        named("qa") { kotlin.srcDir("src/reviewTags/java") }
        if (providers.gradleProperty("personalhub.previewB").orNull == "true") {
            named("previewB") {
                kotlin.srcDir("src/reviewData/java")
                kotlin.srcDir("src/reviewTags/java")
            }
        }
        named("testDebug") {
            assets.directories.add(rootProject.file("core/database/src/main/assets").absolutePath)
        }
    }
}

composeCompiler {
    // Places6 includes pre-obfuscated Compose methods that the optional group-key
    // mapping collector cannot tokenize. Keep standard R8 class/line mappings and
    // optimization; disable only this incompatible diagnostic mapping add-on.
    includeComposeMappingFile.set(false)
}

/** Apply only to the standalone review app. Preserve in-app routes, keep them out of Android choosers. */
abstract class ReviewManifest : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty
    @get:OutputFile abstract val destination: RegularFileProperty

    @TaskAction fun isolate() {
        val android = "http://schemas.android.com/apk/res/android"
        val document = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(source.get().asFile)
        val pkg = "com.gernalix.personalhub.previewb"
        check(document.documentElement.getAttribute("package") == pkg)
        val retained = setOf("android.permission.ACCESS_NETWORK_STATE", "android.permission.WAKE_LOCK",
            "android.permission.FOREGROUND_SERVICE", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.VIBRATE", "$pkg.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val nodes = document.getElementsByTagName("*")
        for (i in nodes.length - 1 downTo 0) {
            val node = nodes.item(i) as Element
            val name = node.getAttributeNS(android, "name")
            when (node.tagName) {
                "uses-permission", "uses-permission-sdk-23" ->
                    if (name !in retained) node.parentNode.removeChild(node)
                "activity", "activity-alias", "receiver", "service" -> {
                    if (node.getAttributeNS(android, "permission") == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE") {
                        node.parentNode.removeChild(node)
                    } else if (name != "com.gernalix.personalhub.PreviewActivity") {
                        node.setAttributeNS(android, "android:exported", "false")
                    }
                }
            }
        }
        TransformerFactory.newInstance().newTransformer().transform(
            DOMSource(document), StreamResult(destination.get().asFile)
        )
    }
}

androidComponents {
    onVariants(selector().withBuildType("previewB")) { variant ->
        val restrict = tasks.register<ReviewManifest>("isolatePreviewBManifest")
        variant.artifacts.use(restrict)
            .wiredWithFiles(ReviewManifest::source, ReviewManifest::destination)
            .toTransform(SingleArtifact.MERGED_MANIFEST)
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        if (variant.isMinifyEnabled) {
            // Compress all ABIs for sideload delivery. Android extracts the matching ABI at install.
            variant.packaging.jniLibs.useLegacyPackaging.set(true)
        }
        variant.outputs.forEach { output -> output.outputFileName.set("$appVersion.apk") }
    }
    onVariants(selector().withBuildType("release")) { variant ->
        // The signed sideload release also ships every ABI. Let Android extract
        // the matching libraries, while Play keeps its native split packaging.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
}

fun Provider<Boolean>.requireRealPackageDestructiveOptIn(action: String) {
    if (!get()) {
        throw GradleException(
            "$action would target the real PersonalHub package $realPersonalHubPackage. " +
                "Use the isolated benchmark package $isolatedBenchmarkPackage, or pass " +
                "-Ppersonalhub.allowRealPackageDestructive=true only when the same prompt explicitly authorizes real-device data risk.",
        )
    }
}

tasks.configureEach {
    val taskPath = path.lowercase()
    if (taskPath == ":app:validateSigningPlay".lowercase() && !unsignedPlayBundlePreflight) {
        doFirst { require(playSigningSelected && hasCanonicalSigning) {
            "Play signing requires an explicit Play-only build and FEDORA_ANDROID_PLAY_SIGNING_ENV."
        } }
    }
    when {
        taskPath == ":app:uninstallall" ||
            (taskPath.startsWith(":app:uninstall") && !taskPath.contains("benchmark")) -> {
            doFirst {
                realPackageDestructiveOptIn.requireRealPackageDestructiveOptIn(path)
            }
        }
        taskPath == ":app:connecteddebugandroidtest" -> {
            doFirst {
                if (!ciDebugInstrumentation) {
                    realPackageDestructiveOptIn.requireRealPackageDestructiveOptIn(path)
                }
            }
        }
    }
}

dependencies {
    add("qaImplementation", libs.androidx.startup.runtime)
    implementation(project(":contracts:database"))
    implementation(project(":core:database"))
    implementation(project(":core:alerts"))
    implementation(project(":core:hub-context"))
    implementation(project(":core:ui"))
    implementation(project(":feature:luoghi"))
    implementation(project(":feature:multitimetracker"))
    implementation(project(":feature:sostanze"))
    implementation(project(":feature:supercontacts"))
    implementation(project(":feature:wordpulse"))
    implementation(project(":feature:soldi"))
    implementation(project(":feature:shipments"))
    implementation(project(":feature:sesso"))
    implementation(project(":feature:notifications"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.security.state)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(project(":core:alerts"))
    androidTestImplementation(project(":core:location"))
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.google.play.services.location)
    androidTestImplementation(libs.androidx.documentfile)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.intents)
}
