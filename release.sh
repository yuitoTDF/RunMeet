set -euo pipefail
v=$(cat VERSION)
[[ $v =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
if [[ ${GITHUB_REF:-} == refs/tags/* ]]; then [[ $GITHUB_REF_NAME == v$v ]]; fi
mkdir -p dist
mkdir dist/release
cp android/app/build/outputs/apk/debug/app-debug.apk "dist/release/runmeet-$v-android-debug.apk"
cp dist/runmeet-windows.zip "dist/release/runmeet-$v-windows-x64.zip"
make website
(cd dist/website && zip -qr "../release/runmeet-$v-website.zip" .)
for pair in linux-amd64 windows-amd64 darwin-arm64 darwin-amd64 linux-arm64 windows-arm64; do
 export GOOS=${pair%-*} GOARCH=${pair#*-}
 make server
 ext=''
 if [[ $GOOS == windows ]]; then ext=.exe; fi
 cp "dist/server/runmeet-server$ext" "dist/release/runmeet-server-$v-$pair$ext"

done
cd dist/release
sha256sum runmeet-* > SHA256SUMS
