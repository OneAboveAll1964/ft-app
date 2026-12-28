# FT privacy policy

Effective 13 December 2026

FT is an app by Shko Maghdid ([OneAboveAll1964](https://github.com/OneAboveAll1964)) that shows your Android phone on your car's screen through Baidu CarLife or ICCOA Carlink, including your phone's Android Auto. This policy covers the Google Play edition (`com.shkomaghdid.ft`) and the GitHub edition (`app.ft`).

## The short version

- FT has no account, no ads and no crash reporting.
- FT sends anonymous usage counts to Google Analytics for Firebase, such as which connection method you use and whether it reached the car. They contain no names, addresses, precise location or log text, and you can switch them off in Settings.
- Everything else FT reads on your phone is used on your phone, or sent over the local connection to your own car.
- Apart from the usage counts, only these leave your phone over the internet: a location for the weather widget, update checks in the GitHub edition, and a diagnostic report if you choose to share one.
- Nothing is sold, and nothing is shared with advertisers or data brokers.

## What FT uses and why

| What | Why | Where it goes |
| --- | --- | --- |
| Nearby devices, Bluetooth and WiFi (including your car's Bluetooth name and address) | To find your car, connect to it over Bluetooth, WiFi Direct, the phone's hotspot or USB, and start FT when the car connects | Stays on your phone; the connection is to your own car |
| Location | Android requires it for WiFi Direct on Android 12 and older; the speed and weather widgets on the car screen use it | Stays on your phone, except the rounded location for the weather widget (see below) |
| Microphone and the phone's sound | To pass your voice to the assistant in Android Auto and share your phone's sound with the car | Sent only to your car or to Android Auto on your phone; never recorded or stored |
| Music and videos on your phone | To play them from the car screen | Read on your phone and played to your car |
| Calendar | To show your next event in the calendar widget, only if you add it | Stays on your phone and your car's screen |
| Screen sharing (media projection) | To show your phone screen or its sound on the car when you ask; Android asks you each time | Sent only to your car |
| List of installed apps | To show your apps on the car's launcher | Stays on your phone |
| Car profiles, settings and the Log | So FT remembers each car and can help diagnose connection problems | Stays on your phone |
| Security keys for ICCOA cars | To reconnect to a car you have paired | Stored in Android's protected key store on your phone |
| Usage counts | To see which cars, connection methods and features work, and where connections fail | Sent to Google Analytics for Firebase unless you switch it off (see below) |

## Accessibility services

FT includes three optional accessibility services. You can turn each one on or off separately in Android's accessibility settings.

- **FT car touch.** When your phone screen or a phone app is shown on the car, this service turns taps and swipes on the car's touchscreen into gestures on your phone, and lets the car's buttons press Back, Home and Recent apps and open notifications. It can see which window is on screen so touches land in the right place. It is used only while your phone is shown on the car.
- **FT — Android Auto server.** When you start Android Auto from FT, or just before FT connects to your car while **Start Android Auto first** is on (it is by default), this service opens Android Auto's settings, reads that screen to find "Start head unit server", selects it and returns to FT. It works only inside the Android Auto app, and for at most eight seconds each time.

- **Turn on hotspot automatically.** If you enable this service and the option for your car, FT opens Android or Oplus hotspot settings on an unlocked phone when CarLife starts in hotspot mode. For up to four seconds, it looks for a matching hotspot switch and taps it only if it is off. Android grants window content access to the service. FT limits the search to the expected settings package and does not inject gestures.

These services do not store or share screen content they read. It stays on your phone.

## Anonymous usage statistics

FT uses Google Analytics for Firebase to count how it is used, so the developer can see which connection methods and cars work and where connections fail. It is on by default. Switch it off at any time in **Settings → General → Advanced → Share anonymous usage stats**; FT then sends nothing to Google Analytics.

What FT sends:

- Connection events: when FT starts looking for the car, when the picture reaches the car and how many seconds that took, when it gives up, how many minutes a drive lasted, and Wi-Fi Direct retries and timeouts.
- When Android Auto or a phone app is shown on the car, changes to **Use only Android Auto**, and, in the GitHub edition, when an update is offered or downloaded.
- Which FT screens you open.
- Your setup: the connection method, the car system (CarLife or ICCOA), the car type picked in My cars, how many cars are saved, FT's language, whether **Use only Android Auto** is on, whether the phone is rooted, and whether FT came from Google Play or GitHub.

Firebase also records the FT version, the phone model, the Android version and a random ID for this installation. The ID is not linked to you and changes if you clear FT's storage or reinstall it. Google works out an approximate location, such as your country and city, from your internet address; Google Analytics does not store the address itself.

FT never sends names, phone numbers, car or device addresses, Wi-Fi names, your precise location, the Log, or anything shown on your screens. It does not collect the advertising ID, and the counts are not used for ads. Google processes them under the [Google Privacy Policy](https://policies.google.com/privacy) and keeps event-level data for at most 14 months.

## What leaves your phone over the internet

- **Usage statistics**, described above, unless you switch them off.
- **Weather.** If you show the weather widget on the car screen, FT sends your location to [Open-Meteo](https://open-meteo.com/en/terms) over an encrypted connection to get the current temperature and conditions. The Google Play edition rounds the location to about one kilometre first. FT sends nothing else with it, and keeps nothing from the reply except the forecast shown on the car. Turn the widget off and nothing is sent.
- **Updates (GitHub edition).** At most every 12 hours, and whenever you check by hand, FT asks GitHub (`api.github.com`) for the latest release. If you choose to update, it downloads the new APK from GitHub. GitHub sees this like any website visit, under [GitHub's privacy statement](https://docs.github.com/site-policy/privacy-policies/github-general-privacy-statement). The Google Play edition updates through Google Play and never contacts GitHub.
- **Diagnostic reports.** The report button on the Log tab saves a zip with FT's log, your phone's model and Android version, and Android's system log. It stays on your phone until you choose to share it, with whoever you choose.
- **Links.** Links you open from FT, such as this policy or the source code, open in your browser.

## Your car

When FT is connected, it sends your car the picture, sound and information needed to show your phone on the car's screen, such as song titles and navigation directions, and it receives the car's touches, buttons, microphone, speed and position. This happens over the direct connection between your phone and your own car, not over the internet.

## Keeping and deleting data

Everything FT keeps is stored in its own private storage on your phone. You can clear the Log from the Log tab, delete car profiles in My cars, or remove everything by clearing FT's storage in Android settings or uninstalling FT. Apart from the anonymous usage counts in Google Analytics, FT holds no copy anywhere else. Those counts carry only the random installation ID, so they can't be looked up by person; switching usage stats off stops new ones, and Google deletes old ones after the retention period above.

## Children

FT is a tool for drivers and is not directed at children under 13.

## Changes

If this policy changes, the new version is published at this address with a new effective date. The full history is public in this repository.

## Contact

Questions about privacy: [open an issue](https://github.com/OneAboveAll1964/ft-app/issues) or use the contact email on FT's Google Play listing.
