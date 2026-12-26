# Third-party notices

## Android app

The Android app uses these libraries. They aren't stored in this repository, except for the Gradle wrapper; the build
downloads them. Each keeps its own license.

| Library | License |
|---|---|
| [Termux terminal-view and terminal-emulator](https://github.com/termux/termux-app) 0.118.1 | See the note below |
| [sshj](https://github.com/hierynomus/sshj) 0.40.0 | Apache License 2.0 |
| [Bouncy Castle](https://www.bouncycastle.org) 1.81 | MIT-style Bouncy Castle License |
| [SLF4J](https://www.slf4j.org) 2.0.17 | MIT |
| [Sentry](https://github.com/getsentry/sentry-java) `sentry-android-core` 8.68.0 | MIT |
| [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) 1.9.0 and Kotlin | Apache License 2.0 |
| AndroidX and Jetpack Compose | Apache License 2.0 |
| [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) 2.1.5 | GPL 2.0 with the Classpath Exception |
| [Google Play services Auth](https://developers.google.com/android/guides/setup) 21.3.0 | [Android SDK License](https://developer.android.com/studio/terms) (not open source) |
| [JUnit](https://junit.org/junit4/) 4.13.2, tests only | Eclipse Public License 1.0 |
| [Gradle wrapper](https://gradle.org) | Apache License 2.0 |

**Termux:** the termux-app project is released under GPLv3 only. Its
[license file](https://github.com/termux/termux-app/blob/v0.118.1/LICENSE.md) lists an exception for code from
Terminal Emulator for Android, under the Apache License 2.0, and points to these two libraries.

## Windows app

The source of JetBrains' [JediTerm](https://github.com/JetBrains/jediterm) 3.76 is stored in `desktop/jediterm`. It is
offered under LGPLv3 or Apache License 2.0, and is used here under the
[Apache License 2.0](desktop/jediterm/LICENSE-APACHE-2.0.txt). The build downloads the other libraries, listed in
[desktop/THIRD-PARTY-NOTICES.txt](desktop/THIRD-PARTY-NOTICES.txt).
