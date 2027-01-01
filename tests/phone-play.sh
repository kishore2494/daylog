#!/bin/bash
# In the workflow "build", on an emulator with Google services: the debug build of the Play edition, which opens the pages of web/ from this computer (src/playDebug).
set -u; mkdir -p out; PK=io.github.kishore2494.dailypulse; BAD=0; A=$(find apk -name 'app-play-debug.apk')
python3 -m http.server 8077 --bind 127.0.0.1 --directory web > out/server.txt 2>&1 &
adb shell settings put global hide_error_dialogs 1; for i in $(seq 1 24); do L=$(adb shell cat /proc/loadavg | cut -d' ' -f1); echo "load $L"; awk "BEGIN{exit !($L < 3.5)}" && break; sleep 10; done
sleep 60   # an image with Google's apps goes on setting itself up after its start: launcher, theme, Play services
adb install -r "$A" || BAD=1; for p in POST_NOTIFICATIONS RECORD_AUDIO; do adb shell pm grant $PK android.permission.$p; done
once() { adb reverse tcp:8077 tcp:8077; adb logcat -c; adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null; sleep 20
  adb forward tcp:9222 localabstract:webview_devtools_remote_$(adb shell pidof $PK | tr -d '\r'); node tests/play.mjs; }
# Only when the emulator itself closed or restarted the app in the middle (not when a check failed) it gets a second go
if ! once; then
  adb logcat -d > out/log-1.txt
  if grep -E "Killing [0-9]+:$PK|Capacitor: App destroyed|ANR in com.android.systemui" out/log-1.txt; then echo "The emulator disturbed the app. Once more."; adb shell am force-stop $PK; adb shell pm clear $PK > /dev/null; for p in POST_NOTIFICATIONS RECORD_AUDIO; do adb shell pm grant $PK android.permission.$p; done; sleep 30; once || BAD=1; else BAD=1; fi
fi
adb logcat -d > out/log.txt; grep -E "AndroidRuntime.*FATAL|Unable to load plugin|InvalidPluginException" out/log.txt && BAD=1
echo "bad=$BAD"; exit $BAD
