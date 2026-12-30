set -euo pipefail
v=$(cat VERSION)
[[ $v =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
if [[ ${GITHUB_REF:-} == refs/tags/* ]]; then [[ $GITHUB_REF_NAME == v$v ]]; fi
mkdir -p dist
mkdir dist/release
cp android/app/build/outputs/apk/debug/app-debug.apk "dist/release/runmeet-$v-android-debug.apk"
for pair in linux-amd64 windows-amd64 darwin-arm64 darwin-amd64 linux-arm64 windows-arm64; do
 export GOOS=${pair%-*} GOARCH=${pair#*-}
 make build
 ext=''
 if [[ $GOOS == windows ]]; then ext=.exe; fi
 for app in client server; do
  cp "dist/runmeet-$app$ext" "dist/release/runmeet-$app-$v-$pair$ext"
 done
done
cd dist/release
sha256sum runmeet-* > SHA256SUMS
