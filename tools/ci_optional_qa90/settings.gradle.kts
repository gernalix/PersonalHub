pluginManagement {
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
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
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
    versionCatalogs {
        create("libs") { from(files("../../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "qa90-ui"
