import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.tasks.testing.Test
import groovy.json.JsonSlurper
import org.gradle.api.configuration.BuildFeatures
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}

abstract class SigningBuildFeatures {
    @get:Inject
    abstract val buildFeatures: BuildFeatures
}

// Retrieve once per signed build, through the scoped Fedora runtime. Never cache
// credentials in Gradle configuration state or fall back to a local password file.
val signingTaskNames = gradle.startParameter.taskNames.map { it.substringAfterLast(":").lowercase() }
val signingRequested = signingTaskNames.any { name ->
    name == "build" || name == "assemble" || name.contains("signing") ||
        listOf("assemble", "bundle", "package", "install", "connected").any(name::startsWith) ||
        name.contains("androidtest")
}
val playSigningRequested = signingTaskNames.any { it in setOf("bundleplay", "assembleplay", "packageplay", "validatesigningplay") }
if (playSigningRequested) {
    require(signingTaskNames.all { it in setOf("bundleplay", "assembleplay", "packageplay", "validatesigningplay", "lintplay", "processplaymainmanifest") }) {
        "Build Play separately: the Play upload identity must never sign private/debug artifacts."
    }
}
extra["playSigningSelected"] = playSigningRequested
val cloudQaTasks = setOf(
    ":app:assembleQa", ":app:assembleQaAndroidTest",
    ":feature:luoghi:assembleDebugAndroidTest", ":feature:multitimetracker:assembleDebugAndroidTest",
    ":core:database:assembleDebugAndroidTest",
    ":feature:notifications:assembleDebugAndroidTest", ":feature:soldi:assembleDebugAndroidTest",
)
val cloudQaSigning = providers.gradleProperty("personalhub.cloudQa").orNull == "true"
if (cloudQaSigning) {
    val tasks = gradle.startParameter.taskNames
    val benchmarkOnly = tasks == listOf(
        ":benchmark:preflightPersonalHubBenchmarkSafety", ":benchmark:verifyPersonalHubBenchmarkSafety",
        ":app:assembleBenchmark", ":benchmark:assembleBenchmark",
    ) && providers.environmentVariable("GITHUB_REPOSITORY").orNull == "gernalix/PersonalHub" &&
        providers.environmentVariable("RUNNER_ENVIRONMENT").orNull == "github-hosted" &&
        !providers.gradleProperty("personalhub.benchmark.targetPackage").isPresent &&
        !providers.gradleProperty("personalhub.allowRealPackageDestructive").isPresent
    require(benchmarkOnly || (tasks.isNotEmpty() && tasks.all { it in cloudQaTasks })) {
        "Cloud QA signing only supports isolated QA and the complete isolated benchmark preflight."
    }
    require(":app:assembleQaAndroidTest" !in tasks ||
        providers.gradleProperty("personalhub.testBuildType").orNull == "qa") {
        "Cloud app instrumentation requires -Ppersonalhub.testBuildType=qa."
    }
}
extra["cloudQaSigning"] = cloudQaSigning
val ciSigningException =
    (providers.gradleProperty("personalhub.allowUnsignedPlayBundle").orNull == "true" &&
        "bundleplay" in signingTaskNames && signingTaskNames.all {
            it in setOf("processplaymainmanifest", "lintplay", "bundleplay")
        }) ||
    (providers.gradleProperty("personalhub.allowCiEmulatorDebug").orNull == "true" &&
        System.getenv("CI")?.equals("true", ignoreCase = true) == true &&
        (gradle.startParameter.taskNames.all { it in setOf(
            ":feature:luoghi:assembleDebugAndroidTest", ":feature:multitimetracker:assembleDebugAndroidTest",
            ":core:database:assembleDebugAndroidTest") } || signingTaskNames.all {
            it in setOf("connecteddebugandroidtest", "connectedqaandroidtest", "assembleqa", "assembleqaandroidtest")
        }))
val canonicalSigningValues: Map<String, String> = if (signingRequested && !ciSigningException && !cloudQaSigning) {
    val cache = objects.newInstance(SigningBuildFeatures::class.java).buildFeatures.configurationCache
    require(cache.requested.orNull != true && !cache.active.get()) {
        "Signed tasks require --no-configuration-cache."
    }
    val signingCommand = mutableListOf("python3", "-IBS", rootProject.file("tools/read_signing_credentials.py").path)
    if (playSigningRequested) signingCommand += "--play"
    val process = ProcessBuilder(signingCommand)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val privateOutput = process.inputStream.bufferedReader().use { it.readText() }
    require(process.waitFor() == 0) { "Canonical signing unavailable from 1Password." }
    @Suppress("UNCHECKED_CAST")
    (JsonSlurper().parseText(privateOutput) as Map<String, String>)
} else emptyMap()
extra["canonicalSigningValues"] = canonicalSigningValues

private fun org.gradle.api.Project.configureTranslationLint() {
    extensions.configure<ApplicationExtension>("android") {
        lint.lintConfig = rootProject.file("lint.xml")
    }
}

private fun org.gradle.api.Project.configureLibraryTranslationLint() {
    extensions.configure<LibraryExtension>("android") {
        lint.lintConfig = rootProject.file("lint.xml")
    }
}

// Apply the same verified minimums to dependencies shared by Android modules.
// Gradle constraints only participate when a dependency is already requested.
val androidDependencyConstraints = providers.fileContents(
    layout.projectDirectory.file("gradle/dependency-constraints.txt"),
).asText.map { text ->
    text.lineSequence()
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }
        .map { it.split(' ', limit = 2) }
        .toList()
}

subprojects {
    tasks.withType<Test>().configureEach {
        // Robolectric's Android shared-memory setup calls this public JDK interface.
        // Export it only to host test JVMs; application/runtime configuration is unchanged.
        jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
    }
    pluginManager.withPlugin("com.android.application") { configureTranslationLint() }
    pluginManager.withPlugin("com.android.library") { configureLibraryTranslationLint() }
    listOf("com.android.application", "com.android.library", "com.android.test").forEach { plugin ->
        pluginManager.withPlugin(plugin) {
            androidDependencyConstraints.get().forEach { (configuration, dependency) ->
                if (configurations.findByName(configuration) != null) {
                    dependencies.constraints.add(configuration, dependency)
                }
            }
        }
    }
}

val checkArchitectureBoundaries = tasks.register<Exec>("checkArchitectureBoundaries") {
    group = "verification"
    description = "Checks capsule public surfaces, module dependency direction, and persistence ownership boundaries."
    commandLine("python3", "tools/check_architecture_boundaries.py")
}

val moduleChecks = subprojects.map { project ->
    project.tasks.matching { task -> task.name == "check" }
}

tasks.register("check") {
    group = "verification"
    description = "Runs architecture checks and every module's verification lifecycle."
    dependsOn(checkArchitectureBoundaries)
    dependsOn(moduleChecks)
}
