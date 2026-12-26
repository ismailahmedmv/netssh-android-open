# NET SSH for Android and Windows

An SSH terminal and SFTP client written in Kotlin with Compose. The Android app (Android 8 and later) is in `app`. The
Windows app (Windows 10 version 1809 and later) is in [`desktop`](desktop/README.md), a separate build.

- Terminal with themes, snippets and several sessions at once
- Password and key sign-in, key generation and import
- SFTP file browser, port forwarding and jump hosts
- Hosts, keys and passwords stay on the device, protected by the Android Keystore or the Windows account
- Optional end-to-end encrypted sync through your own Google Drive

## Build the Android app

You need JDK 17, the Android SDK (API 36) and Python 3.

```bash
python3 scripts/get-terminal-jar.py   # once: fetches the terminal library
./gradlew assembleDebug
```

Release builds are signed only if you have the release key. Google Drive sync needs your own Google OAuth client.

To build the Windows app, see [desktop/README.md](desktop/README.md).

## Crash reports

Without a key, the app never sends a crash report and Settings doesn't show the switch. To get reports from your own builds
in your own [Sentry](https://sentry.io) project, put `dsn=https://...` in `app/sentry.properties`, or set the environment
variable `SENTRY_DSN`. The Windows app has no crash reports.

## License

NET SSH is released under the [MIT License](LICENSE). The libraries it uses keep their own licenses, listed in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
