# stickerboard

Android sticker keyboard that sits beside Gboard. Switch to it, tap a sticker, Gboard comes back.

## Build

Needs the same Android SDK/JDK as a normal Gradle app.

```sh
bash scripts/check-no-compose-effect.sh
./gradlew assembleDebug
```

Sideload a debug build with `./gradlew installDebug` (or wireless adb). Debug and release use different keys — do not install debug over a release phone install, or the other way around. Android will refuse, and uninstalling to force it deletes every sticker.

### Side-by-side dev build (keeps your phone's release beta untouched)

To test changes on a phone that already has the release beta without touching its stickers, install the side-by-side `stickerboard dev` (`com.portavion.stickerboard.dev`) build pre-seeded with the 12 bundled demo stickers:

```sh
bash scripts/install-dev.sh                         # installs & seeds 12 demo stickers
bash scripts/install-dev.sh --reset                 # wipes dev stickers & re-seeds
bash scripts/install-dev.sh ~/Downloads/backup.zip  # seeds from a stickerboard backup zip
```

Pass `ANDROID_SERIAL=<host:port>` if more than one device is connected. Enable **stickerboard dev** in Android keyboard settings to test it side-by-side, and uninstall `com.portavion.stickerboard.dev` whenever you are done.

## Release

### Automated release (GitHub Actions → Google Play + GitHub Releases)

Pushing a version tag triggers `.github/workflows/release.yml`, which runs tests, builds the signed `.aab` and `.apk`, uploads the `.aab` (+ R8 mapping) to Google Play via keyless Workload Identity Federation, and publishes the `.apk` on GitHub Releases:

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts` and commit to `main`.
2. Tag and push:
   ```sh
   git tag v1.0.0-beta.5 && git push origin main v1.0.0-beta.5
   ```
   - `v*-beta*` / `v*-alpha*` tags upload to Play's **Closed testing - Alpha** (`alpha`) track.
   - `v*-internal*` tags upload to **Internal testing** (`internal`).
   - Clean `vX.Y.Z` tags upload to **Production** (`production`).
   - You can also trigger a manual upload to any track from the **Release** workflow (`workflow_dispatch`).

### Local release build

Stickers live in the app’s private data. They survive an update only if the APK is signed with the **same** key as the copy already on the phone.

Always sign release with `~/.android/stickerboard-release.jks` (passwords in `~/.android/stickerboard-release.properties`). Never generate a new key. `./gradlew assembleRelease` / `installRelease` use that keystore and fail if it is missing.

```sh
./gradlew assembleRelease
ANDROID_SERIAL=<phone> ./gradlew installRelease
```

For wireless adb, `ANDROID_SERIAL` is `host:port` from `adb devices` (not an emulator serial). Use `installRelease` or `adb install -r`. Never `adb uninstall com.portavion.stickerboard` to update — that wipes stickers.

Share `app/build/outputs/apk/release/app-release.apk`. Recipients who already have stickerboard can sideload that file over the existing install; they must not uninstall first.

## Use

1. Open the app and add PNG, WebP, GIF, or JPEG stickers, share an image to stickerboard, or copy an image and tap **Paste image**.
2. Enable the stickerboard keyboard in system settings.
3. In a chat, long-press Gboard’s spacebar and pick stickerboard.
4. Tap a sticker to insert. Long-press copies it for Gboard’s clipboard.

## Privacy

The library screen's menu has a **Privacy policy** item that opens the notice in the app. The public copy is https://sticker.portavion.net/privacy/ (with a legacy mirror at https://portavion.github.io/stickerboard/privacy/ for older installs).

To change the notice, edit `Privacy.kt`, then regenerate the committed files:

```sh
./gradlew :app:testDebugUnitTest -Pprivacy.write
```

After merge, deploy `web/` (`cd web && pnpm build && pnpm exec wrangler deploy`), and optionally update the legacy mirror with `bash scripts/publish-privacy.sh`.

## Backup

Export writes a zip you can unzip by hand: every sticker at the root under its
own filename, and `looks/{name}.png` for each saved look. Import reads such a
zip back. Nothing in your library is overwritten; a sticker whose name is
already taken is written under a new name, and its look moves with it.
