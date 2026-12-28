#!/usr/bin/env bash
# The key that signs the APKs on GitHub.
#   tools/make-key.sh             makes it once, outside the repository, with a random password
#   tools/make-key.sh --secrets   stores it for the Release workflow, in the environment "release" on GitHub (needs gh, logged in)
# Both files in the folder belong in a private backup: without them, an installed app can never be updated again.
set -euo pipefail
dir=${XDG_CONFIG_HOME:-$HOME/.config}/camera-monitor-key
key=$dir/release.jks; password=$dir/password.txt
repo=mtwabpin/camera-monitor

if [ "${1:-}" = --secrets ]; then
  base64 -w0 "$key" | gh secret set RELEASE_KEYSTORE_BASE64 --env release --repo $repo
  gh secret set RELEASE_STORE_PASSWORD --env release --repo $repo < "$password"
  exit
fi

[ ! -e "$dir" ] || { echo "$dir already exists; nothing changed." >&2; exit 1; }
umask 077
mkdir -p "$dir"
# Without a line break at the end, because it would become a part of the secret.
head -c 24 /dev/urandom | base64 | tr -d '\n' > "$password"
"$JAVA_HOME/bin/keytool" -genkeypair -keystore "$key" -storetype PKCS12 -alias camera-monitor -keyalg RSA -keysize 4096 -validity 10950 \
  -dname "CN=mtwabpin, O=Camera Monitor" -storepass:file "$password"
echo "Made $key"
"$JAVA_HOME/bin/keytool" -list -v -keystore "$key" -storepass:file "$password" | sed -n 's/^[[:space:]]*SHA256: //p' | tr -d : | tr 'A-F' 'a-f'
