#!/usr/bin/env bash
set -euo pipefail
: "${NOMAD_ALLOC_ID:?Submit this check through nomad-heavy}"
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK in Launch}"
: "${ZONEKIT_EMULATOR_SDK:?Set it to the Android SDK with the emulator}"
export ANDROID_ADB_SERVER_PORT=5039
unset ADB_SERVER_SOCKET ANDROID_SERIAL ANDROID_ADB_SERVER_ADDRESS
port=5584
serial=emulator-$port
image='system-images;android-35;google_apis;x86_64'
boot_seconds=600
memory_mb=2048
adb_bin=$ZONEKIT_EMULATOR_SDK/platform-tools/adb
adb() { "$adb_bin" -s "$serial" "$@"; }
test -w /dev/kvm && test -f "$ZONEKIT_EMULATOR_SDK/system-images/android-35/google_apis/x86_64/system.img" || { echo 'Need KVM and API 35 Google APIs x86_64' >&2; exit 1; }
listeners=$(ss -H -ltn "sport = :$ANDROID_ADB_SERVER_PORT or sport = :$port or sport = :$((port+1))")
[[ -z $listeners ]] || { echo "Android ports busy: $listeners" >&2; exit 1; }
work=$(mktemp -d)
export ANDROID_AVD_HOME=$work/avd ANDROID_USER_HOME=$work/user
mkdir "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
cleanup() {
    if [[ -n ${pid:-} ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" || true
    fi
    if [[ -n ${server:-} ]]; then "$adb_bin" kill-server || echo 'Could not stop private ADB server' >&2; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
export FOCUSBLOCK_SIGNING_DIR=$work/signing
mkdir "$FOCUSBLOCK_SIGNING_DIR"
pass=$(head -c 24 /dev/urandom | base64)
keytool -genkeypair -keystore "$FOCUSBLOCK_SIGNING_DIR/proof.jks" -alias proof -dname CN=Disposable -keyalg RSA -storepass "$pass" -keypass "$pass"
printf 'storeFile=proof.jks\nkeyAlias=proof\nstorePassword=%s\nkeyPassword=%s\n' "$pass" "$pass" > "$FOCUSBLOCK_SIGNING_DIR/signing.properties"
./gradlew --no-daemon :focusblock-app:assembleDebug
"$adb_bin" start-server
server=1
printf 'no\n' | env ANDROID_HOME="$ZONEKIT_EMULATOR_SDK" ANDROID_SDK_ROOT="$ZONEKIT_EMULATOR_SDK" "$ZONEKIT_EMULATOR_SDK"/cmdline-tools/*/bin/avdmanager create avd -n proof -k "$image" -d pixel_6
env ANDROID_HOME="$ZONEKIT_EMULATOR_SDK" ANDROID_SDK_ROOT="$ZONEKIT_EMULATOR_SDK" "$ZONEKIT_EMULATOR_SDK/emulator/emulator" -avd proof -port "$port" -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics -gpu swiftshader_indirect -accel on -memory "$memory_mb" -wipe-data >"$work/boot.log" 2>&1 &
pid=$!
timeout "$boot_seconds" "$adb_bin" -s "$serial" wait-for-device
deadline=$((SECONDS+boot_seconds))
until [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; do
    if (( SECONDS >= deadline )); then cat "$work/boot.log" >&2; exit 1; fi
    sleep 2
done
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]] || { echo 'Expected emulator' >&2; exit 1; }
echo "$serial booted"
adb install -t focusblock-app/build/outputs/apk/debug/focusblock-app-debug.apk
adb shell am start -W -n io.github.brainage04.focusblock/.MainActivity
mkdir build-proof
snapshot() {
    adb shell uiautomator dump /sdcard/view.xml
    adb exec-out cat /sdcard/view.xml > "build-proof/$1.xml"
    adb exec-out screencap -p > "build-proof/$1.png"
}
require() { grep -F "text=\"$2\"" "build-proof/$1.xml" >/dev/null || { echo "Missing $2 in $1" >&2; exit 1; }; }
tap() {
    require "$1" "$2"
    bounds=$(sed -n "s/.* text=\"$2\"[^>]* bounds=\"\([^\"]*\)\".*/\1/p" "build-proof/$1.xml")
    [[ $bounds =~ ^\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]$ ]] || { echo "No bounds for $2" >&2; exit 1; }
    echo "Tap $2"
    adb shell input tap "$(( (BASH_REMATCH[1]+BASH_REMATCH[3])/2 ))" "$(( (BASH_REMATCH[2]+BASH_REMATCH[4])/2 ))"
}
snapshot initial
require initial FocusBlock
require initial 'Local zone: unknown'
require initial 'Server office: unknown'
require initial 'Pending events: 0'
require initial '1h 30m'
tap initial '-15m'
snapshot shorter
require shorter '1h 15m'
tap shorter '+15m'
snapshot restored
require restored '1h 30m'
tap restored Refresh
snapshot refreshed
require refreshed 'Office day: unknown'
require refreshed 'Pending events: 0'
echo 'Verified offline status and lunch duration'
