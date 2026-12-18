# The store's catalog

`catalog.json` is the list the Store app reads (from this repository's `main` branch, at
`store/catalog.json`). Edit it on GitHub: the store picks the change up the next time it opens,
without a new build.

Each app (only `id` and `name` are required):

| field | meaning |
| --- | --- |
| `id` | a short unique name (letters, digits, `-`, `_`) |
| `name`, `subtitle` | what the list shows |
| `icon` | `https://` link to a PNG |
| `ipa`, `ipaSha256` | `https://` link to an **unencrypted** `.ipa` (and its SHA-256, optional): runs inside iPadOS |
| `apk`, `apkSha256` | `https://` link to an Android `.apk` (and its SHA-256, optional) |
| `package` | the Android package name, to show OPEN once it is installed |
| `play` | the Play Store package name: GET opens its page there |

GET picks by itself, in this order: IPA (if it is not encrypted by the App Store) → APK → Play
Store page. Only add files you have the right to distribute.
