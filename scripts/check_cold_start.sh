#!/usr/bin/env bash
# The debug build writes a dispatch log only after promotion, authentication and readiness.
set -euo pipefail

serial=${ANDROID_SERIAL:-}
[[ $# == 0 && $serial =~ ^emulator-[0-9]+$ ]] || {
    echo 'Set ANDROID_SERIAL to an explicit emulator serial. No arguments accepted.' >&2
    exit 1
}

device() {
    MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' "${ADB:-adb}" -s "$serial" "$@" | tr -d '\r'
}

[[ $(device get-serialno) == "$serial" ]] || { echo 'Wrong device' >&2; exit 1; }
[[ $(device shell getprop ro.kernel.qemu) == 1 ]] || { echo 'Expected an Android emulator' >&2; exit 1; }
api=$(device shell getprop ro.build.version.sdk)

device shell -T sh -s "$api" <<'DEVICE'
set -eu
api=$1
pkg=li.songe.gkdx.debug
am force-stop "$pkg"
if pidof "$pkg"; then
    echo 'Expected a stopped application before cold launch' >&2
    exit 1
fi
marker="gkd_cold_dispatch_$$"
token=$(run-as "$pkg" cat no_backup/expose_token.txt)
test -n "$token"
am start-foreground-service -n "$pkg/li.gkd.app.service.ExposeService" --ei expose 99 --es token "$token" --es data "$marker"
unset token
attempt=0
while [ "$attempt" -lt 30 ]; do
    pid=$(pidof "$pkg" || true)
    if [ -n "$pid" ] && logcat -d --pid="$pid" -s ExposeService:D | grep -Fq "[2]: $marker"; then
        sleep 6
        test "$(pidof "$pkg")" = "$pid"
        echo "Cold dispatch passed on API $api"
        exit 0
    fi
    attempt=$((attempt + 1))
    sleep 1
done
echo 'Cold service command did not reach dispatch' >&2
exit 1
DEVICE
