#!/usr/bin/env bash
# Records with the app on an emulator and fails if it crashes or saves nothing playable.
set -uo pipefail
APK=$1; PKG=com.fieldlight.aihdrvideo; IMAGE="system-images;android-34;google_apis;x86_64"
mkdir -p evidence
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
yes | sdkmanager --licenses >/dev/null 2>&1
sdkmanager "$IMAGE" emulator platform-tools >/dev/null || exit 1
echo no | avdmanager create avd -n test -k "$IMAGE" -d pixel_5 --force || exit 1
emulator -avd test -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-back virtualscene -cores 4 -memory 4096 > evidence/emulator.txt 2>&1 &
timeout 420 adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done' || exit 1
sleep 10
adb install -g "$APK" || exit 1
adb logcat -c
adb shell am start -W -n $PKG/.MainActivity
sleep 20

tap() { # taps the middle of the first element showing the given text
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml evidence/ui.xml >/dev/null 2>&1
  local at; at=$(python3 - "$1" "${2:-0}" <<'P'
import re,sys
m=re.search(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%re.escape(sys.argv[1]),open('evidence/ui.xml').read())
if m: a,b,c,d=map(int,m.groups()); print((a+c)//2,(b+d)//2-int(sys.argv[2]))
P
)
  echo "tap '$1' at $at"; [ -n "$at" ] && adb shell input tap $at
}
shot() { adb exec-out screencap -p > "evidence/$1.png"; }

shot 1-ready
tap INFO; sleep 3; shot 2-info; tap INFO; sleep 1
tap "TAP TO RECORD" 170; sleep 15; shot 3-recording
tap STOP 170; sleep 6; shot 4-saved
tap "SMART VIDEO ON"; sleep 3; shot 5-off; tap "SMART VIDEO OFF"; sleep 3
adb shell input keyevent HOME; sleep 4
adb shell am start -W -n $PKG/.MainActivity; sleep 8; shot 6-returned
tap INFO; sleep 3; shot 7-info-again

adb logcat -d > evidence/logcat.txt
FILE=$(adb shell ls -t /sdcard/Movies/AIHDRVideo/ | head -1 | tr -d '\r')
[ -n "$FILE" ] && adb pull "/sdcard/Movies/AIHDRVideo/$FILE" evidence/recording.mp4
grep -E "VideoEngine|FATAL EXCEPTION|AndroidRuntime" evidence/logcat.txt | grep -v "D AndroidRuntime\|I AndroidRuntime" | head -40
adb emu kill
if grep -q "FATAL EXCEPTION" evidence/logcat.txt; then echo "App crashed"; exit 1; fi
if grep -q "Video engine stopped" evidence/logcat.txt; then echo "Video engine failed"; exit 1; fi
[ -s evidence/recording.mp4 ] || { echo "No recording was saved"; exit 1; }
echo "Recorded $(stat -c %s evidence/recording.mp4) bytes"
