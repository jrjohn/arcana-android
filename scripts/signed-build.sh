#!/bin/bash
# usage: bash scripts/signed-build.sh <fastlane lane>
# Runs a lane that signs its output. The key comes in files, so it is in no log, command line or
# container configuration: keystore.jks, KEY_ALIAS, KEY_PASSWORD and STORE_PASSWORD in SIGNING_DIR.
set -euo pipefail
lane="${1:?usage: $0 <fastlane lane>}"
dir="${SIGNING_DIR:-/tmp/signing}"
for name in keystore.jks KEY_ALIAS KEY_PASSWORD STORE_PASSWORD; do
    [ -s "$dir/$name" ] || { echo "signing file missing or empty: $dir/$name"; exit 1; }
done
export KEYSTORE_FILE="$dir/keystore.jks"
for name in KEY_ALIAS KEY_PASSWORD STORE_PASSWORD; do
    export "$name=$(cat "$dir/$name")"
done
exec bundle exec fastlane "$lane"
