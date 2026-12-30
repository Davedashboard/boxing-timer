#!/bin/bash
# Installs the app on an emulator, opens it twice, and fails if it crashes
P=com.davedawson.roundtimer
adb install -r RoundTimer.apk || exit 1
[ "$1" = grant ] && adb shell pm grant $P android.permission.ACTIVITY_RECOGNITION
adb logcat -c
for i in 1 2; do
  adb shell am start -W -n $P/.MainActivity; sleep 15
  if adb logcat -d -b crash | grep -q "$P" || [ -z "$(adb shell pidof $P)" ]; then echo "CRASHED on open $i"; adb logcat -d -b crash; exit 1; fi
  echo "open $i ok"; adb shell am force-stop $P
done
