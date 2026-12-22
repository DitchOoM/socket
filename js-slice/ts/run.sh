#!/bin/sh
# Builds nothing: copies the Gradle output (:js-slice:jsProductionExecutableCompileSync) next to the TS program, type-checks it
# under strict, and runs it on Node. Node only; no browser.
set -e
here=$(cd "$(dirname "$0")" && pwd)
out="$here/../build/compileSync/js/main/productionExecutable"
rm -rf "$here/generated" && mkdir -p "$here/generated"
cp "$out"/kotlin/* "$here/generated/"
cp "$out"/typescript-definitions/*.d.ts "$here/generated/"
cd "$here"
[ -d node_modules ] || npm install --no-audit --no-fund
npx tsc -p tsconfig.json
rm -rf out/generated && cp -R generated out/generated
node out/main.js
