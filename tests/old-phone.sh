#!/bin/bash
# An old phone whose Android System WebView never got an update. On Android 9 (WebView 69) everything must work, on Android 7 (WebView 52) the app must say
# what to do instead of staying empty. Reported by a tester of F-Droid for version 339.
set -u; mkdir -p out; BT=$ANDROID_HOME/build-tools/36.0.0; PK=io.github.kishore2494.dailypulse; BAD=0; API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
D=$(find apk -name 'app-foss-debug.apk'); R=$(find apk -name 'app-foss-release-unsigned.apk'); adb shell settings put global hide_error_dialogs 1; sleep 25
adb shell dumpsys package com.android.webview | grep -m1 versionName | sed 's/^ */Android System WebView: /'
start() { adb logcat -c; adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null; sleep "$1"; }
curl -sSfL -o before.apk https://github.com/kishore2494/daylog/releases/download/v339/Daylog-339.apk && adb install before.apk && start 30 && adb exec-out screencap -p > out/$API-before-339.png; adb uninstall $PK
keytool -genkeypair -keystore t.jks -storepass throwaway -keypass throwaway -alias t -keyalg RSA -dname CN=test 2>/dev/null
$BT/zipalign -f 4 "$R" r.apk && $BT/apksigner sign --ks t.jks --ks-pass pass:throwaway r.apk && adb install r.apk || BAD=1
start 30; adb exec-out screencap -p > out/$API-release-1.png; sleep 5; adb shell input tap 540 2000; sleep 4; adb exec-out screencap -p > out/$API-release-2.png; [ -n "$(adb shell pidof $PK)" ] || { echo 'the release does not run'; BAD=1; }
adb logcat -d > out/$API-log.txt; grep -E "AndroidRuntime.*FATAL|Unable to load plugin|InvalidPluginException|SyntaxError" out/$API-log.txt && BAD=1; adb uninstall $PK
adb install "$D" || BAD=1; start 25; adb forward tcp:9222 localabstract:webview_devtools_remote_$(adb shell pidof $PK | tr -d '\r')
if [ "$API" -ge 28 ]; then node tests/screens.mjs || BAD=1; else node tests/too-old.mjs || BAD=1; fi
adb exec-out screencap -p > out/$API-debug.png; echo "bad=$BAD"; exit $BAD
