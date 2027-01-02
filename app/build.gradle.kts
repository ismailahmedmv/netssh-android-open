import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}
android {
    namespace = "com.picad.netssh"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.picad.netssh"
        minSdk = 26
        targetSdk = 36
        // Google Play takes each number once. Test uploads from the public repo (play-internal.yml) set their own, higher one.
        versionCode = System.getenv("NETSSH_VERSION_CODE")?.toInt() ?: 2
        versionName = "1.2"
        // The build number that testers know: 1 again with every version. Empty in a build made by hand.
        buildConfigField("String", "SHOWN_BUILD", "\"${System.getenv("NETSSH_BUILD") ?: ""}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The key for crash reports (CrashReporting.kt). To add your own, make app/sentry.properties with the line dsn=... (git ignores it),
        // or set SENTRY_DSN in the environment. Without one the app builds, never sends a report and doesn't show the switch.
        val sentryKey = file("sentry.properties").takeIf { it.exists() }
            ?.let { f -> Properties().apply { f.inputStream().use { load(it) } }.getProperty("dsn") }
        buildConfigField("String", "SENTRY_DSN", "\"${System.getenv("SENTRY_DSN") ?: sentryKey ?: ""}\"")
    }
    signingConfigs {
        create("release") {
            val ks = file(System.getProperty("user.home") + "/.android-keys/netssh-upload.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("NETSSH_KS_PASS") ?: ""
                keyAlias = "upload"
                keyPassword = System.getenv("NETSSH_KS_PASS") ?: ""
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the release key the build still works, but its output is unsigned.
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // Android Lint (built in, free): run with scripts/lint.sh before every major release and after big changes.
    // New problems fail the build; old ones are listed in lint-baseline.xml until fixed.
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        baseline = file("lint-baseline.xml")
        // Accessibility and crash-prone checks count as errors, not warnings.
        error += setOf("ContentDescription", "ClickableViewAccessibility", "KeyboardInaccessibleWidget", "LabelFor",
            "SmallSp", "NewApi", "InlinedApi", "MissingPermission", "UnsafeOptInUsageError")
        // Versions are pinned on purpose and Dependabot reports new ones.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
        htmlReport = true
        xmlReport = false
    }
    packaging {
        resources { excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/*.kotlin_module") }
    }
}
dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.fragment:fragment-ktx:1.8.8")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.hierynomus:sshj:0.40.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("org.slf4j:slf4j-nop:2.0.17")
    implementation("com.github.termux.termux-app:terminal-view:v0.118.1") { exclude(group = "com.github.termux.termux-app", module = "terminal-emulator") }
    implementation(files("libs/terminal-emulator-nojni.jar"))
    implementation("androidx.graphics:graphics-path:1.1.0")
    implementation("com.google.android.gms:play-services-auth:21.3.0")   // Google Drive sign-in for sync v2
    testImplementation("junit:junit:4.13.2")
    // The tests on an emulator (scripts/emulator-tests.sh)
    androidTestImplementation(bom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4-accessibility")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    // Crash reporting only (CrashReporting.kt). Pinned; core only, no NDK, no Gradle plugin.
    implementation("io.sentry:sentry-android-core:8.68.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
