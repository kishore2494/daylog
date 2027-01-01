#!/bin/bash
# In the workflow "build", on an emulator: a reminder with a full-screen alarm. It rings, it can be stopped, also on a locked phone, and it survives a restart at night.
set -u; mkdir -p out; PK=io.github.kishore2494.dailypulse; BAD=0; SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
adb shell settings put global hide_error_dialogs 1; sleep 20; adb install -r "$(find apk -name 'app-foss-debug.apk')" || exit 1
adb shell pm grant $PK android.permission.POST_NOTIFICATIONS 2> /dev/null; for o in SCHEDULE_EXACT_ALARM USE_FULL_SCREEN_INTENT; do adb shell appops set $PK $o allow 2> /dev/null; done
start() { adb shell monkey -p $PK -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep ${1:-4}; adb forward tcp:9222 localabstract:webview_devtools_remote_$(adb shell pidof $PK | tr -d '\r') > /dev/null; }
rings() { adb shell dumpsys audio | grep "state:started" | grep -c USAGE_ALARM; }
player() { adb shell dumpsys audio | grep "state:started" | grep USAGE_ALARM | grep -c "u/pid:$(adb shell dumpsys package $PK | grep -m1 -oE '(userId|appId)=[0-9]+' | cut -d= -f2)/"; }   # Daylog's own sound, not the notification's
noted() { adb shell dumpsys notification --noredact | grep -cE "NotificationRecord.*pkg=$PK"; }
top() { adb shell dumpsys activity activities | grep -cE "ResumedActivity.*AlarmActivity"; }
awake() { adb shell dumpsys power | grep -m1 -oE "mWakefulness=[A-Za-z]+"; }
state() { echo "   $1: $(awake), alarm on top $(top), rings $(rings), by Daylog $(player), notification $(noted)"; adb shell dumpsys audio | grep "state:started" | cut -c1-170; adb exec-out screencap -p > out/$1.png; }
check() { echo "$1: $2 (wanted $3)"; if [ "$3" = 0 ]; then [ "$2" = 0 ] || BAD=1; else [ "$2" -gt 0 ] || BAD=1; fi; }
press() { for _ in 1 2 3 4; do adb exec-out uiautomator dump /dev/tty > out/$2.xml 2> /dev/null; grep -q "text=\"$1\"" out/$2.xml && break; sleep 2; done; B=$(grep -oE "text=\"$1\"[^>]*bounds=\"[^\"]*\"" out/$2.xml | grep -oE '[0-9]+' | tail -4 | tr '\n' ' '); set -- "$1" "$2" $B; [ $# = 6 ] || { echo "no button $1"; BAD=1; return; }; adb shell input tap $((($3+$5)/2)) $((($4+$6)/2)); sleep 3; }
unlock() { adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 2; adb shell input text 1234; adb shell input keyevent KEYCODE_ENTER; sleep 4; }

# 1. in use: it rings, and stops when one goes Home (its screen is in no list of open apps, so nothing else could stop it), and stays as a quiet notification
adb logcat -c; start 20; node tests/alarm.mjs 12 || BAD=1; sleep 18; state alarm-open; check "alarm screen" $(top) 1; check "rings" $(rings) 1
adb shell input keyevent KEYCODE_HOME; sleep 4; state alarm-home; check "rings after Home" $(rings) 0; check "notification after Home" $(noted) 1
adb shell am force-stop $PK; start 8; node tests/alarm.mjs 10 content://media/internal/audio/media/999999 || BAD=1; sleep 15; state alarm-tone-gone; check "rings though its tone is gone" $(rings) 1; press "Snooze 5 min" alarm-snooze; check "rings after Snooze" $(rings) 0; adb shell dumpsys alarm | grep -c "ALARM.20005" | sed 's/^/the snooze waits: /'

# 2. locked with a PIN and the screen off: the buttons are in reach without it
start 6; node tests/alarm.mjs 10 phone || BAD=1; sleep 14; adb shell input keyevent KEYCODE_HOME; sleep 2; check "a note of the one that was left" $(noted) 1   # it must not stand in the way of the next one
adb shell locksettings set-pin 1234; start 6; node tests/alarm.mjs 20 || BAD=1; adb shell input keyevent KEYCODE_SLEEP; sleep 2; echo "asleep: $(awake)"; sleep 21; state locked-3s; sleep 5; state locked-8s; check "rings on a locked phone" $(rings) 1; check "alarm screen over the lock" $(top) 1
press Dismiss alarm-locked; state locked-dismissed; check "rings after Dismiss" $(rings) 0

# 3. after a restart at night, before the PIN is typed
if [ "$SDK" -ge 34 ]; then
  unlock; start 8; T0=$(date +%s); node tests/alarm.mjs 300 || BAD=1; sleep 3; adb logcat -d > out/log-1.txt
  adb shell appops write-settings; adb shell svc power reboot; sleep 20; adb wait-for-device; until [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ]; do sleep 4; done; echo "up again after $(($(date +%s)-T0)) s"
  adb shell dumpsys user | grep -m1 -oE "RUNNING_[A-Z_]+"; adb shell dumpsys alarm | grep -c "$PK" | sed 's/^/alarm lines after the restart: /'; adb shell appops get $PK SCHEDULE_EXACT_ALARM; adb shell dumpsys alarm | grep -A4 "$PK/.AlarmReceiver\|ALARM\.5" | head -12
  while [ $(($(date +%s)-T0)) -lt 308 ]; do sleep 3; done; state boot; adb shell dumpsys user | grep -m1 -oE "RUNNING_[A-Z_]+"; check "rings before the first unlock" $(rings) 1; press Dismiss alarm-boot; check "rings after Dismiss" $(rings) 0
fi
adb logcat -d > out/log.txt; grep -hE -A1 "AndroidRuntime.*FATAL" out/log*.txt | grep "Process: $PK" && BAD=1
echo "bad=$BAD"; exit $BAD
