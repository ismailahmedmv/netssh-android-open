// JetBrains' terminal widget, copied in (README.md here) because its Maven repository isn't Maven Central.
plugins { `java-library`; kotlin("jvm") }
kotlin { jvmToolchain(21) }
sourceSets { main { java.srcDirs("src/core", "src/ui"); kotlin.srcDirs("src/core", "src/ui") } }
dependencies {
    implementation("org.slf4j:slf4j-api:2.0.17")
    implementation("org.jetbrains:annotations:26.0.2")
}
tasks.withType<JavaCompile> { options.encoding = "UTF-8" }
