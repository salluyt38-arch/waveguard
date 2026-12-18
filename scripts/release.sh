#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
tools="$ANDROID_HOME/build-tools/37.0.0"
if [ ! -d "$tools" ]; then
    tools="$ANDROID_HOME/build-tools/36.0.0"
fi
if [ ! -x "$tools/zipalign" ] || [ ! -x "$tools/apksigner" ]; then
    echo "Install Android Build Tools 37.0.0 or 36.0.0" >&2
    exit 1
fi
keydir=${WAVEGUARD_KEY_DIR:-"$HOME/.local/share/waveguard"}
export WAVEGUARD_STORE="$keydir/release.p12"
test -r "$keydir/password" && test -r "$WAVEGUARD_STORE" || {
    echo "Missing signing files in $keydir" >&2
    exit 1
}
WAVEGUARD_PASSWORD=$(cat "$keydir/password")
export WAVEGUARD_PASSWORD
node --test tests/*.test.mjs
./gradlew testDebugUnitTest lintRelease assembleRelease
out=app/build/outputs/apk/release
apk="$out/app-release.apk"
"$tools/zipalign" -c -P 16 4 "$apk"
"$tools/apksigner" verify --verbose --print-certs "$apk"
cd "$out"
cp app-release.apk waveguard.apk
shasum -a 256 waveguard.apk > waveguard.apk.sha256
shasum -a 256 -c waveguard.apk.sha256
