#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

mirror="${1:-${STICKERBOARD_MIRROR:-$HOME/projects/portavion.github.io}}"
html="$root/docs/privacy/index.html"
url="https://portavion.github.io/stickerboard/privacy/"

if [[ ! -f $html ]]; then
  echo "missing $html" >&2
  exit 1
fi

./gradlew :app:testDebugUnitTest --tests 'com.portavion.stickerboard.PrivacyDocTest'

if [[ ! -d $mirror/.git ]]; then
  echo "Mirror repo not found at $mirror. Clone portavion.github.io there or set STICKERBOARD_MIRROR." >&2
  exit 1
fi

cd "$mirror"
page=stickerboard/privacy/index.html
branch=$(git symbolic-ref --short HEAD)
upstream=$(git rev-parse --symbolic-full-name '@{upstream}')
origin=$(git remote get-url origin)
push_url=$(git remote get-url --push --all origin)
if [[ $upstream != "refs/remotes/origin/$branch" || $origin != "$push_url" ]]; then
  echo "Expected the mirror to fetch and push the same origin/$branch" >&2
  exit 1
fi
dirty=$(git status --porcelain -- "$page" .nojekyll)
if [[ -n $dirty || -L stickerboard || -L stickerboard/privacy || -L $page || -L .nojekyll ]]; then
  echo "Refusing to overwrite local changes or symlinks in the privacy mirror" >&2
  exit 1
fi

git fetch --no-tags origin "refs/heads/$branch"
base=$(git rev-parse FETCH_HEAD)
head=$(git rev-parse HEAD)
effective="$(sed -n 's/.*Effective \([0-9][0-9-]*\).*/\1/p' "$html" | head -1)"
message="stickerboard privacy notice ${effective:-update}"
if [[ $head == "$base" ]] && { [[ ! -f .nojekyll ]] || ! cmp -s "$html" "$page"; }; then
  mkdir -p stickerboard/privacy
  cp "$html" "$page"
  touch .nojekyll
  git add -- "$page" .nojekyll
  git commit --only -m "$message" -- "$page" .nojekyll
  head=$(git rev-parse HEAD)
fi

if [[ $head != "$base" ]]; then
  pending=$(git log -1 --format='%P %s' "$head")
  if [[ $pending != "$base $message" || ! -f .nojekyll ]] ||
     ! git diff --quiet "$base" "$head" -- . ":(exclude)$page" ':(exclude).nojekyll' ||
     ! git show "$head:$page" | cmp -s - "$html"; then
    echo "Expected only the current privacy update ahead of origin/$branch" >&2
    exit 1
  fi
  git push --no-follow-tags origin "$head:refs/heads/$branch"
fi

for _ in $(seq 1 24); do
  if curl -fsSL "$url" | cmp -s - "$html"; then
    echo "Live page matches $html"
    exit 0
  fi
  sleep 5
done

echo "GitHub Pages is not serving the committed HTML yet at $url. Re-run after Pages catches up." >&2
exit 1
