#!/usr/bin/env bash
# One-time: builds the signing keychain build-install.sh unlocks, from an Apple Development identity exported
# as a .p12 (Keychain Access → My Certificates → the identity → Export). The keychain holds that identity
# alone; its password is random and readable only by this user. The .p12 is deleted once imported.
#   signing-keychain.sh <identity.p12>        P12_PASSWORD=<pw> if the export has one
set -euo pipefail
P12="${1:?usage: signing-keychain.sh <identity.p12>}"
DIR="$HOME/.config/socket-ios-signing"
KC="$DIR/signing.keychain-db"
[ -e "$KC" ] && { echo "$KC exists; delete it (security delete-keychain $KC) to rebuild"; exit 1; }
mkdir -p "$DIR" && chmod 700 "$DIR"
umask 077
openssl rand -hex 32 > "$DIR/password"
PW="$(cat "$DIR/password")"
security create-keychain -p "$PW" "$KC"
security set-keychain-settings -lut 21600 "$KC"
security unlock-keychain -p "$PW" "$KC"
security import "$P12" -k "$KC" -P "${P12_PASSWORD:-}" -T /usr/bin/codesign -T /usr/bin/security
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$PW" "$KC" >/dev/null
# codesign and xcodebuild find identities through the user search list; the login keychain stays in it.
security list-keychains -d user -s "$KC" $(security list-keychains -d user | tr -d '"')
rm -f "$P12"
security find-identity -v -p codesigning "$KC"
