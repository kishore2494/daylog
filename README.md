# Daylog

A private diary, habit tracker and life log for Android. No account, no ads, no trackers, and no server that could read along.

<p>
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.jpg" width="24%" alt="The daily log: mood, energy and habits">
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.jpg" width="24%" alt="What goes together with your good days">
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.jpg" width="24%" alt="A day as a coloured timeline">
<img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.jpg" width="24%" alt="A year in pixels">
</p>

**Get it:** [Google Play](https://play.google.com/store/apps/details?id=io.github.kishore2494.dailypulse) · [APK without Google libraries](https://github.com/kishore2494/daylog/releases/latest) · [in the browser](https://kishore2494.github.io/daily-pulse/) · [Windows and Mac](https://kishore2494.github.io/daily-pulse/landing.html#computer) · or [build it yourself](#build-it-yourself)

## What it does

- **One minute a day:** mood and energy in one tap, a checklist of habits, a line in the journal. Everything else is optional and can be hidden.
- **Habits** with streaks that survive a skip day, times-a-week goals, counted habits and a strength score.
- **Journal** with photos, voice notes, tags and search. Recordings can be written down as text on the phone itself, in more than 50 languages.
- **Measured by itself,** each with its own switch: screen time by app, and steps, sleep, workouts and heart rate from Health Connect.
- **Patterns:** what your better days have in common. Worked out on the phone, with a minimum number of days before anything is said.
- **Time, focus, gym, meals, money, tasks, walks and rides,** for those who want them.
- **Looking back:** a year in pixels, On this day, a weekly story, a month in review.

## Where your data is

On your phone, and in the backup files you make. Android's own backup takes it along only where the copy is encrypted with your screen lock
(Android 9 and newer); recordings never. This is everything the F-Droid edition can connect to, and when:

| What | Where | When |
|---|---|---|
| Files for the three AI helpers (photo to calories, voice to text, search by meaning) | kishore2494.github.io/daylog-models, this project's page for them ([what is there](https://github.com/kishore2494/daylog-models)) | only after you tap Download; from then on it looks there once a day whether there is a newer file. No photo, sound or word is ever sent |
| Street map behind a walk or ride | tile.openstreetmap.org | only after you switch the street map on |
| Links you tap (help lines, an exercise video, this page) | your browser | when you tap them |

Nothing else. With none of these in use, opening every screen sends no request at all; the build checks that on an emulator. The full [privacy policy](web/privacy.html) is inside the app.

### Permissions

Android asks for those that need a yes at the moment you use the feature, and the app works without any of them.

| Permission | For |
|---|---|
| Notifications, exact alarms, full screen, start after a restart | reminders and alarms that ring on time |
| Microphone | voice notes and long recordings |
| Location (only while you record) | the route of a walk, run or ride |
| Usage access | screen time by app |
| Health Connect (read only, each kind by itself) | steps, distance, floors, calories, sleep, workouts, heart rate, weight, body fat, blood pressure, temperature and the other numbers of a band. Before Android 14, Health Connect is an app of its own from Google; without it the rest works the same |
| Fingerprint or face | the app lock |
| Internet | the table above |
| Foreground service (microphone, location), keep awake | a recording or a trip goes on with the screen off, with a notification and a Stop button |
| Vibration, sound settings | alarms and taps; the microphone inside the pages |
| Seeing which launcher is installed | screen time leaves the home screen out and shows the names of apps |

## Two editions, one source

| | F-Droid (`foss`) | Google Play (`play`) |
|---|---|---|
| The pages of the app | inside the app | loaded from the website, then kept for offline use |
| Google's own libraries and Play services | none (AndroidX and Kotlin are free software) | Play Billing (a tip jar), the rating sheet, Google Drive sync, noticing travel |
| Typing while you speak | not there; a recording is written down afterwards | with Android's own speech service |
| Android's own backup | only encrypted with your screen lock | as set on the phone |
| Feedback | an issue here | a mail |
| Voice to text, photo to calories, search by meaning | yes, on the phone | yes, on the phone |

Everything else is the same. Moving from one to the other: Settings ▸ Backup & restore.

The APKs under [Releases](https://github.com/kishore2494/daylog/releases) are the `foss` edition, signed with this certificate (SHA-256):
`441835b01b8af654fc6c65380c2322deb632d4eac898a64a36a9d857a16aa6a6`. Google Play signs the other one with its own key, so the two cannot replace each other.

## How it is built

- `web/`: the app itself. Plain JavaScript, HTML and CSS, no framework and no build step. `app.js` has the screens; larger parts load when they are opened. Data is in `localStorage` under `dp.*`; photos and recordings are in IndexedDB.
- `android/`: the shell around it ([Capacitor](https://capacitorjs.com)) and Daylog's own plugins for alarms, Health Connect, screen time, the recorder, trips, the widget and the app lock. `src/foss` and `src/play` hold what differs.
- `engine/`: the speech recognizer, and the fast steps of search by meaning and photo to calories, built from source ([engine/README.md](engine/README.md)).
- `tests/`: what runs on an emulator, see [Tests](#tests).

The website, the tests of the web part and the older history are in [jurnal-app](https://github.com/kishore2494/jurnal-app).

### Build it yourself

You need JDK 21, the Android SDK 36 with its licences accepted (`sdkmanager --licenses`) and `ANDROID_HOME` pointing at it, the NDK 28.2 and
[rustup](https://rustup.rs), which fetches the right Rust by itself. No Node, no npm; only the tests on an emulator use Node. The APK comes out unsigned.

```bash
sdkmanager "ndk;28.2.13676358"
ANDROID_NDK_HOME=$ANDROID_HOME/ndk/28.2.13676358 engine/build.sh   # the engines, about two minutes
cd android && ./gradlew assembleFossRelease                        # app/build/outputs/apk/foss/release/
```

To look at the pages in a browser: `python3 -m http.server 8077 --directory web`, then open <http://127.0.0.1:8077>. The built engines are not in
`web/`; with them, as in the app: `./gradlew fossPages`, then the folder `android/app/build/generated/fossPages/public`.
The debug build of the `play` edition (`./gradlew installPlayDebug`) opens the same address on the phone after `adb reverse tcp:8077 tcp:8077`.

### Tests

- `./gradlew testFossDebugUnitTest` (in `android/`): the plain Java parts, no phone needed.
- `node tests/cores.mjs`: the built engine cores against the same sums in plain JavaScript.
- On emulators with Android 11, 14 and 15 without Google services: every screen, sent requests, alarms after a restart and with a locked screen, recorder, trips, widget.
  They need an emulator prepared the way [.github/workflows/build.yml](.github/workflows/build.yml) does it, and run there with every change.
- The pages have their own tests in [jurnal-app](https://github.com/kishore2494/jurnal-app/tree/main/tests).

## Taking part

Bug reports and ideas are welcome under [Issues](https://github.com/kishore2494/daylog/issues). Please open one before a larger change; see [CONTRIBUTING.md](CONTRIBUTING.md).
A way to get at somebody's diary is reported privately: [SECURITY.md](SECURITY.md).

## Licence

Copyright (C) 2026-2027 kishore2494. Daylog is free software: you can redistribute it and change it under the terms of the
[GNU General Public License, version 3](LICENSE) (`GPL-3.0-only`). It comes without any warranty.

The `play` edition is linked with Google libraries that are not free software. Only the copyright holder can hand that one out; everybody else
can use, change and pass on the `foss` edition.

Parts made by others keep their own licences: [CREDITS.md](CREDITS.md).

Daylog is a diary, not a medical device. It does not diagnose, treat, cure or prevent any medical condition.
