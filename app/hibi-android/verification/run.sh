#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

fail() { echo "$*" >&2; exit 1; }
[[ $# == 2 ]] || fail 'Usage: ./verification/run.sh emulator-PORT capture|verify|update'
serial=$1
mode=$2
[[ $serial =~ ^emulator-[0-9]+$ ]] || fail 'Select a dedicated emulator by its explicit adb serial.'
case $mode in capture|verify|update) ;; *) fail "Unknown mode: $mode" ;; esac
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
: "${JAVA_HOME:?Set JAVA_HOME to your JDK}"
adb() { "$ANDROID_HOME/platform-tools/adb" -s "$serial" "$@"; }
prop() { adb shell getprop "$1"; }

api=$(prop ro.build.version.sdk)
case $api in
    36) build_id=BE2A.250530.026.F3; incremental=13894323 ;;
    37) build_id=CE2A.260420.051.A3; incremental=16571990 ;;
    *) fail "Unsupported API: $api" ;;
esac
profile="hibi-api$api"
[[ $(adb emu avd name | tr -d '\r' | sed -n '1p') == "$profile" ]] || fail "Refusing to modify any AVD other than $profile."
[[ $(prop sys.boot_completed) == 1 ]] || fail 'Wait for the AVD to complete boot.'
[[ $(prop ro.build.id) == "$build_id" && $(prop ro.build.version.incremental) == "$incremental" ]] || fail 'Wrong system image revision; see README.md.'
locale=$(prop persist.sys.locale)
[[ ${locale:-$(prop ro.product.locale)} == en-US ]] || fail 'Set the AVD language to English (United States).'
[[ $(adb shell wm size | tail -1) == *' 1080x1920' && $(adb shell wm density | tail -1) == *' 420' ]] || fail 'Expected 1080x1920 at 420 dpi.'
[[ $(adb shell settings get system font_scale) == 1.0 ]] || fail 'Use the default font size (1.0).'
launcher=com.google.android.apps.nexuslauncher
home=$(adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1)
[[ $home == "$launcher/"* ]] || fail "Expected Pixel Launcher as Home; got $home"
version() {
    adb shell dumpsys package "$1" | awk '/versionCode=/ && !seen++ {sub(/versionCode=/, "", $1); print $1}'
}
launcher_version=$(version "$launcher")
[[ $launcher_version == 907 ]] || fail "Expected Pixel Launcher version code 907; got ${launcher_version:-unknown}. See README.md."

mkdir -p "build/verification/$profile"
out=$(mktemp -d "build/verification/$profile/$mode.XXXXXX")
echo "Evidence: $PWD/$out"
pkg=io.calcifer.hibi.demo
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
apksigner="$ANDROID_HOME/build-tools/36.0.0/apksigner"

{
    printf 'profile=%s\nserial=%s\napi=%s\nrelease=%s\nlauncher=%s\nlauncher-version-code=%s\n' "$profile" "$serial" "$api" "$(prop ro.build.version.release)" "$home" "$launcher_version"
    prop ro.build.fingerprint
} | tee "$out/profile.txt"

instrument() {
    local name=$1 test_class=$2
    adb shell am instrument -w -r -e class "$pkg.$test_class" "$runner" > "$out/$name.txt" 2>&1 || return 1
    # am instrument can exit successfully even when an assertion fails.
    grep -Fxq 'OK (1 test)' "$out/$name.txt"
}
failure_screen() {
    local path="$out/$1-failure.png"
    if adb exec-out screencap -p > "$path" && [[ -s $path ]]; then
        echo "Post-failure screenshot: $path" >&2
    fi
}
widget_ids() {
    adb shell dumpsys appwidget | awk -v component="$pkg/$pkg.HelloWidgetReceiver" -v rendered="${1:-0}" '
        /^Widgets:/ { widgets=1 }
        widgets && /] id=/ { id=$2; hibi=0 }
        widgets && /provider=/ && index($0, component) { hibi=1; if (!rendered) print id }
        hibi && rendered && /views=android\.widget\.RemoteViews@/ { print id }
    '
}
certificate() {
    "$apksigner" verify --print-certs "$1" | awk -F ': ' '/certificate SHA-256 digest:/ {print $2}'
}

if [[ $mode == update ]]; then
    [[ $(version "$pkg") == 1 ]] || fail 'First run capture or verify (installs version code 1 and places the widget).'
    widget_ids > "$out/widget-before.txt"
    [[ $(wc -l < "$out/widget-before.txt") == 1 ]] || fail 'Expected one placed Hibi widget before update.'
    # Inspect the installed base APK, not the last local build which may have been replaced.
    installed=$(adb shell pm path "$pkg" | sed -n 's/^package:\(.*\/base\.apk\)$/\1/p')
    [[ -n $installed ]] || fail 'No installed Hibi base APK found.'
    adb exec-out cat "$installed" > "$out/before.apk"
    before=$(certificate "$out/before.apk")
    ./gradlew -PhibiVersionCode=2 assembleDebug | tee "$out/gradle.txt"
    after=$(certificate "$apk")
    [[ -n $before && $before == "$after" ]] || fail 'Debug certificate changed; refusing update.'
    printf 'certificate-sha256=%s\nversion-before=1\n' "$before" | tee "$out/update.txt"
    adb install -r "$apk" | tee -a "$out/update.txt"
    [[ $(version "$pkg") == 2 ]] || fail 'Expected installed version code 2.'
    echo 'version-after=2' | tee -a "$out/update.txt"
    widget_ids > "$out/widget-after.txt"
    cmp "$out/widget-before.txt" "$out/widget-after.txt" || fail 'The placed widget ID changed.'
    # Starting instrumentation can restart the app process mid-broadcast. Wait for the
    # replacement receiver to publish its RemoteViews before launching the tap test.
    for ((attempt = 0; attempt < 30; attempt++)); do
        widget_ids 1 > "$out/widget-rendered.txt"
        if cmp -s "$out/widget-after.txt" "$out/widget-rendered.txt"; then break; fi
        sleep 1
    done
    cmp "$out/widget-after.txt" "$out/widget-rendered.txt" || fail 'The replacement widget never rendered.'
    if ! instrument update-test PlacedWidgetTest; then
        failure_screen update
        fail "Updated widget test failed: $out/update-test.txt"
    fi
    echo "PASS: same widget ID and certificate; placed widget opens updated Hibi."
    exit 0
fi

./gradlew -PhibiVersionCode=1 assembleDebug assembleDebugAndroidTest | tee "$out/gradle.txt"
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
adb shell cmd uimode night no
adb shell wm user-rotation lock 0
# Exclude activity and launcher transition frames from reference captures.
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb shell settings put global "$scale" 0
done
airplane=$(adb shell settings get global airplane_mode_on)
wifi=$(adb shell settings get global wifi_on)
mobile=$(adb shell settings get global mobile_data)
printf 'airplane_mode_on=%s\nwifi_on=%s\nmobile_data=%s\n' "$airplane" "$wifi" "$mobile" | tee "$out/offline.txt"
[[ $airplane == 1 && $wifi == 0 && $mobile == 0 ]] || fail 'Could not set offline test state.'
# Restore the default Home workspace on this disposable AVD only. Never do this on a phone.
for package in "$pkg.test" "$pkg"; do
    if adb shell pm path "$package" | grep -q '^package:'; then adb uninstall "$package"; fi
done
adb shell pm clear "$launcher" | grep -Fx Success
adb shell input keyevent KEYCODE_HOME
adb install "$apk" | tee "$out/install.txt"
adb install "$test_apk" | tee -a "$out/install.txt"
[[ $(version "$pkg") == 1 ]] || fail 'Expected installed version code 1.'

status=0
for surface in app widget; do
    case $surface in app) test_class=HelloActivityTest ;; widget) test_class=LauncherWidgetTest ;; esac
    if instrument "$surface" "$test_class"; then
        echo "PASS: $profile $surface functional ($out/$surface.txt)"
    else
        echo "FAIL: $profile $surface functional ($out/$surface.txt)" >&2
        failure_screen "$surface"
        status=1
    fi
    if adb shell run-as "$pkg" test -s "files/verification/$surface.png"; then
        adb exec-out run-as "$pkg" cat "files/verification/$surface.png" > "$out/$surface.png"
        if [[ $mode == verify ]]; then
            "$JAVA_HOME/bin/java" -Djava.awt.headless=true verification/CompareImages.java \
                "verification/references/$profile/$surface.png" "$out/$surface.png" "$out/$surface-diff.png" \
                2>&1 | tee "$out/$surface-visual.txt" || status=1
        fi
    else
        echo "FAIL: no $surface screenshot" >&2
        status=1
    fi
done
exit "$status"
