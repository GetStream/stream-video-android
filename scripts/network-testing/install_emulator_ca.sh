#!/usr/bin/env bash
#
# Makes a running emulator trust the mitmproxy certificate, so apps accept HTTPS
# that goes through the proxy, and turns off Android's captive-portal check.
#
# Needs a Google APIs system image (adb root does not work on Google Play images)
# and the mitmproxy certificate, which mitmdump creates in ~/.mitmproxy on first run.
# Undone by rebooting the emulator; run it again after every boot.
#
# Usage: ./install_emulator_ca.sh
# With several devices attached, pick one with ANDROID_SERIAL=emulator-5554.

set -euo pipefail

CERT="${MITMPROXY_CERT:-$HOME/.mitmproxy/mitmproxy-ca-cert.pem}"
STORE=/apex/com.android.conscrypt/cacerts
STAGING=/data/local/tmp/cacerts

if [[ ! -f "$CERT" ]]; then
    echo "No certificate at $CERT. Start mitmdump once to create it." >&2
    exit 1
fi

HASH=$(openssl x509 -inform PEM -subject_hash_old -in "$CERT" | head -1)
LOCAL_FILE=$(mktemp -d)/$HASH.0
cp "$CERT" "$LOCAL_FILE"
openssl x509 -inform PEM -text -noout -in "$CERT" >> "$LOCAL_FILE"

adb root >/dev/null
adb wait-for-device
adb push "$LOCAL_FILE" "/data/local/tmp/$HASH.0" >/dev/null

# Apps read certificates from the Conscrypt APEX. Bind-mount a copy that also holds
# the mitmproxy certificate, in this shell's namespace and in zygote's, which every
# app started from now on inherits. Copies from an earlier run are unmounted in every
# namespace first, so the store is read from the APEX again and the script can be re-run.
adb shell "
    set -e
    ZYGOTES=\"\$(pidof zygote64 || true) \$(pidof zygote || true)\"
    UNMOUNT='while grep -q \" $STORE \" /proc/self/mountinfo; do umount $STORE; done'
    sh -c \"\$UNMOUNT\"
    for pid in \$ZYGOTES; do
        nsenter --mount=/proc/\$pid/ns/mnt -- sh -c \"\$UNMOUNT\"
    done
    rm -rf $STAGING
    mkdir -p $STAGING
    cp $STORE/* $STAGING/
    cp /data/local/tmp/$HASH.0 $STAGING/
    chmod 644 $STAGING/*
    mount --bind $STAGING $STORE
    for pid in \$ZYGOTES; do
        nsenter --mount=/proc/\$pid/ns/mnt -- mount --bind $STAGING $STORE
    done
"

# With the check on, Android can't validate the network through the proxy and the
# SDK treats it as offline: JoinCall works but the SFU socket never connects.
adb shell settings put global captive_portal_mode 0
adb shell svc wifi disable
sleep 2
adb shell svc wifi enable

ZYGOTE_PID=$(adb shell pidof zygote64 | tr -d '\r' | cut -d' ' -f1)
adb shell "nsenter --mount=/proc/$ZYGOTE_PID/ns/mnt -- ls $STORE/$HASH.0" >/dev/null
echo "Installed $HASH.0. Force-stop apps that were already running so they pick it up."
