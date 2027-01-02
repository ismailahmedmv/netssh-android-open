// Everything without a screen: vault, secrets, SSH, SFTP, keys, sync.
plugins { `java-library`; kotlin("jvm"); kotlin("plugin.serialization") }
kotlin { jvmToolchain(21) }
// These have one source, shared with the Android app: they have no Android imports.
sourceSets {
    main { kotlin.srcDir(layout.buildDirectory.dir("shared")) }
    test { resources.srcDir("../../app/src/test/resources") }
}
val shared by tasks.registering(Sync::class) {
    from("../../app/src/main/java") { for (f in listOf("SyncV2", "KeyGen", "SftpFiles", "SshLogin", "KeyInstaller", "Address", "Rfb", "RemoteDesktop", "DesktopCheck", "DesktopSetup")) include("com/picad/netssh/$f.kt") }
    into(layout.buildDirectory.dir("shared"))
}
tasks.named("compileKotlin") { dependsOn(shared) }
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    api("com.hierynomus:sshj:0.40.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("net.java.dev.jna:jna-platform:5.17.0")   // Windows DPAPI
    runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.apache.sshd:sshd-core:2.15.0")   // a real SSH server inside the tests
    testImplementation("org.apache.sshd:sshd-sftp:2.15.0")
}
