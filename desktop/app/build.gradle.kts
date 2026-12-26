import org.jetbrains.compose.desktop.application.dsl.TargetFormat
plugins { kotlin("jvm"); kotlin("plugin.compose"); id("org.jetbrains.compose") }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":core"))
    implementation(project(":terminal"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4:1.12.2")
    testImplementation("org.apache.sshd:sshd-core:2.15.0")   // a real SSH server inside the tests
    testImplementation("org.apache.sshd:sshd-sftp:2.15.0")
}
// The window's icon is the package's own picture.
tasks.processResources { from("../msix/Assets/Square44x44Logo.targetsize-256.png") { rename { "icon.png" } } }
compose.desktop {
    application {
        mainClass = "com.picad.netssh.desktop.MainKt"
        nativeDistributions {
            // The Store package is made from the app image (createDistributable) by msix/build-msix.ps1.
            targetFormats(TargetFormat.Msi)
            packageName = "NET SSH"
            packageVersion = providers.gradleProperty("appVersion").get()
            description = "SSH client"
            modules("java.naming", "java.management", "java.net.http", "java.security.jgss", "jdk.crypto.ec", "jdk.httpserver", "jdk.unsupported")
            windows { iconFile.set(project.file("../msix/icon.ico")) }
        }
    }
}
