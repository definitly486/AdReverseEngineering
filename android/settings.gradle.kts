pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()

        // Shizuku artifacts are hosted on Maven Central. Use a Central mirror
        // first so transient Maven Central HTTP 429 responses do not block CI.
        maven {
            url = uri("https://maven.aliyun.com/repository/central")
            content {
                includeGroup("dev.rikka.shizuku")
            }
        }

        mavenCentral()
    }
}
rootProject.name = "AdCoin"
include(":app")
