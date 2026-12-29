# Cast ARC Volume

[Русский](README.ru.md) · [Download APK](https://github.com/DenisKoleda/cast-arc-volume/releases/latest)

Control an HDMI ARC soundbar from the volume slider in Spotify while casting to an Android TV. The TV can also show the soundbar’s actual level when you use either remote.

![Cast ARC Volume settings and indicator preview on Android TV](docs/overlay.png)

Some soundbars accept HDMI-CEC volume up and down but reject requests to set an exact level. The TV’s slider can move even though the soundbar stays at the old level. Cast ARC Volume translates Google Cast volume requests into CEC steps and uses the soundbar’s replies to confirm the resulting level.

## Compatibility

- Android TV or Google TV running Android 14 (API 34) or later.
- A soundbar connected through HDMI ARC with CEC volume control and audio status reporting enabled.
- Playback through the TV’s built-in Google Cast receiver or Spotify Connect in the Spotify TV app.
- The bridge was tested with Spotify, a Xiaomi MiTV-MOEU1 and a Hisense HS3100 running over HDMI ARC. Support on other models depends on the TV’s audio diagnostics and the soundbar’s CEC behavior.

Each CEC step takes time. A larger slider move can take a few seconds to reach the soundbar. The app runs on the TV without an Internet permission. ADB is used for installation and granting permissions.

## Install

1. Download `Cast-ARC-Volume.apk` from [Releases](https://github.com/DenisKoleda/cast-arc-volume/releases/latest).
2. Enable debugging on the TV and connect with [ADB](https://developer.android.com/tools/adb). Run `adb devices` to confirm the TV appears as `device`.
3. From the download directory, run the following commands.

   ```sh
   adb install -r Cast-ARC-Volume.apk
   adb shell pm grant --user 0 dev.arcvolume.castbridge android.permission.DUMP
   adb shell cmd appops set --user 0 dev.arcvolume.castbridge SYSTEM_ALERT_WINDOW allow
   adb shell cmd appops write-settings
   ```

4. Open **Cast ARC Volume** on the TV and select **Enable Cast control**. The service starts with Android after you enable it.

`DUMP` lets the service read the TV’s audio and HDMI diagnostics. The overlay permission lets it show the soundbar level over playback. You can omit the two `appops` commands if you only want the volume bridge.

## TV controls

The settings screen shows the last level reported by the soundbar over HDMI and the service status. The TV remembers your preferences.

- **Maximum volume** limits the soundbar level and is off by default. Use the left and right buttons or press OK. Cast requests stop at the limit. If a remote goes above it, the app steps the soundbar back down.
- **Volume indicator** hides or shows the overlay without disabling Cast control.
- **Position** cycles through top right, bottom right and bottom center. Use the left and right buttons or press OK.
- **Double press −** defaults to **Mute** on Xiaomi TVs with Quick Mute. Select **Restore sound** to let the running service undo the shortcut after the soundbar confirms mute. Audio may briefly drop out in this mode.
- **Preview indicator** shows an in-app sample for about two seconds without changing the volume. It uses level 25 when HDMI data is unavailable. Showing the indicator over other apps requires overlay permission.

## Troubleshooting

- **The soundbar level stays the same.** First confirm that the TV remote can change the soundbar volume over HDMI-CEC. Then check that you are using the TV’s built-in Cast receiver and that the app can read diagnostics.
- **The volume overlay disappears after a restart.** Rerun the two `appops` commands above to enable the overlay and save the permission.
- **Reporting a compatibility issue.** Include the TV model, Android version, soundbar model and what happens when you change the volume with the TV remote. Open an [issue](https://github.com/DenisKoleda/cast-arc-volume/issues).

## Build from source

Install JDK 17, Android SDK Platform 34 and Android SDK Build Tools 34.0.0. Open the project in Android Studio or build from the command line.

```sh
./gradlew assembleDebug
```

The APK is written to `build/outputs/apk/debug/`. On Windows, use `gradlew.bat assembleDebug`. To update an installed release in place, use an APK signed with the same key as that release.

Run the unit tests and lint both variants with `./gradlew test lintDebug lintRelease`.

## License

[MIT](LICENSE)
