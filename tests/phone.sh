#!/bin/bash
# In the workflow "build", on an emulator without Google: the device tests, every screen of the F-Droid edition with its pages inside the app,
# then the release as people get it (shrunk by R8, signed with a throw-away key).
set -u; mkdir -p out; BT=$ANDROID_HOME/build-tools/36.0.0; PK=io.github.kishore2494.dailypulse; BAD=0
D=$(find apk -name 'app-foss-debug.apk'); T=$(find apk -name '*androidTest.apk'); R=$(find apk -name 'app-foss-release-unsigned.apk'); echo "$D $T $R"
calm() { for i in $(seq 1 24); do L=$(adb shell cat /proc/loadavg | cut -d' ' -f1); echo "load $L"; awk "BEGIN{exit !($L < 3.5)}" && return; sleep 10; done; }
adb shell settings put global hide_error_dialogs 1; sleep 30; calm
adb shell pm list packages | grep -cE 'com.google.android.gms|com.android.vending' | sed 's/^/Google packages on this phone: /'
adb install -r "$D" && adb install -r "$T" || BAD=1
adb shell am instrument -w $PK.test/androidx.test.runner.AndroidJUnitRunner | tee out/device-tests.txt; grep -q "^OK (" out/device-tests.txt || BAD=1
adb uninstall $PK.test; adb shell pm clear $PK; for p in POST_NOTIFICATIONS RECORD_AUDIO; do adb shell pm grant $PK android.permission.$p; done
adb logcat -c; adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null; sleep 20
adb forward tcp:9222 localabstract:webview_devtools_remote_$(adb shell pidof $PK | tr -d '\r'); node tests/screens.mjs || BAD=1
node tests/pictures.mjs || echo 'no pictures'
adb exec-out screencap -p > out/debug.png; adb logcat -d > out/log-debug.txt; grep -E "AndroidRuntime.*FATAL|Unable to load plugin|InvalidPluginException" out/log-debug.txt && BAD=1
# the App lock: with it on, the list of recent apps shows no picture of the diary
recents() { node tests/lock.mjs $1 || BAD=1; adb shell input keyevent KEYCODE_HOME; sleep 5; adb shell dumpsys window > out/window-$1.txt; SNAP=$(grep -F "$PK" out/window-$1.txt | grep -oE "IsRealSnapshot=[a-z]+" | head -1)
  adb shell input keyevent KEYCODE_APP_SWITCH; sleep 4; adb exec-out screencap -p > out/recents-$1.png; adb shell input keyevent KEYCODE_HOME; sleep 1; adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null; sleep 4; echo "lock $1: ${SNAP:-no snapshot found}"; }
recents off; [ "$SNAP" = IsRealSnapshot=true ] || BAD=1; recents on; [ "$SNAP" = IsRealSnapshot=false ] || BAD=1; node tests/lock.mjs off
# Android's own backup, to the emulator's local test transport: the diary goes along only when the copy is encrypted on the phone, and never the big files
copy() { adb shell settings put secure backup_local_transport_parameters "is_encrypted=$1"; sleep 2; adb shell bmgr wipe com.android.localtransport/.LocalTransport $PK > /dev/null; adb shell bmgr backupnow $PK | tail -3
  F=$(adb shell find /data -path '*localtransport*' -name $PK -type f 2>/dev/null | tr -d '\r' | head -1); : > out/backup-$1.txt; [ -z "$F" ] || adb exec-out cat "$F" | tar tv > out/backup-$1.txt 2> /dev/null; echo "encrypted=$1: $(wc -l < out/backup-$1.txt) files"; }
adb root; sleep 6; adb wait-for-device; adb shell bmgr enable true; adb shell bmgr transport com.android.localtransport/.LocalTransport
copy false; ! grep -E "app_webview|files/|shared_prefs|/r/|/f/|/sp/" out/backup-false.txt || BAD=1
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 31 ]; then   # the test transport of older versions cannot say "encrypted"
  copy true; grep -m2 "Local Storage" out/backup-true.txt || BAD=1; ! grep -E "Service Worker|recordings/|speech/" out/backup-true.txt || BAD=1
fi
adb uninstall $PK; sleep 5
keytool -genkeypair -keystore t.jks -storepass throwaway -keypass throwaway -alias t -keyalg RSA -dname CN=test 2>/dev/null
$BT/zipalign -f 4 "$R" r.apk && $BT/apksigner sign --ks t.jks --ks-pass pass:throwaway r.apk && adb install r.apk || BAD=1
adb shell cmd connectivity airplane-mode enable; calm; adb logcat -c   # without any connection: everything it needs to open is inside
adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null; sleep 25; adb exec-out screencap -p > out/release-offline.png
P=$(adb shell pidof $PK); echo "pid $P"; [ -n "$P" ] || BAD=1
adb logcat -d > out/log-release.txt; grep -E "AndroidRuntime.*FATAL|Unable to load plugin|InvalidPluginException" out/log-release.txt && BAD=1
echo "bad=$BAD"; exit $BAD
