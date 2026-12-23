#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
pool=$PWD
delivery=$(cd "${1:?Pass the local Content Delivery SDK checkout}" && pwd)
mode=${2:-direct}
export ANDROID_HOME=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
serial=${ANDROID_SERIAL:-emulator-5554}
[[ "$serial" = emulator-* ]] || { echo "Select a running local Android emulator" >&2; exit 2; }
adb=("$ANDROID_HOME/platform-tools/adb" -s "$serial")
package=com.reelsaga.playback.pool.test
permission=android.permission.ACCESS_LOCAL_NETWORK

apk="$pool/sdk/build/outputs/apk/androidTest/sdk-androidTest.apk"
if [[ "${POOL_RTC_SKIP_BUILD:-false}" != true ]]; then
    ./gradlew "-PcontentDeliverySource=$delivery" :sdk:assembleAndroidDeviceTest
    "$delivery/samples/ios/build-simulator.sh"
fi
"${adb[@]}" install -r "$apk" >/dev/null
granted=false
cleanup() {
    if [[ "$granted" == true ]]; then
        "${adb[@]}" shell pm revoke "$package" "$permission" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT
android_api=$("${adb[@]}" shell getprop ro.build.version.sdk | tr -d '\r')
if [[ "$android_api" -ge 37 ]] &&
    ! "${adb[@]}" shell dumpsys package "$package" | awk -v permission="$permission" '
        index($0, permission ": granted=true") { granted=1 } END { exit !granted }
    '; then
    "${adb[@]}" shell pm grant "$package" "$permission"
    granted=true
fi

reports="$pool/build/reports/pool-peer-playback"
DELIVERY_RTC_SKIP_BUILD=true \
DELIVERY_RTC_REPORT_ROOT="$reports" \
DELIVERY_RTC_ANDROID_APK="$apk" \
DELIVERY_RTC_ANDROID_TEST_APK="$apk" \
DELIVERY_RTC_ANDROID_TEST_CLASS=com.reelsaga.playback.pool.PoolPeerPlaybackTest \
DELIVERY_RTC_ANDROID_TEST_RUNNER="$package/androidx.test.runner.AndroidJUnitRunner" \
"$delivery/services/verify-mobile-rtc.sh" "$mode"
rg 'POOL_PLAYBACK_PASS' "$reports/$mode/android.log"
