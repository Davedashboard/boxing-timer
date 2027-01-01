#!/bin/bash
# Installs the app on an emulator and opens it until it has stayed open 3 times. Any crash fails it.
# Being closed because Google Play services restarted (it updates itself on a new emulator) is not a crash: try again.
P=com.davedawson.roundtimer
adb install -r RoundTimer.apk || exit 1
[ "$1" = grant ] && adb shell pm grant $P android.permission.ACTIVITY_RECOGNITION
ok=0
for i in 1 2 3 4 5 6 7 8; do
  adb logcat -c; adb shell am force-stop $P; sleep 3
  adb shell am start -W -n $P/.MainActivity; sleep 12
  if adb logcat -d -b crash | grep -q "$P"; then echo "CRASHED on open $i ($1)"; adb logcat -d -b crash; exit 1; fi
  if [ -n "$(adb shell pidof $P)" ]; then ok=$((ok+1)); echo "open $i ok ($1)"
  elif adb logcat -d -b all | grep "Killing.*$P" | grep -q "depends on provider com.google.android.gms"; then echo "open $i: Play services restarted ($1)"
  else echo "CLOSED on open $i ($1)"; adb logcat -d -b all | grep "$P" | tail -40; exit 1; fi
  [ $ok = 3 ] && break
done
[ $ok = 3 ] || { echo "never settled"; exit 1; }
# Share a food block into the app, closed and then open: it must not crash, and should say what it added
for n in 1 2; do
  [ $n = 1 ] && adb shell am force-stop $P; adb logcat -c
  adb shell "am start -W -a android.intent.action.SEND -t text/plain -n $P/.MainActivity --es android.intent.extra.TEXT '{\"food\":[{\"id\":\"ci$n$1\",\"date\":\"2027-01-01\",\"meal\":\"b\",\"name\":\"CI eggs\",\"kcal\":5}]}'"
  seen=no; for t in 1 2 3 4 5; do adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml | grep -q "added from Claude" && seen=yes && break; done
  echo "share $n ($1): message seen: $seen"
  if adb logcat -d -b crash | grep -q "$P"; then echo "CRASHED on share $n"; adb logcat -d -b crash; exit 1; fi
done
adb shell am force-stop $P; exit 0
