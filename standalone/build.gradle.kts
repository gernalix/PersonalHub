import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import java.util.Properties

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}

val productIds = mutableSetOf<String>()
subprojects {
    tasks.withType<Test>().configureEach { jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED") }
    pluginManager.withPlugin("com.android.library") {
        extensions.configure<LibraryExtension> {
            compileSdk { version = release(37) { minorApiLevel = 1 } }
            defaultConfig { minSdk = 29 }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_11
                targetCompatibility = JavaVersion.VERSION_11
            }
        }
        dependencies.add("testImplementation", "junit:junit:4.13.2")
    }
    if (path.startsWith(":apps:")) {
        val product = Properties().apply { file("product.properties").inputStream().use { load(it) } }
        val appId = product.getProperty("id")
        require(appId.matches(Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){2,}")) && productIds.add(appId))
        val label = product.getProperty("name").also { require(it.isNotBlank()) }
        apply(plugin = "com.android.application")
        extensions.configure<ApplicationExtension> {
            namespace = appId
            compileSdk { version = release(37) { minorApiLevel = 1 } }
            defaultConfig {
                applicationId = appId
                minSdk = 29
                targetSdk = 37
                versionCode = product.getProperty("version").toInt().also { require(it > 0) }
                versionName = product.getProperty("version")
                testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
                resValue("string", "product_title", label)
                resValue("color", "product_color", product.getProperty("color").also {
                    require(it.matches(Regex("#[0-9A-Fa-f]{6}")))
                })
            }
            buildFeatures { resValues = true }
            androidResources { localeFilters += listOf("en") }
            sourceSets.named("main") {
                manifest.srcFile(rootProject.file("app-template/AndroidManifest.xml"))
                res.srcDir(rootProject.file("app-template/res"))
            }
            sourceSets.named("androidTest") {
                kotlin.srcDir(rootProject.file("app-template/androidTest"))
            }
            flavorDimensions += "distribution"
            productFlavors {
                create("personal") {
                    dimension = "distribution"
                    manifestPlaceholders["settingsOwner"] = product.getProperty("application", "com.gernalix.personal.PersonalApplication")
                }
                create("play") {
                    dimension = "distribution"
                    manifestPlaceholders["settingsOwner"] = product.getProperty("application", "com.gernalix.common.settings.SettingsApplication")
                }
            }
            buildTypes.named("debug") { applicationIdSuffix = ".qa" }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_11
                targetCompatibility = JavaVersion.VERSION_11
            }
        }
        dependencies.add("implementation", project(":settings-ui"))
        dependencies.add("personalImplementation", project(":personal"))
        dependencies.add("androidTestImplementation", dependencies.platform("androidx.compose:compose-bom:2026.11.01"))
        dependencies.add("androidTestImplementation", "androidx.compose.ui:ui-test-junit4")
        dependencies.add("androidTestImplementation", "androidx.test:runner:1.7.0")
        dependencies.add("androidTestImplementation", "androidx.test:core:1.7.0")
        dependencies.add("androidTestImplementation", "androidx.test.ext:junit:1.3.0")
        dependencies.add("androidTestImplementation", "androidx.activity:activity-compose:1.13.0")
        dependencies.add("androidTestImplementation", "androidx.test.uiautomator:uiautomator:2.4.1")
    }
}
