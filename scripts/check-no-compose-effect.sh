#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
pattern='\b(LaunchedEffect|DisposableEffect|SideEffect)[[:space:]]*\(|import[[:space:]]+androidx\.compose\.runtime\.(LaunchedEffect|DisposableEffect|SideEffect)'

if command -v rg >/dev/null 2>&1; then
  scan=(rg -n --glob '*.kt' --glob '!**/build/**')
else
  scan=(grep -rEn --include='*.kt' --exclude-dir=build)
fi

if hits="$("${scan[@]}" "$pattern" "$root")"; then
  echo "Compose effect APIs are banned. Load data before render or use an event." >&2
  printf '%s\n' "$hits" >&2
  exit 1
else
  status=$?
  [[ $status == 1 ]] || exit "$status"
fi
