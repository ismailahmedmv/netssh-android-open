// The terminal view: JediTerm (Swing) joined to an SshSession. No Compose here.
plugins { `java-library`; kotlin("jvm") }
kotlin { jvmToolchain(21) }
dependencies {
    api(project(":core"))
    api(project(":jediterm"))
    implementation("org.jetbrains:annotations:26.0.2")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.apache.sshd:sshd-core:2.15.0")
}
