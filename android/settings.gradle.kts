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

        // Use a Maven Central mirror for all Central-hosted dependencies.
        // This avoids CI failures when Maven Central responds with HTTP 429.
        maven {
            url = uri("https://maven.aliyun.com/repository/central")
        }

        mavenCentral()
    }
}
rootProject.name = "AdCoin"
include(":app")
