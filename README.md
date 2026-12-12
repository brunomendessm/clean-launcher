# Clean Launcher

A tiny, fast home screen for Android TV. No ads, no tracking. The internet is used only to download
cover art for *Continue watching*.

![Home screen](docs/home.png)

- **~55 KB APK**, plain Java, zero libraries. Runs smoothly on low-end sticks.
- **Animated background**: slowly drifting colour blobs, computed in a tiny bitmap and scaled up,
  so it costs almost nothing. Pauses when another app is open, and respects "Remove animations".
- **Pick your background**: automatic (changes with the time of day) or a fixed palette, plus a brightness
  slider, all with live preview. Open it from the gear icon → *Background*.
- **Your apps first**: a row of favourites using each app's TV banner, ending with an *All apps* card.
  Long-press OK on any app to move it, remove it or add it from *All apps*.
- **Continue watching**: what you were watching in your TV apps (the system *Watch Next* list), with cover,
  app badge, progress and episode. OK resumes playback in that app. Can be turned off in *Interface*.
- **Quick top bar**: *Apps*, Play Store, settings and network status: bare monochrome icons with a soft shadow.
- **Settings side panel**: *Background*, *Interface* (1 or 2 rows of apps) and Android settings, with soft page transitions.
- **Any language**: dates and times follow the system locale. UI strings in English, Portuguese and Spanish;
  translations welcome (`res/values-xx/strings.xml`).

| All apps | Settings panel | Background picker |
| :---: | :---: | :---: |
| ![All apps](docs/all-apps.png) | ![Settings](docs/side-panel.png) | ![Background](docs/background-picker.png) |

![Two rows of apps](docs/two-rows.png)

## Permissions

| Permission | Why |
| :--- | :--- |
| `READ_TV_LISTINGS` + `READ_EPG_DATA` | Read the *Continue watching* list. Android asks once; the row shows an *Allow access* card until granted. |
| `INTERNET` | Download cover images for *Continue watching* (apps publish them as https links). Cached on the device. |
| `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | The network icon in the corner. |

![Continue watching](docs/continue-watching.png)

## Install

1. Enable developer options and USB/network debugging on the TV.
2. `adb connect <tv-ip>` then `adb install clean-launcher.apk`
3. Make it the home screen:

   ```sh
   adb shell cmd package set-home-activity com.brunomendessm.cleanlauncher/.MainActivity
   ```

   On many Android TV builds the stock launcher always wins. Turning it off makes Home open Clean Launcher:

   ```sh
   adb shell pm disable-user --user 0 com.google.android.tvlauncher      # Android TV
   adb shell pm disable-user --user 0 com.google.android.apps.tv.launcherx  # Google TV
   ```

   Undo at any time with `adb shell pm enable <package>`.

## Build

Needs a JDK (17+) and the Android SDK (any recent `platforms;android-3x` and `build-tools`). No Gradle.

```sh
sh build.sh          # -> out/clean-launcher.apk
```

On Windows run it from Git Bash. The first build creates `key.jks`; keep it, updates must be signed with the same key.

## Credits

Inspired by [tv-detox](https://github.com/Ansub/tv-detox) (MIT); the banner-fitting approach comes from it.

## License

[MIT](LICENSE)
