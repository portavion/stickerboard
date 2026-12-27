#!/usr/bin/env bash
# Scores the app's cutouts on labelled real photos, on the device in ANDROID_SERIAL.
# Installs a separate com.portavion.stickerboard.bench app and removes it afterwards, so a phone's stickers are safe.
# usage: scripts/cutout/bench.sh [photos per set]   (cutouts and summary land in build/cutout-bench/results)
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
count="${1:-48}"
if [[ ! $count =~ ^[1-9][0-9]*$ ]]; then
  echo "Expected a positive photo count per set" >&2
  exit 1
fi
photos="$root/build/cutout-bench/photos-$count"
results="$root/build/cutout-bench/results"
device=/data/local/tmp/cutout-bench
app=com.portavion.stickerboard.bench

if [[ ! -d $photos || $(find "$photos" -name 'v_*.jpg' | wc -l) -ne $count ]]; then
  rm -rf "$photos.part"
  uv run "$root/scripts/cutout/photos.py" "$photos.part" "$count"
  rm -rf "$photos"
  mv "$photos.part" "$photos"
fi
"$root/gradlew" -p "$root" -q -Pbench :app:assembleDebug :app:assembleDebugAndroidTest

adb install -r -t "$root/app/build/outputs/apk/debug/app-debug.apk" >/dev/null
trap 'adb uninstall "$app.test" >/dev/null || true; adb uninstall "$app" >/dev/null || true; adb shell rm -rf "$device"' EXIT
adb install -r -t "$root/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
adb shell "rm -rf $device && mkdir -p $device"
adb push -q "$photos/." "$device/"
adb shell chmod -R a+rX "$device"
adb shell am instrument -w -e class com.portavion.stickerboard.CutoutBenchmarkTest \
  "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee /dev/stderr | grep '^OK' >/dev/null
rm -rf "$results"
adb pull -q "/sdcard/Android/data/$app/files/cutouts" "$results"
cat "$results/summary.txt"
