# Lozenge

Lozenge is an Android Soulseek client built with Kotlin, Jetpack Compose, and the Nicotine+ Python core. It supports Android 8.0 and later on arm64 devices.

## Screenshots

<p align="center">
  <img src="docs/screenshots/search.png" alt="Folder-first Soulseek search results" width="30%" />
  <img src="docs/screenshots/folder-details.png" alt="Folder details with download and browse actions" width="30%" />
  <img src="docs/screenshots/transfers.png" alt="Folder-grouped download transfers" width="30%" />
</p>

Peer names and Android status-bar notifications are removed from these screenshots.

## Features

- Search results grouped by user and folder, with FLAC or MP3 format details, file counts, upload speed, free-slot status, and sorting by speed or name.
- Folder details with matched-file totals, folder download, browse, and individual track downloads. A folder download requests all files in the remote folder, including files outside the search match.
- Downloads and uploads grouped by folder, with aggregate status and progress, per-file details, and folder-level pause, resume, cancel, retry, and remove actions.
- Clear completed transfers or clear a whole queue. Clearing queue entries leaves completed files on disk.
- User file browsing with a 30-second timeout and retry, plus shared-folder and download-folder selection.
- Encrypted account credentials and connection preferences, speed limits, and background transfer support.

Chat, private messages, wishlist, recommendations, and a player are not implemented. Some peer and document-provider combinations need wider device testing.

## Build

Requirements:

- JDK 17 and Android SDK platform 36, with `ANDROID_HOME` set or `sdk.dir` in `local.properties`.
- Python 3.14 on the build host, available as `python3` or configured for Chaquopy. The Python minor version must match the app runtime.
- The `patch` command if numbered patches are added under `patches/`.

The wrapper downloads Gradle 9.4.1. The project uses Android Gradle Plugin 9.2.0 and Chaquopy 17.0.0.

After cloning, initialize the pinned Nicotine+ submodule:

```sh
git submodule update --init --recursive
```

Gradle copies `pynicotine` into `app/build/generated/pythonCore`, excluding GTK and upstream tests, then applies mobile-specific patches from [patches/](patches/). The submodule remains unchanged and is pinned to upstream commit `28516cc03df878a5ecb750bba7cb4f859012774c`.

Build and install a debug APK:

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Build a minified release APK locally without signing:

```sh
./gradlew assembleRelease
```

GitHub Actions signs release APKs with the `LOZENGE_RELEASE_KEYSTORE_BASE64`, `LOZENGE_RELEASE_STORE_PASSWORD`, and `LOZENGE_RELEASE_KEY_PASSWORD` secrets. A release signed with a different key cannot update an existing installation; keep the matching keystore backed up securely.

Run the bridge's host-side tests:

```sh
./gradlew :app:preparePythonCore
PYTHONPATH=app/src/main/python:app/build/generated/pythonCore python3 -m unittest discover -s tests -v
```

## Architecture

A foreground service owns the Python runtime and Nicotine+ network thread. A Kotlin bridge invokes Python and pumps Nicotine+'s main-thread event queue on a dedicated handler thread. The service maps events into Kotlin flows consumed by the Compose screens; UI components do not call Chaquopy directly.

## Operation

Connect with an existing Soulseek account in Settings. Credentials and the connection preference are encrypted using DataStore, Tink, and an Android Keystore-protected key. A deliberate disconnect disables automatic reconnection; a rejected login requires user intervention. Nicotine+ handles reconnect backoff and resumes interrupted downloads when peers become available. Cancelled transfers reject late peer requests; use Retry to request them again.

Downloads start in app-specific storage. If a download folder is selected, completed files are copied there using its persisted document permission. A selected share folder is copied into app storage; select it again to refresh its contents. Stop sharing or choose another folder to remove the previous snapshot.

The foreground service holds a bounded partial wake lock during active transfers. The app does not request a battery-optimization exemption, so Android Doze and foreground-service limits can pause network activity or stop background work. Open the app again to restart the service if needed.

## License and credits

Lozenge is licensed under GPL-3.0-or-later; see [LICENSE](LICENSE). The vendored `pynicotine` protocol core is from [Nicotine+](https://github.com/nicotine-plus/nicotine-plus), also licensed under GPL-3.0-or-later. [Neo Store](https://github.com/NeoApplications/Neo-Store) was consulted as a design and structure reference.
