pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}
rootProject.name = "IndependentApps"
include(":storage", ":backup", ":settings-ui", ":personal", ":qa")
file("apps").listFiles().orEmpty().filter { it.resolve("product.properties").isFile }
    .sortedBy { it.name }
    .forEach { directory ->
        require(directory.name.matches(Regex("[a-z][a-z0-9_]*")))
        include(":apps:" + directory.name)
    }
