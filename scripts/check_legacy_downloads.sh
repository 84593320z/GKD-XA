#!/usr/bin/env bash
# Run after connectedGkdDebugAndroidTest with both APKs left installed:
# ANDROID_SERIAL=emulator-5554 ADB=adb bash scripts/check_legacy_downloads.sh
# Use a disposable test AVD. The exit trap restores grants, but cannot undo
# process restarts or recover from a disconnected emulator or SIGKILL.
set -euo pipefail

die() { echo "Legacy downloads: $*" >&2; exit 1; }

serial=${ANDROID_SERIAL:-}
[[ $# == 0 && $serial =~ ^emulator-[0-9]+$ ]] || die 'Set ANDROID_SERIAL to an explicit emulator serial. No arguments accepted.'
pkg=li.songe.gkdx.debug
runner=$pkg.test/androidx.test.runner.AndroidJUnitRunner
suite=li.gkd.app.DevicePersistenceInstrumentedTest
method=downloadsPublishCompleteFilesAndCleanUpFailedWrites
read_perm=android.permission.READ_EXTERNAL_STORAGE
write_perm=android.permission.WRITE_EXTERNAL_STORAGE

device() {
    # Keep Git Bash from treating the runner component as a Windows path.
    MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' "${ADB:-adb}" -s "$serial" "$@" | tr -d '\r'
}

[[ $(device get-serialno) == "$serial" ]] || die 'Wrong device'
[[ $(device shell getprop ro.kernel.qemu) == 1 ]] || die 'Expected an Android emulator'
api=$(device shell getprop ro.build.version.sdk)
[[ $api =~ ^2[678]$ && $api == "${EXPECTED_API:-$api}" ]] || die "Unexpected API $api (requires 26–28)"
[[ $(device shell am get-current-user) == 0 ]] || die 'Expected AVD owner user 0'
device shell pm list instrumentation "$pkg" | grep -Fx "instrumentation:$runner (target=$pkg)" >/dev/null || die 'Expected debug instrumentation and target'
device shell run-as "$pkg" id >/dev/null || die 'Debug target missing or not debuggable'

# Unset permissions can be absent from the runtime grants in dumpsys on O/P.
original=$(device shell dumpsys package "$pkg")
original_action() {
    awk -v perm="$1" '
        $1 == "User" { owner = ($2 == "0:") }
        owner && $1 == "runtime" && $2 == "permissions:" { seen = 1 }
        owner && $1 == perm ":" && $2 ~ /^granted=true,?$/ { granted = 1 }
        END { if (!seen) exit 1; print (granted ? "grant" : "revoke") }
    ' <<< "$original"
}
original_read=$(original_action "$read_perm") || die 'Cannot read original runtime permissions'
original_write=$(original_action "$write_perm") || die 'Cannot read original runtime permissions'
restore() {
    local status=$?
    device shell pm "$original_read" --user 0 "$pkg" "$read_perm" || status=1
    device shell pm "$original_write" --user 0 "$pkg" "$write_perm" || status=1
    exit "$status"
}
trap restore EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

check_case() {
    local state=$1 output
    echo "Checking $state on $serial (API $api)"
    device shell pm "$2" --user 0 "$pkg" "$read_perm"
    device shell pm "$3" --user 0 "$pkg" "$write_perm"
    # am instrument can exit zero even for crashes, skipped tests and failures.
    output=$(device shell am instrument --user 0 -w -r -e class "$suite#$method" \
        -e gkdLegacyStorage "$state" "$runner") || die "$state: adb failed: $output"
    printf '%s\n' "$output"
    grep -Fxq "INSTRUMENTATION_STATUS: class=$suite" <<< "$output" &&
        grep -Fxq "INSTRUMENTATION_STATUS: test=$method" <<< "$output" &&
        grep -Fxq 'INSTRUMENTATION_STATUS_CODE: 0' <<< "$output" &&
        grep -Fxq 'OK (1 test)' <<< "$output" &&
        grep -Fxq 'INSTRUMENTATION_CODE: -1' <<< "$output" || die "$state: required test did not pass"
}

check_case denied     revoke revoke
check_case write-only revoke grant
check_case read-only  grant  revoke
check_case granted    grant  grant
