// NET SSH for Windows. A Gradle build of its own, so it needs no Android SDK and can't affect the Android app.
pluginManagement { repositories { mavenCentral(); gradlePluginPortal(); maven("https://maven.google.com") } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral(); maven("https://maven.google.com") }
}
rootProject.name = "netssh-desktop"
include(":jediterm", ":core", ":terminal", ":app")
