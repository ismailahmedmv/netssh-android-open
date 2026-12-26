# NET SSH for Android

An SSH terminal and SFTP client for Android 8 and later, written in Kotlin with Jetpack Compose.

- Terminal with themes, snippets and several sessions at once
- Password and key sign-in, key generation and import
- SFTP file browser, port forwarding and jump hosts
- Hosts, keys and passwords stay on the device, protected by the Android Keystore
- Optional end-to-end encrypted sync

## Build

You need JDK 17, the Android SDK (API 36) and Python 3.

```bash
python3 scripts/get-terminal-jar.py   # once: fetches the terminal library
./gradlew assembleDebug
```

Release builds are signed only if you have the release key.

## License

NET SSH is released under the [MIT License](LICENSE). The libraries it uses keep their own licenses, listed in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
