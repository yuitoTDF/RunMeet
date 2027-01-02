#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
v=$(<VERSION)
[[ $v =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
if [[ ${GITHUB_REF_TYPE:-} == tag && ${GITHUB_REF_NAME:-} != "v$v" ]]; then
  echo "Expected tag v$v" >&2
  exit 1
fi

bash scripts/android-apk.sh verify
out=dist/release
rm -rf "$out"
mkdir -p "$out"
cp dist/android/runmeet-android.apk "$out/runmeet-$v-android.apk"
cp dist/windows/runmeet-windows.zip "$out/runmeet-$v-windows-x64.zip"
if [[ -f "dist/windows/RunMeet-$v-win-x64.msi" ]]; then
  cp "dist/windows/RunMeet-$v-win-x64.msi" "$out/runmeet-$v-windows-x64.msi"
fi
for platform in linux-amd64 linux-arm64 windows-amd64 windows-arm64 darwin-amd64 darwin-arm64; do
  ext=''
  if [[ $platform == windows-* ]]; then ext=.exe; fi
  cp "dist/server/runmeet-server-$v-$platform$ext" "$out/"
done
cd "$out"
sha256sum runmeet-* > SHA256SUMS
