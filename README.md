<p align="center">
  <img src="docs/readme-icon.png" width="160" height="160" alt="FT icon">
</p>

<h1 align="center">FT</h1>

<p align="center">
  <b>Your Android phone on your car's CarLife screen.</b><br>
  FT is the phone side of Baidu CarLife, and experimentally ICCOA Carlink, for Chinese-market head units.<br>
  The car shows FT's launcher, your phone's real Android Auto, or two phone apps side by side.
</p>

<p align="center">
  <a href="https://github.com/OneAboveAll1964/ft-app/releases/latest"><img src="https://img.shields.io/github/v/release/OneAboveAll1964/ft-app?style=flat&color=27aae1&label=release" alt="Latest release"></a>
  <a href="https://github.com/OneAboveAll1964/ft-app/releases"><img src="https://img.shields.io/github/downloads/OneAboveAll1964/ft-app/total?style=flat&color=27aae1&label=downloads" alt="Downloads"></a>
  <img src="https://img.shields.io/badge/Android-10%2B-3ddc84?style=flat&logo=android&logoColor=white" alt="Android 10 or later">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7f52ff?style=flat&logo=kotlin&logoColor=white" alt="Kotlin and Jetpack Compose">
  <img src="https://img.shields.io/badge/languages-12-2bb673?style=flat" alt="12 languages">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT%20%2B%20attribution-blue?style=flat" alt="MIT License with attribution"></a>
</p>

<p align="center">
  <a href="https://github.com/OneAboveAll1964/ft-app/releases/latest"><b>Download FT</b></a>
  &nbsp;·&nbsp;
  <a href="#features">Features</a>
  &nbsp;·&nbsp;
  <a href="#install">Install</a>
  &nbsp;·&nbsp;
  <a href="#connecting">Connecting</a>
  &nbsp;·&nbsp;
  <a href="#build-from-source">Build</a>
  &nbsp;·&nbsp;
  <a href="PRIVACY.md">Privacy policy</a>
</p>

<p align="center">
  <a href="docs/ft-tour.mp4"><img src="docs/ft-tour.gif" width="840" alt="FT on the car and the phone: two phone apps side by side, swap, dragging the line between them to resize, full screen, reverse gear, and the phone app in every language"></a>
</p>

<p align="center"><a href="docs/ft-tour.mp4"><b>Watch the full tour</b></a> (2½ minutes, voiceover by <a href="https://elevenlabs.io">elevenlabs.io</a>)</p>

## Why FT

Most Chinese-market head units speak Baidu CarLife instead of Android Auto. FT speaks CarLife itself, so the car takes your phone as a CarLife phone and shows whatever FT puts on its screen: a launcher made for the car, your own phone's Android Auto, or the phone apps you choose. FT starts by itself when the car's Bluetooth connects and keeps separate settings for every car you drive.

## Features

### On the car screen

- **Android Auto** from your phone, drawn full screen on the car with its touchscreen, the car's microphone and song info on the car's display. FT starts Android Auto's head unit server by itself before it connects, whatever language the phone uses. Without root, tap **Allow** next to **Android Auto auto-start** on Home once ([details](docs/AA-STARTER-2026-11-04.md)).
- **Phone apps on the car**: mirror any phone app and drive it from the car's touchscreen, or run one or two real apps side by side with the phone screen off. Set up side by side with root, the phone's own debug bridge, or one adb line from a computer (**Settings → Apps on the car**).
- **A car screen that's yours**: app tiles, clock, weather, battery, speed and calendar widgets, a music card, your own background and a night look.
- **Multi-touch** on the car's touchscreen.

### Made for driving

- **Steering wheel keys**: media keys with double-press actions, and a voice button for Android Auto's assistant, the phone's or Alice (Yandex).
- **Gear actions** on reverse or park: show the camera, pause or lower the sound.
- **Directions** from Android Auto on the instrument cluster or HUD, on cars that support it.

### Set up once

- **My cars** keeps separate settings for each car.
- **Starts by itself** when the car's Bluetooth connects, and a Quick Settings button switches it on or off.
- **Backup** of every setting, and a shareable car look code.
- **12 languages**: English, Arabic, Kurdish Sorani, Kurdish Badini, Russian, Simplified Chinese, German, Spanish, Ukrainian, Polish, Italian and Brazilian Portuguese, with a light, dark or automatic theme.

## Screenshots

<table>
  <tr>
    <td><img src="tools/video/shots/car-home.jpg" alt="FT's launcher on the car screen: clock, weather, a music card, Android Auto and app tiles"></td>
    <td><img src="tools/video/shots/car-cast-two.jpg" alt="Two phone apps side by side on the car screen: a video and Google Maps"></td>
  </tr>
  <tr>
    <td><img src="tools/video/shots/car-look-sunset.jpg" alt="The car screen with a sunset look and a song playing"></td>
    <td><img src="tools/video/shots/car-look-arabic.jpg" alt="The car screen in Arabic, laid out right to left"></td>
  </tr>
  <tr>
    <td><img src="tools/video/shots/car-now-playing.jpg" alt="A song playing on the car screen"></td>
    <td><img src="tools/video/shots/car-songs.jpg" alt="The phone's songs listed on the car screen"></td>
  </tr>
</table>

<table>
  <tr>
    <td><img src="tools/video/shots/phone-home.jpg" alt="Home on the phone: connected over the hotspot, with Android Auto below"></td>
    <td><img src="tools/video/shots/phone-settings.jpg" alt="Settings on the phone"></td>
    <td><img src="tools/video/shots/phone-gears.jpg" alt="Steering wheel buttons and gear actions"></td>
    <td><img src="tools/video/shots/phone-home-ckb.jpg" alt="Home in Kurdish Sorani"></td>
  </tr>
</table>

## Install

1. Download the **FT** `.apk` from the [latest release](https://github.com/OneAboveAll1964/ft-app/releases/latest).
2. Open it on the phone (Android 10 or newer) and let Android install it.
3. Open FT and pick how to connect on Home (see [Connecting](#connecting)).

After that FT keeps itself up to date: it checks GitHub for new versions and offers to download and install them, and **Check for updates** at the bottom of Settings checks right away.

## Connecting

| Mode | How it connects |
| --- | --- |
| Hotspot (default) | The car joins the phone's hotspot |
| Wi-Fi Direct | Bluetooth wakes the car and FT joins its Wi-Fi Direct |
| USB | Over the cable. A cable always wins over Wi-Fi |

Pick one on Home. **My cars** keeps separate settings for each car. More detail: [wireless connection](docs/wireless-connection.md).

### ICCOA (experimental)

Some cars, such as the Toyota XA60, use ICCOA Carlink instead of CarLife. Pick it per car in **My cars → Protocol**; CarLife stays the default.

- FT finds the car over Bluetooth, joins its Wi-Fi and pairs with the six-digit code on the car screen.
- Android Auto, mirrored apps, sound, the microphone, touch and the car's GPS work over ICCOA, with a touch calibration for cars whose touches land off target.
- Only the car's own Wi-Fi (access point) mode is supported so far.

See the [tester notes (Russian)](docs/ICCOA-TESTER-RU.md) and [development notes](docs/ICCOA-DEVELOPMENT.md).

## Permissions

| Permission | What it's for |
| --- | --- |
| Nearby devices, Bluetooth and Wi-Fi | Finding your car, connecting to it and starting FT when the car connects |
| Location | Wi-Fi Direct on Android 12 and older, and the speed and weather widgets |
| Microphone and the phone's sound | Your voice for Android Auto's assistant, and the phone's sound on the car |
| Screen sharing | Showing your phone screen or its sound on the car when you ask |
| FT car touch (accessibility, optional) | Turning touches on the car's screen into gestures on your phone while it's shown on the car |
| FT — Android Auto server (accessibility, optional) | Selecting **Start head unit server** in Android Auto's settings before FT connects |

FT explains each permission and accessibility service before Android asks. The full list is in [PRIVACY.md](PRIVACY.md).

## Privacy

FT has no account, no ads and no crash reporting. Car profiles, settings and the Log stay on your phone. Only these leave it over the internet:

- **Anonymous usage counts** to Google Analytics for Firebase, such as which connection method is used and whether it reached the car. Switch them off in **Settings → General → Advanced**.
- **A rounded location** for the weather widget, sent to Open-Meteo, if you show the weather on the car screen.
- **Update checks** in the GitHub edition.
- **A diagnostic report**, only when you share one yourself.

Details are in [PRIVACY.md](PRIVACY.md).

## Good to know

- **Wireless connection drops when the phone unlocks?** Set **Developer options → Default USB configuration** to **No data transfer**.
- **Something not working?** The Log tab shows every message and has **Android Auto disconnects? What to check**. Its share button saves a report zip to attach to an issue.
- **FT is independent.** It isn't affiliated with or endorsed by Google, Baidu, Huawei or Toyota. Android Auto is a trademark of Google LLC, and CarLife is a trademark of Baidu.

## Build from source

You need JDK 17 or newer and the Android SDK. There are two flavors:

```bash
git clone https://github.com/OneAboveAll1964/ft-app.git
cd ft-app
./gradlew assembleGithubRelease    # GitHub APK (app.ft)
./gradlew bundlePlaystoreRelease   # Google Play bundle (com.shkomaghdid.ft)
```

The GitHub APK lands in `app/build/outputs/apk/github/release/`, signed with the keystore in `keystore.properties`. The Play bundle lands in `app/build/outputs/bundle/playstoreRelease/`, signed with the upload key in `keystore-play.properties`; Google Play signs what users install. Both keystore files stay on your machine and are ignored by git.

The Play build never uses root and explains each permission and accessibility service before asking. Simulators for testing are in `tools/sim/`.

## Author

FT is made by **[OneAboveAll1964](https://github.com/OneAboveAll1964)**, with development help by [Nikolay Kulikov (@mykolaq)](https://github.com/mykolaq).

## License

FT is released under the MIT License with an attribution clause. See [LICENSE](LICENSE). You're free to use, change and redistribute FT, including in your own products, as long as you credit the original author somewhere a user or reader can find it.

What other people contributed until 22 December 2026 stays under the [Apache License, Version 2.0](licenses/Apache-2.0.txt), which also asks for credit. [NOTICE](NOTICE) names them.
