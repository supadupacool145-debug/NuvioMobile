#!/usr/bin/env bash
# Puts a built APK on the Releases page: cast-publish.sh <apk> <commit> <notes file>
set -euo pipefail
APK=$1 COMMIT=$2 NOTES=$3
TOOLS=$(ls -d "$ANDROID_HOME"/build-tools/* | tail -1)
BADGING=$("$TOOLS/aapt2" dump badging "$APK" | head -1)
CODE=$(sed -E "s/.*versionCode='([0-9]+)'.*/\1/" <<< "$BADGING")
APP=$(sed -E "s/^package: name='([^']+)'.*/\1/" <<< "$BADGING")
SIGNER=$("$TOOLS/apksigner" verify --print-certs "$APK" | grep -oE 'SHA-256 digest: [0-9a-f]+' | head -1 | cut -d' ' -f3)
echo "app=$APP version=$CODE signer=$SIGNER"

# An APK that fails any of these could not be installed over the one people already have.
[ "$APP" = com.nuviocast.app ]
[ "$SIGNER" = 2ddf237d8e5c9ebab911b8a67b0804b7f9765c360e1c53dfeb5282087a13bf2f ]

FILE="nuvio-cast-$CODE.apk"
cp "$APK" "$FILE"
sha256sum "$FILE"
gh release create "cast-$CODE" "$FILE" --target "$COMMIT" --title "Nuvio Cast $CODE" --notes-file "$NOTES" --latest
gh release view "cast-$CODE" --json tagName,url,assets --jq '.tagName, .url, (.assets[] | "\(.name) \(.size)")'
