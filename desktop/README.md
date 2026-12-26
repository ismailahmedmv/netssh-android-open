# NET SSH for Windows

A desktop app in Kotlin and Compose Desktop. It is a Gradle build of its own: it needs JDK 21, but no
Android SDK, and it can't affect the Android app in the folder above.

| Module | What it holds |
|---|---|
| `core` | Everything without a screen: the vault, secrets, SSH, SFTP, keys and sync. `SyncV2.kt` is taken from the Android app at build time, so there is only one copy. |
| `jediterm` | The terminal emulator, included as source (see its README and licence). |
| `terminal` | The terminal view: JediTerm joined to an SSH session. |
| `app` | The screens and the program itself, with Compose's foundation only; Material isn't used. |
| `msix` | The Microsoft Store package. Not a Gradle module. |

## Build and test

Run these in `desktop/`. On Windows, use `gradlew.bat` instead of `./gradlew`.

```sh
./gradlew :core:test :terminal:test     # tests
./gradlew :app:test                     # tests of the screens, without a display
./gradlew :app:run                      # start the app
./gradlew :app:createDistributable      # the app with its own Java runtime
python3 msix/check_manifest.py          # check the Store package's files (needs Pillow)
python3 msix/make_images.py             # after changing msix/icon-1024.png
```

`createDistributable` builds for the system it runs on, into
`app/build/compose/binaries/main/app/`. On Windows that is the folder `NET SSH`, with
`NET SSH.exe`, `app` and `runtime`.

`WindowTest` opens the real window, connects to a real OpenSSH server on the same computer and uses the
app with the mouse and the keyboard. `:app:test` skips it unless `NETSSH_SSHD` is set. On Linux:

```sh
NETSSH_SSHD=/usr/sbin/sshd xvfb-run -a -s "-screen 0 1400x900x24" \
  sh -c 'openbox & ./gradlew :app:test --rerun --tests "*WindowTest"'
```

With `NETSSH_SHOTS=<folder>` the tests of the screens save pictures there (`GDK_SCALE=2` and a screen of
2800x1800 make the window's pictures sharper).

The version is `appVersion` in `gradle.properties`.

## What needs Windows

- `NET SSH.exe`: jpackage can't build for another system, or for another processor.
- The Store package: `msix/build-msix.ps1` uses MakeAppx, MakePri and SignTool from the Windows SDK.
- Protecting saved secrets with the Windows account (DPAPI).

Without a Windows PC, use the **Windows** workflow on GitHub. It is started by hand and only runs
when the repository is public.
