#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:?}/build-tools/35.0.0"
apk=dist/android/runmeet-android.apk
unsigned=dist/android/runmeet-android-unsigned.apk

check_package() {
  local info v code major minor patch
  v=$(<VERSION)
  IFS=. read -r major minor patch <<< "$v"
  code=$((major * 1000000 + minor * 1000 + patch))
  info=$("$tools/aapt" dump badging "$1")
  [[ $info == "package: name='dev.runmeet' versionCode='$code' versionName='$v' "* && $info != *application-debuggable* ]] || {
    echo 'APK 包名或版本不符，或仍允许调试' >&2
    exit 1
  }
}

case ${1:-} in
  sign)
    check_package "$unsigned"
    umask 077
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    # APK 内部时间为发布签名前的北京时间（UTC+8，ZIP 精度 2 秒），不是 CI 编译时间。
    cp "$unsigned" "$tmp/aligned.apk"
    stamp=$(python3 scripts/apk-time.py "$tmp/aligned.apk")
    "$tools/zipalign" -c 4 "$tmp/aligned.apk"
    printf '%s' "${ANDROID_KEYSTORE_BASE64:?}" | base64 -d > "$tmp/key.p12"
    unset ANDROID_KEYSTORE_BASE64
    "$tools/apksigner" sign --ks "$tmp/key.p12" --ks-key-alias runmeet \
      --ks-pass env:ANDROID_KEYSTORE_PASSWORD --v4-signing-enabled false \
      --out "$apk" "$tmp/aligned.apk"
    unset ANDROID_KEYSTORE_PASSWORD
    python3 scripts/apk-time.py "$apk" --verify "$stamp" >/dev/null
    echo "RunMeet APK time: $stamp"
    ;;
  verify) ;;
  *) echo 'Usage: android-apk.sh sign|verify' >&2; exit 2 ;;
esac

check_package "$apk"
"$tools/zipalign" -c 4 "$apk"
signers=$("$tools/apksigner" verify --verbose --print-certs "$apk")
fingerprint=$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<< "$signers")
[[ $fingerprint =~ ^[a-f0-9]{64}$ && $fingerprint == "$(<clients/android/release.sha256)" ]] || {
  echo 'APK 签名证书与 RunMeet 正式证书不符' >&2
  exit 1
}
echo "RunMeet APK certificate SHA-256: $fingerprint"
