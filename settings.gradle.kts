pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // mirror of Maven Central (fallback when Central rate-limits)
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // mirror of Maven Central (fallback when Central rate-limits)
        mavenCentral()
    }
}
rootProject.name = "WSTREAM"
include(":app")
