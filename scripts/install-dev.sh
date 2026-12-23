#!/usr/bin/env bash
set -euo pipefail

# Builds and installs a side-by-side debug copy ("stickerboard dev",
# com.portavion.stickerboard.dev) alongside the release beta without touching
# its stickers, then seeds the dev library with bundled demo stickers (or a
# custom folder / Stickerboard backup .zip).
#
# Usage:
#   bash scripts/install-dev.sh                         # default 12 demo stickers
#   bash scripts/install-dev.sh --reset                 # wipe dev stickers & re-seed
#   bash scripts/install-dev.sh ~/Downloads/backup.zip  # seed from a backup zip
#   bash scripts/install-dev.sh /path/to/folder         # seed from a folder of images
#   ANDROID_SERIAL=<host:port> bash scripts/install-dev.sh

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
pkg="com.portavion.stickerboard.dev"
default_bundle="$root/web/src/assets/stickers"
reset=0
source_path=""

for arg in "$@"; do
  case "$arg" in
    --reset) reset=1 ;;
    -h|--help)
      sed -n '4,14p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      if [[ -n "$source_path" ]]; then
        echo "Unexpected extra argument: $arg" >&2
        exit 1
      fi
      source_path="$arg"
      ;;
  esac
done

source_path="${source_path:-$default_bundle}"
if [[ ! -e "$source_path" ]]; then
  echo "Sticker source not found: $source_path" >&2
  exit 1
fi

adb_bin="$(command -v adb || true)"
if [[ -z "$adb_bin" && -x /opt/homebrew/share/android-commandlinetools/platform-tools/adb ]]; then
  adb_bin="/opt/homebrew/share/android-commandlinetools/platform-tools/adb"
fi
if [[ -z "$adb_bin" ]]; then
  echo "adb not found on PATH." >&2
  exit 1
fi

serial="${ANDROID_SERIAL:-}"
if [[ -z "$serial" ]]; then
  mapfile_devices=()
  while IFS= read -r line; do
    [[ -n "$line" ]] && mapfile_devices+=("$line")
  done < <("$adb_bin" devices | awk 'NR>1 && $2=="device" {print $1}')
  if [[ ${#mapfile_devices[@]} -eq 0 ]]; then
    echo "No connected Android devices found. Connect your phone via USB or wireless adb." >&2
    exit 1
  elif [[ ${#mapfile_devices[@]} -gt 1 ]]; then
    echo "Multiple devices connected. Set ANDROID_SERIAL=<serial> and re-run:" >&2
    printf '  %s\n' "${mapfile_devices[@]}" >&2
    exit 1
  fi
  serial="${mapfile_devices[0]}"
fi

echo "Installing $pkg onto $serial..."
(cd "$root" && ANDROID_SERIAL="$serial" ./gradlew installDebug -Pdev)

existing="$("$adb_bin" -s "$serial" shell "run-as $pkg sh -c 'ls files/stickers 2>/dev/null | grep -E \"\\.(png|webp|gif|jpe?g)$\" | wc -l'" | tr -d '[:space:]')"
existing="${existing:-0}"

if [[ "$reset" -eq 1 || "$existing" -eq 0 ]]; then
  stage="$(mktemp -d)"
  tar_file="$(mktemp "${TMPDIR:-/tmp}/sb-dev-seed.XXXXXX.tar")"
  cleanup() {
    rm -rf "$stage" "$tar_file"
    "$adb_bin" -s "$serial" shell "rm -f /data/local/tmp/sb-dev-seed.tar" >/dev/null 2>&1 || true
  }
  trap cleanup EXIT

  if [[ -f "$source_path" && "$source_path" == *.zip ]]; then
    unzip -q "$source_path" -d "$stage"
  elif [[ -d "$source_path" ]]; then
    shopt -s nullglob nocaseglob
    for f in "$source_path"/*.png "$source_path"/*.webp "$source_path"/*.gif "$source_path"/*.jpg "$source_path"/*.jpeg; do
      cp "$f" "$stage/"
    done
    if [[ -d "$source_path/looks" ]]; then
      mkdir -p "$stage/looks"
      for f in "$source_path/looks"/*.png; do
        cp "$f" "$stage/looks/"
      done
    fi
    shopt -u nullglob nocaseglob
  else
    echo "Source must be a directory of images or a .zip backup: $source_path" >&2
    exit 1
  fi

  count="$(find "$stage" -maxdepth 1 -type f | wc -l | tr -d '[:space:]')"
  if [[ "$count" -eq 0 ]]; then
    echo "No sticker files found in $source_path" >&2
    exit 1
  fi

  COPYFILE_DISABLE=1 tar --format=ustar -C "$stage" -cf "$tar_file" .
  "$adb_bin" -s "$serial" push "$tar_file" /data/local/tmp/sb-dev-seed.tar >/dev/null
  if [[ "$reset" -eq 1 ]]; then
    "$adb_bin" -s "$serial" shell "run-as $pkg sh -c 'rm -rf files/stickers cache/stickers && mkdir -p files/stickers'"
  else
    "$adb_bin" -s "$serial" shell "run-as $pkg sh -c 'mkdir -p files/stickers'"
  fi
  "$adb_bin" -s "$serial" shell "cat /data/local/tmp/sb-dev-seed.tar | run-as $pkg sh -c 'tar -xf - -C files/stickers'"
  echo "Seeded $count stickers into $pkg."
else
  echo "Keeping $existing existing stickers in $pkg (pass --reset to re-seed)."
fi

"$adb_bin" -s "$serial" shell am start -n "$pkg/com.portavion.stickerboard.MainActivity" >/dev/null
echo "Launched stickerboard dev. Enable 'stickerboard dev' in keyboard settings to test."
echo "Logs: adb -s $serial logcat -s stickerboard stickerboard-fx"
