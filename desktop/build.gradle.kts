// Every version is pinned here or in the module files. Upgrade them on purpose, once a year.
plugins {
    kotlin("jvm") version "2.4.0" apply false
    kotlin("plugin.serialization") version "2.4.0" apply false
    kotlin("plugin.compose") version "2.4.0" apply false
    id("org.jetbrains.compose") version "1.12.2" apply false
}
// A failed test says why in the log itself, also on a build machine whose reports aren't at hand.
subprojects { tasks.withType<Test>().configureEach { testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL } }
