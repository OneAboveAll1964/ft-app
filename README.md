# FT

<p align="center">
  <a href="https://github.com/OneAboveAll1964/ft-app/releases"><img src="https://img.shields.io/github/downloads/OneAboveAll1964/ft-app/total?label=downloads&color=2ea44f" alt="Total downloads"></a>
  <a href="https://github.com/OneAboveAll1964/ft-app/releases/latest"><img src="https://img.shields.io/github/v/release/OneAboveAll1964/ft-app?label=latest" alt="Latest release"></a>
</p>

<p align="center"><a href="docs/ft-tour.mp4"><img src="docs/ft-tour.gif" alt="FT on the car and the phone: two phone apps side by side, swap, dragging the line between them to resize, full screen, reverse gear, and the phone app in every language" width="100%"></a></p>
<p align="center"><a href="docs/ft-tour.mp4"><b>Watch the full tour</b></a> (2½ minutes, with sound)</p>

FT turns an Android phone into the phone side of Baidu CarLife (or, experimentally, ICCOA Carlink), so a Chinese-market head unit shows FT's own launcher on the car screen. From there the car can show your phone's real Android Auto, mirror any phone app, or run real phone apps side by side while the phone screen stays dark.

FT supports English, Arabic, Kurdish Sorani, Kurdish Badini, Russian, Simplified Chinese, German, Spanish, Ukrainian, Polish, Italian and Brazilian Portuguese. You can choose a light, dark or automatic theme.

## Install

Download the APK from [the latest release](https://github.com/OneAboveAll1964/ft-app/releases/latest) and open it on the phone (Android 10 or newer). After that FT keeps itself up to date: it checks GitHub for new versions and offers to download and install them, and **Check for updates** at the bottom of Settings checks right away.

## Connecting

Pick one on Home:

- **Hotspot** (default): the car joins the phone's hotspot.
- **Wi-Fi Direct**: Bluetooth wakes the car and FT joins its Wi-Fi Direct.
- **USB**: over the cable. A cable always wins over Wi-Fi.

FT starts by itself when the car's Bluetooth connects, and a Quick Settings button switches it on or off. **My cars** keeps separate settings for each car. More detail: [wireless connection](docs/wireless-connection.md).

## ICCOA (experimental)

Some cars, such as the Toyota XA60, use ICCOA Carlink instead of CarLife. Pick it per car in **My cars → Protocol**; CarLife stays the default.

- FT finds the car over Bluetooth, joins its WiFi and pairs with the six-digit code on the car screen.
- Android Auto, mirrored apps, sound, the microphone, touch and the car's GPS work over ICCOA, with a touch calibration for cars whose touches land off target.
- Only the car's own WiFi (access point) mode is supported so far.

See the [tester notes (Russian)](docs/ICCOA-TESTER-RU.md) and [development notes](docs/ICCOA-DEVELOPMENT.md).

## Features

- **Android Auto** from your phone, drawn full screen on the car with its touchscreen, the car's microphone and song info on the car's display. FT starts Android Auto's head unit server by itself before it connects. Without root, tap **Allow** next to **Android Auto auto-start** on Home once ([details](docs/AA-STARTER-2026-11-04.md)).
- **Phone apps on the car**: one or two real apps side by side with the phone screen off. Set up with root, the phone's own debug bridge, or one adb line from a computer (**Settings → Apps on the car**).
- **Car screen**: app tiles, clock, weather, battery, speed and calendar widgets, a music card, your own background and a night look.
- **Multi-touch** on the car's touchscreen.
- **Steering wheel and gears**: media keys with double-press actions, a voice button for Android Auto's assistant, the phone's or Alice (Yandex), and actions on reverse or park (camera, pause or lower the sound).
- **Directions** from Android Auto on the instrument cluster or HUD, on cars that support it.
- **Backup** of every setting, and a shareable car look code.
- **And many more**

## Troubleshooting

- Wireless connection drops when the phone unlocks? Set **Developer options → Default USB configuration** to **No data transfer**.
- The Log tab shows every message and has **Android Auto disconnects? What to check**. The share button saves a report zip.

## Privacy

FT has no account and no ads. It sends anonymous usage counts to Google Analytics for Firebase, such as which connection method is used and whether it reached the car, to show which cars and setups work. Switch it off in **Settings → General → Advanced**. Details are in [PRIVACY.md](PRIVACY.md).

## Building

There are two flavors. `./gradlew assembleGithubRelease` builds the GitHub APK (`app.ft`) at `app/build/outputs/apk/github/release/`, signed with the keystore in `keystore.properties`. `./gradlew bundlePlaystoreRelease` builds the Google Play bundle (`com.shkomaghdid.ft`) at `app/build/outputs/bundle/playstoreRelease/`, signed with the upload key in `keystore-play.properties`; Google Play signs what users install. The Play build never uses root and explains each permission and accessibility service before asking; see [PRIVACY.md](PRIVACY.md). Both keystore files stay on your machine and are ignored by git. Android 10 and newer. Simulators for testing are in `tools/sim/`.

## Credit and license

FT is made by [OneAboveAll1964](https://github.com/OneAboveAll1964), with development help by [Nikolay Kulikov (@mykolaq)](https://github.com/mykolaq).

It is released under the [Apache License, Version 2.0](LICENSE). You may use, change and share it, including in your own apps, as long as you keep the [NOTICE](NOTICE) file and credit OneAboveAll1964 with a link to https://github.com/OneAboveAll1964 in any fork, copy or app built from it, and say what you changed.
