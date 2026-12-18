# The store's catalog

`catalog.json` is the list the App Store inside iPadOS (guest/appstore) reads through the Android app's bridge (from this repository's `main` branch, at
`store/catalog.json`). Edit it on GitHub: the store picks the change up the next time it opens,
without a new build.

Each app (only `id` and `name` are required):

| field | meaning |
| --- | --- |
| `id` | a short unique name (letters, digits, `-`, `_`) |
| `bundle` | the app's iOS bundle identifier: its App Store listing (icon, screenshots, rating) is read from Apple's public iTunes Search API |
| `name`, `subtitle` | what the list shows |
| `icon` | `https://` link to a PNG |
| `ipa`, `ipaSha256` | `https://` link to an **unencrypted** `.ipa` (and its SHA-256, optional): runs inside iPadOS |
| `apk`, `apkSha256` | `https://` link to an Android `.apk` (and its SHA-256, optional) |
| `package` | the Android package name, to show OPEN once it is installed |
| `play` | the Play Store package name: GET opens its page there |

GET picks by itself: an IPA the App Store did not encrypt is installed inside iPadOS; otherwise the
Android app is used: a stub app with the app's icon is put on iPadOS's Home Screen, and the APK is
downloaded and installed (Android asks to confirm) or its Play Store page is opened. Only add files you have the right to distribute.
