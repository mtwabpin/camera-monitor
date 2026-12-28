#!/usr/bin/env bash
# Fails when an APK asks for anything but the microphone. The second name is a permission that androidx gives the app for itself only.
#   tools/check-permissions.sh FILE.apk
set -euo pipefail
aapt2=$(find "$ANDROID_HOME/build-tools" -mindepth 2 -maxdepth 2 -name aapt2 | sort -V | tail -1)
found=$("$aapt2" dump permissions "$1" | sed -n "s/^uses-permission[^:]*: name='\([^']*\)'.*/\1/p" | sort)
wanted=$(printf '%s\n' android.permission.RECORD_AUDIO dev.mtwabpin.cameramonitor.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION | sort)
if [ "$found" != "$wanted" ]; then echo "The permissions changed:"; diff <(echo "$wanted") <(echo "$found"); exit 1; fi
echo "Only the microphone."
