# Soulseek for Android

A Kotlin and Jetpack Compose Soulseek client using the Nicotine+ Python core. The app supports Android 8.0 and later on arm64 devices.

## Screenshots

Screenshots will be added here.

## Status and roadmap

The app is an early MVP: account login, search and filters, downloads, a transfer list, user browsing, basic folder sharing, and settings are implemented. Folder downloads are queued from the selected folder and known descendants; the peer's response determines what is available. Some peer and document-provider combinations still need wider device testing. Chat, private messages, wishlist, recommendations, and a player are outside the MVP.

## Build

Requirements:

- JDK 17 and Android SDK platform 36, with `ANDROID_HOME` set or `sdk.dir` in `local.properties`.
- Python 3.14 on the build host, available as `python3` (or configured for Chaquopy). The Python minor version must match the app's Python 3.14 runtime.
- An arm64-v8a Android device with USB debugging enabled for installation.
- The `patch` command, if numbered patches are added under `patches/`.

The wrapper downloads Gradle 9.4.1. The project uses Android Gradle Plugin 9.2.0 and Chaquopy 17.0.0.

Initialize the pinned Nicotine+ submodule after cloning:

```sh
git submodule update --init --recursive
```

Gradle copies its `pynicotine` package into `app/build/generated/pythonCore`, excluding the GTK UI and upstream tests, then applies any numbered patches from `patches/`. The submodule remains unchanged. The current core matches upstream commit `28516cc03df878a5ecb750bba7cb4f859012774c` and has no downstream patches.

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

To build a minified release APK signed with the local Android debug key for device testing:

```sh
./gradlew assembleRelease -PsoulseekDebugSignRelease=true
adb install -r app/build/outputs/apk/release/app-release.apk
```

Without that property, `assembleRelease` produces an unsigned APK. The debug key is for local testing only; configure a secure release signing process before distributing builds. An APK signed with a different key cannot upgrade an existing installation without uninstalling it, which removes its app data.

Run the bridge's host-side checks with:

```sh
./gradlew :app:preparePythonCore
PYTHONPATH=app/src/main/python:app/build/generated/pythonCore python3 -m unittest discover -s tests -v
```

## Architecture

A foreground service owns the Python runtime and Nicotine+ network thread. A single Kotlin bridge invokes Python and pumps the Nicotine+ main-thread event queue on a dedicated handler thread; the service maps events into Kotlin flows consumed by the Compose screens. UI components do not call Chaquopy directly.

## Operation

Connect using an existing Soulseek account in Settings. Credentials and the connection preference are encrypted using DataStore, Tink, and a key protected by Android Keystore. A deliberate disconnect disables automatic reconnection; a rejected login requires user intervention. Nicotine+ handles reconnect backoff and resumes interrupted downloads when their peers are available.

Downloads start in app-specific storage. When a download folder is selected, completed files are copied to the selected folder using its persisted document permission. A selected share folder is copied into app storage; select it again to refresh its contents. These copies consume device storage.

The foreground service holds a bounded partial wake lock only during active transfers. The app does not request a battery-optimization exemption; Android Doze and foreground-service limits can pause network activity or stop background work. Open the app again to restart the service when necessary.

## License and credits

GPL-3.0-or-later; see [LICENSE](LICENSE). The vendored `pynicotine` protocol core comes from [Nicotine+](https://github.com/nicotine-plus/nicotine-plus), also licensed under GPL-3.0-or-later. [Neo Store](https://github.com/NeoApplications/Neo-Store) was consulted as a design and structure reference.
