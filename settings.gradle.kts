import groovy.json.JsonSlurper
import org.gradle.api.artifacts.Configuration

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Resolve plugins and dependencies from the same public Central mirror
        // in the dependency graph, build checks and optional Android jobs.
        if (System.getenv("GITHUB_ACTIONS") == "true" &&
            System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
            System.getenv("GITHUB_REPOSITORY") == "gernalix/PersonalHub" &&
            System.getProperty("personalhub.directCentral") != "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    // Hosted checks provision the pinned JDK before starting Gradle.
    // Avoid resolving a second JDK provisioner through the plugin portal there.
    if (System.getenv("GITHUB_ACTIONS") != "true" || JavaVersion.current() != JavaVersion.VERSION_21) {
        id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Resolve plugins and dependencies from the same public Central mirror
        // in the dependency graph, build checks and optional Android jobs.
        if (System.getenv("GITHUB_ACTIONS") == "true" &&
            System.getenv("RUNNER_ENVIRONMENT") == "github-hosted" &&
            System.getenv("GITHUB_REPOSITORY") == "gernalix/PersonalHub" &&
            System.getProperty("personalhub.directCentral") != "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "PersonalHub"
include(":app")
include(":benchmark")
include(":contracts:database")
include(":core:database")
include(":core:hub-context")
include(":core:alerts")
include(":core:location")
include(":core:ui")
include(":feature:luoghi")
include(":feature:multitimetracker")
include(":feature:sostanze")
include(":feature:supercontacts")
include(":feature:wordpulse")
include(":feature:soldi")
include(":feature:shipments")
include(":feature:sesso")

include(":feature:notifications")

// Build tools and test runners use resolvable classpaths that are separate from
// the app's dependency declarations. Keep the tested minimums in those scopes.
data class ToolchainVersion(val numbers: List<Int>, val variant: String?, val preview: Boolean)

val toolchainVersionPattern = Regex("""([0-9]+(?:\.[0-9]+)*)(?:[-.]([a-zA-Z]+[0-9]*))?""")
val legacyKspVersion = Regex("""([0-9]+(?:\.[0-9]+)+)-[0-9]+(?:\.[0-9]+)+""")
fun toolchainVersion(coordinate: String, value: String): ToolchainVersion? {
    val release = if (coordinate.startsWith("com.google.devtools.ksp:")) {
        legacyKspVersion.matchEntire(value)?.groupValues?.get(1) ?: value
    } else {
        value
    }
    val match = toolchainVersionPattern.matchEntire(release) ?: return null
    val suffix = match.groupValues[2].lowercase()
    val variant = suffix.takeIf { it == "android" || it == "jre" }
    val preview = suffix.startsWith("alpha") || suffix.startsWith("beta") || suffix.startsWith("rc") ||
        suffix.startsWith("preview") || suffix.matches(Regex("m[0-9]+"))
    if (suffix.isNotEmpty() && variant == null && !preview && suffix !in setOf("final", "ga", "release")) return null
    return ToolchainVersion(match.groupValues[1].split('.').map { it.toInt() }, variant, preview)
}

fun needsToolchainMinimum(coordinate: String, requested: String?, minimum: ToolchainVersion): Boolean {
    if (requested == null) return true
    val current = toolchainVersion(coordinate, requested) ?: return false
    if (current.variant != null && current.variant != minimum.variant) return false
    for (index in 0 until maxOf(current.numbers.size, minimum.numbers.size)) {
        val before = current.numbers.getOrElse(index) { 0 }
        val after = minimum.numbers.getOrElse(index) { 0 }
        if (before != after) return before < after
    }
    return current.preview && !minimum.preview
}

val toolchainPlanFile = layout.settingsDirectory.file("gradle/toolchain-constraints.json")
val toolchainPlan = JsonSlurper().parseText(providers.fileContents(toolchainPlanFile).asText.get()) as Map<*, *>
val toolchainMinimums = mutableMapOf<String, Map<String, Pair<String, ToolchainVersion>>>()
for (row in toolchainPlan["groups"] as List<*>) {
    val group = row as Map<*, *>
    val minimums = (group["versions"] as Map<*, *>).entries.associate { (coordinate, value) ->
        val name = coordinate as String
        val raw = value as String
        name to (raw to requireNotNull(toolchainVersion(name, raw)) { "Invalid toolchain minimum: $raw" })
    }
    for (context in group["contexts"] as List<*>) {
        require(toolchainMinimums.put(context as String, minimums) == null) { "Duplicate toolchain context: $context" }
    }
}

gradle.beforeProject {
    val projectPath = path
    fun configureToolchain(configuration: Configuration, buildscript: Boolean) {
        val minimums = toolchainMinimums["$projectPath|${configuration.name}|$buildscript"] ?: return
        configuration.resolutionStrategy.eachDependency {
            val coordinate = "${requested.group}:${requested.name}"
            val dependency = minimums[coordinate] ?: return@eachDependency
            if (needsToolchainMinimum(coordinate, requested.version, dependency.second)) {
                useVersion(dependency.first)
                because("PersonalHub's verified minimum for this classpath")
            }
        }
    }
    buildscript.configurations.configureEach { configureToolchain(this, true) }
    configurations.configureEach { configureToolchain(this, false) }
}
