set -euo pipefail
data=$(mktemp -d)
export RUNMEET_ADMIN_KEY=$(openssl rand -hex 24)
"${RUNMEET_SERVER:-dist/server/runmeet-server}" -port 19443 -turn 0 -data "$data" &
server=$!
trap 'kill "$server" || true; rm -rf "$data"' EXIT

admin() {
  curl -kfsS --retry 4 --retry-connrefused --max-time 10 --noproxy '*' \
    -H "Authorization: Bearer $RUNMEET_ADMIN_KEY" -X POST "https://127.0.0.1:19443/$1"
}
admin 'address?address=127.0.0.1:19443' >/dev/null
admin 'start?title=Native' | jq -er .url | java -Dfile.encoding=UTF-8 -Djava.awt.headless=true \
  -Djava.util.prefs.userRoot="$data" -cp "clients/windows/build/bundle/*${EXTRA_RTC_CLASSPATH:-}" tests/NativeMeeting.java
