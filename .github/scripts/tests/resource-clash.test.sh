#!/usr/bin/env bash
#
# scripts/ResourceClashCheck.java: its selftest builds jars and aars that share a notice path, a native library or an asset (each named,
# while service files, manifests, proguard.txt and a jar next to an aar are not), and a repository with two artifacts of one path
# is read through its .module files: red on the clash, green once each artifact has a path of its own.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
check="$root/scripts/ResourceClashCheck.java"

out="$(java "$check" --selftest 2>&1)" || { echo "FAIL: selftest"; echo "$out"; exit 1; }
grep -q "selftest ok" <<<"$out" || { echo "FAIL: selftest did not say ok"; echo "$out"; exit 1; }

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
for id in alpha beta; do
  d="$work/com/x/$id/1.0"
  mkdir -p "$d/src/META-INF/third-party"
  echo notice > "$d/src/META-INF/third-party/ietf-rfc.md"
  (cd "$d/src" && jar cf "../$id-1.0.jar" META-INF)
  (cd "$d/src" && jar cf "../$id-1.0-sources.jar" META-INF)
  cat > "$d/$id-1.0.module" <<JSON
{"formatVersion":"1.1","variants":[
 {"name":"jvmRuntimeElements","attributes":{"org.gradle.usage":"java-runtime","org.jetbrains.kotlin.platform.type":"jvm"},"files":[{"name":"$id-1.0.jar","url":"$id-1.0.jar"}]},
 {"name":"jvmSourcesElements","attributes":{"org.gradle.usage":"java-runtime","org.jetbrains.kotlin.platform.type":"jvm"},"files":[{"name":"$id-1.0-sources.jar","url":"$id-1.0-sources.jar"}]},
 {"name":"nativeApiElements","attributes":{"org.gradle.usage":"kotlin-api","org.jetbrains.kotlin.platform.type":"native"},"files":[{"name":"$id.klib","url":"$id.klib"}]}
]}
JSON
done
if java "$check" --repo "$work" >/dev/null 2>&1; then echo "FAIL: stayed green with one notice path in two artifacts"; exit 1; fi
red="$(java "$check" --repo "$work" 2>&1)"
grep -q "jars share META-INF/third-party/ietf-rfc.md: alpha/alpha-1.0.jar, beta/beta-1.0.jar" <<<"$red" \
  || { echo "FAIL: the clash was not named"; echo "$red"; exit 1; }
for id in alpha beta; do
  d="$work/com/x/$id/1.0"
  mkdir -p "$d/src/META-INF/third-party/$id"
  mv "$d/src/META-INF/third-party/ietf-rfc.md" "$d/src/META-INF/third-party/$id/"
  rm "$d/$id-1.0.jar"; (cd "$d/src" && jar cf "../$id-1.0.jar" META-INF)
done
java "$check" --repo "$work" >/dev/null 2>&1 || { echo "FAIL: red with a path of each artifact's own"; java "$check" --repo "$work"; exit 1; }
echo "PASS resource-clash"
