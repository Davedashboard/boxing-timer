#!/bin/bash
# Installs the app on an emulator, opens it a few times, and fails if it crashes or closes
P=com.davedawson.roundtimer
adb install -r RoundTimer.apk || exit 1
[ "$1" = grant ] && adb shell pm grant $P android.permission.ACTIVITY_RECOGNITION
bad=0
for i in 1 2 3; do
  adb logcat -c; adb shell am force-stop $P; sleep 3
  adb shell am start -W -n $P/.MainActivity; sleep 15
  pid=$(adb shell pidof $P)
  if adb logcat -d -b crash | grep -q "$P" || [ -z "$pid" ]; then
    echo "CLOSED on open $i ($1)"; bad=1
    adb logcat -d -b crash
    adb logcat -d -b all | grep -E "$P|lowmemorykiller|am_kill|am_proc_died|am_crash|Killing" | tail -60
  else echo "open $i ok ($1)"; fi
done
adb shell dumpsys activity activities | grep -m3 -E 'topResumedActivity|mFocusedApp'
adb shell am force-stop $P
exit $bad
