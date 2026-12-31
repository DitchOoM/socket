#!/usr/bin/env bash
# Moves the WebSocket library (a stand-alone repository) into this repository as module :websocket, mechanically.
#   scripts/reorg/move-websocket-home.sh <path to the old websocket checkout> [<this repository's root>]
# Copies the sources and tests (same packages), the README and the JS config directories; does NOT touch the old checkout.
# What it does not do is in the commit that follows it (build file, settings, lists, entropy, ktlint).
set -euo pipefail
old=${1:?usage: move-websocket-home.sh <old websocket checkout> [<root>]}
root=${2:-$(cd "$(dirname "$0")/../.." && pwd)}
[ -d "$old/src/commonMain/kotlin/com/ditchoom/websocket" ] || { echo "not a websocket checkout: $old" >&2; exit 1; }
dest="$root/websocket"
mkdir -p "$dest"
for set in commonMain commonTest commonJvmMain jvmTest jsMain jsTest nativeMain nativeTest nonJvmMain androidMain; do
  [ -d "$old/src/$set" ] || continue
  mkdir -p "$dest/src/$set"
  cp -R "$old/src/$set/." "$dest/src/$set/"
done
for dir in karma.config.d webpack.config.d; do
  [ -d "$old/$dir" ] && { mkdir -p "$dest/$dir"; cp -R "$old/$dir/." "$dest/$dir/"; }
done
cp "$old/README.md" "$dest/README.md"
# The rule that production code opts in to no internal marker of socket (a beta condition of the old repository) stays a build check.
mkdir -p "$dest/gradle"; cp "$old/gradle/no-socket-internals.gradle.kts" "$dest/gradle/no-socket-internals.gradle.kts"
cat > "$dest/gradle.properties" <<'PROPS'
libraryName=Websocket
libraryDescription=RFC 6455 WebSocket as a sans-io carrier machine, with permessage-deflate (RFC 7692)
publishedGroupId=com.ditchoom
artifactName=websocket
siteUrl=https://github.com/DitchOoM/socket
gitUrl=git://github.com/DitchOOM/socket.git
developerId=thebehera
developerOrg=Ditchoom
developerName=Rahul Behera
developerEmail=rbehera+ditchoom@gmail.com
licenseName=The Apache Software License, Version 2.0
licenseUrl=https://www.apache.org/licenses/LICENSE-2.0.txt
allLicenses=["Apache-2.0"]
PROPS
echo "moved $(find "$dest/src" -name '*.kt' | wc -l | tr -d ' ') Kotlin files into $dest"
