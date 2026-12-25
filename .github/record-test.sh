#!/usr/bin/env bash
# Records with the app on an emulator and fails if it crashes or saves nothing playable.
set -uo pipefail
APK=$1; PKG=com.fieldlight.aihdrvideo; IMAGE="system-images;android-34;google_apis;x86_64"
mkdir -p evidence "$HOME/.android/avd"
export ANDROID_AVD_HOME="$HOME/.android/avd"
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
yes | sdkmanager --licenses >/dev/null 2>&1
sdkmanager "$IMAGE" emulator platform-tools >/dev/null || exit 1
echo no | avdmanager create avd -n test -k "$IMAGE" -d pixel_5 --force || exit 1
emulator -avd test -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-back virtualscene -cores 4 -memory 4096 > evidence/emulator.txt 2>&1 &
timeout 420 adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done' || { echo 'Emulator did not start'; tail -30 evidence/emulator.txt; exit 1; }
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
report() { # prints what the info panel says
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml evidence/ui.xml >/dev/null 2>&1; cp evidence/ui.xml evidence/panel.xml
  python3 -c "import re,html;[print('PANEL',l) for t in re.findall(r'text=\"([^\"]+)\"',open('evidence/ui.xml').read()) for l in html.unescape(t).split(chr(10))]"
}
shot() { adb exec-out screencap -p > "evidence/$1.png"; }

shot 1-ready
tap INFO; sleep 3; shot 2-info; report; tap INFO; sleep 1
tap "TAP TO RECORD" 170; sleep 15; shot 3-recording
tap STOP 170; sleep 6; shot 4-saved
tap "SMART VIDEO ON"; sleep 3; shot 5-off; tap "SMART VIDEO OFF"; sleep 3
adb shell input keyevent HOME; sleep 4
adb shell am start -W -n $PKG/.MainActivity; sleep 8; shot 6-returned
tap INFO; sleep 3; shot 7-info-again; report

# Again with every step forced on, however slow the emulator is.
adb shell am force-stop $PKG; sleep 2
adb shell am start -W -n $PKG/.MainActivity --ez holdFullProcessing true; sleep 15
tap INFO; sleep 3; report; tap INFO; sleep 1; shot 8-full
tap "TAP TO RECORD" 170; sleep 15; tap STOP 170; sleep 8

adb logcat -d > evidence/logcat.txt
FILE=$(adb shell ls -t /sdcard/Movies/AIHDRVideo/ | head -1 | tr -d '\r')
[ -n "$FILE" ] && adb pull "/sdcard/Movies/AIHDRVideo/$FILE" evidence/recording.mp4
grep -E "VideoEngine|FATAL EXCEPTION|AndroidRuntime" evidence/logcat.txt | grep -v "D AndroidRuntime\|I AndroidRuntime" | head -40
adb emu kill
if grep -q "FATAL EXCEPTION" evidence/logcat.txt; then echo "App crashed"; exit 1; fi
if grep -q "Video engine stopped" evidence/logcat.txt; then echo "Video engine failed"; exit 1; fi
[ -s evidence/recording.mp4 ] || { echo "No recording was saved"; exit 1; }
echo "Recorded $(stat -c %s evidence/recording.mp4) bytes"
which ffmpeg >/dev/null || sudo apt-get install -y -q ffmpeg >/dev/null 2>&1
ffprobe -v error -count_frames -show_entries stream=codec_type,codec_name,width,height,nb_read_frames,duration:stream_side_data=rotation -of compact evidence/recording.mp4 | sed 's/^/VIDEO /'
# A small contact sheet in the log, so results can be checked without downloading files.
ffmpeg -v error -y -ss 5 -i evidence/recording.mp4 -frames:v 1 -vf scale=-2:480 evidence/still.png
args=(); n=0; for f in evidence/1-ready.png evidence/2-info.png evidence/3-recording.png evidence/6-returned.png evidence/8-full.png evidence/still.png; do [ -s "$f" ] && args+=(-i "$f") && n=$((n+1)); done
chain=""; for i in $(seq 0 $((n-1))); do chain+="[$i]scale=-2:480,setsar=1[s$i];"; done; for i in $(seq 0 $((n-1))); do chain+="[s$i]"; done
ffmpeg -v error -y "${args[@]}" -filter_complex "${chain}hstack=$n" -q:v 6 evidence/sheet.jpg && base64 -w 1000 evidence/sheet.jpg | sed 's/^/SHEET /'
CLAIMED=$(python3 -c "import re;m=re.search(r'Recording size: (\d+) x (\d+)',open('evidence/panel.xml').read());print(m and m.group(1)+'x'+m.group(2))")
ACTUAL=$(ffprobe -v error -select_streams v -show_entries stream=width,height -of csv=p=0:s=x evidence/recording.mp4 | head -1 | cut -dx -f1,2)
echo "VIDEO size claimed $CLAIMED, recorded $ACTUAL"
[ "$CLAIMED" = "$ACTUAL" ] || { echo "Recording size does not match the app"; exit 1; }
