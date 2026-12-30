set -euo pipefail
v=$(cat VERSION)
[[ $v =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ && $GITHUB_REF_NAME == v$v ]]
: "${TOKEN:?missing job token}"
mkdir -p dist/release
cp android/app/build/outputs/apk/debug/app-debug.apk "dist/release/runmeet-$v-android-debug.apk"
for pair in linux-amd64 windows-amd64 darwin-arm64 linux-arm64; do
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
api=${GITHUB_SERVER_URL/http:/https:}/api/v1/repos/$GITHUB_REPOSITORY/releases
request(){ curl -fsS -H "Authorization: token $TOKEN" "$@"; }
id=$(request "$api" -H 'Content-Type: application/json' -d "{\"tag_name\":\"v$v\",\"name\":\"RunMeet $v\",\"draft\":true}" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
for file in *; do
 request "$api/$id/assets?name=$file" -F "attachment=@$file" >/dev/null
done
request -X PATCH "$api/$id" -H 'Content-Type: application/json' -d '{"draft":false}' >/dev/null
