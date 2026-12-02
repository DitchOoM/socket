#!/usr/bin/env bash
# Tests for .github/scripts/release-entropy-guard.py and release-entropy-lookup.py: each guard passes a
# clean publication, fails the thing it exists to catch wherever it is packed, and fails closed when it
# could not look. The natives are built here from a few lines of C, so the symbols are real ones.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/../../.." && pwd)"
guard="$repo/.github/scripts/release-entropy-guard.py"
lookup="$repo/.github/scripts/release-entropy-lookup.py"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

fail=0
report() { # report <description> <0|1>
  if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi
}
passes() { # passes <description> <command...>
  local what="$1"; shift
  if "$@" >"$work/out" 2>&1; then report "$what" 0; else report "$what" 1; cat "$work/out"; fi
}
fails_with() { # fails_with <description> <text the output must contain> <command...>
  local what="$1" text="$2"; shift 2
  if "$@" >"$work/out" 2>&1; then
    report "$what (passed, must fail)" 1
  elif grep -q -F -e "$text" "$work/out"; then
    report "$what" 0
  else
    report "$what (failed without saying '$text')" 1; cat "$work/out"
  fi
}

case "$(uname -s)" in
  Darwin) ext=dylib; shared=(cc -dynamiclib) ;;
  *) ext=so; shared=(cc -shared -fPIC) ;;
esac

clean_c='const char *quiche_version(void) { return "0"; }'
seam_c="$clean_c"'
static _Thread_local unsigned long long SOCKET_RANDOM_STATE;
void quiche_set_thread_random_state(unsigned long long s) { SOCKET_RANDOM_STATE = s; }
void quiche_clear_thread_random_state(void) { SOCKET_RANDOM_STATE = 0; }'
marker_c="$clean_c"'
unsigned int socket_quiche_sim_build(void) { return 1; }'
unrelated_c='int unrelated(void) { return 0; }'

build() { # build <c source text> <output>
  mkdir -p "$(dirname "$2")"
  printf '%s\n' "$1" > "$work/src.c"
  "${shared[@]}" -o "$2" "$work/src.c"
}

# A publication tree shaped like the staged Maven repository: a JVM jar with natives, an AAR whose
# classes.jar and jni/ are archives inside an archive, a klib with an embedded static archive, a POM.
publication() { # publication <dir> <c source of every native>
  local dir="$1" source="$2" stage="$work/stage"
  rm -rf "$dir" "$stage"
  mkdir -p "$dir/com/ditchoom/socket-quic-quiche-jvm/1.0.0" "$dir/com/ditchoom/socket-quic-quiche-android/1.0.0" \
    "$dir/com/ditchoom/socket-quic-quiche-macosarm64/1.0.0"
  build "$source" "$stage/jar/META-INF/native/host/libquiche.$ext"
  mkdir -p "$stage/jar/com/ditchoom/socket/quic"
  printf 'class' > "$stage/jar/com/ditchoom/socket/quic/QuicheApi.class"
  (cd "$stage/jar" && zip -q -r "$dir/com/ditchoom/socket-quic-quiche-jvm/1.0.0/socket-quic-quiche-jvm-1.0.0.jar" .)
  build "$source" "$stage/aar/jni/arm64-v8a/libquiche.so"
  mkdir -p "$stage/classes/com/ditchoom/socket/quic"
  printf 'class' > "$stage/classes/com/ditchoom/socket/quic/JniQuicheApi.class"
  (cd "$stage/classes" && zip -q -r "$stage/aar/classes.jar" .)
  (cd "$stage/aar" && zip -q -r "$dir/com/ditchoom/socket-quic-quiche-android/1.0.0/socket-quic-quiche-android-1.0.0.aar" .)
  mkdir -p "$stage/klib/default/targets/macos_arm64/included"
  printf '%s\n' "$source" > "$work/src.c"
  cc -c -o "$stage/libquiche.o" "$work/src.c"
  ar rcs "$stage/klib/default/targets/macos_arm64/included/libquiche.a" "$stage/libquiche.o"
  (cd "$stage/klib" && zip -q -r "$dir/com/ditchoom/socket-quic-quiche-macosarm64/1.0.0/socket-quic-quiche-macosarm64-1.0.0.klib" .)
  printf '<project><artifactId>socket-quic-quiche-jvm</artifactId><dependencies><dependency><artifactId>socket-quic</artifactId></dependency></dependencies></project>\n' \
    > "$dir/com/ditchoom/socket-quic-quiche-jvm/1.0.0/socket-quic-quiche-jvm-1.0.0.pom"
}
jar_of() { echo "$1/com/ditchoom/socket-quic-quiche-jvm/1.0.0/socket-quic-quiche-jvm-1.0.0.jar"; }
add_to_jar() { # add_to_jar <publication dir> <member path> <content>
  local stage="$work/add"
  rm -rf "$stage"; mkdir -p "$stage/$(dirname "$2")"
  printf '%s' "$3" > "$stage/$2"
  (cd "$stage" && zip -q -r "$(jar_of "$1")" .)
}

pub="$work/pub"

publication "$pub" "$clean_c"
passes "a clean publication passes" python3 "$guard" "$pub"

# G1: the pin, wherever the native is packed.
publication "$pub" "$seam_c"
fails_with "G1 a native with the pin in a jar fails" "socket-quic-quiche-jvm-1.0.0.jar!META-INF/native/host/libquiche.$ext: contains 'quiche_set_thread_random_state'" python3 "$guard" "$pub"
fails_with "G1 a native with the pin in an AAR's jni/ fails" "socket-quic-quiche-android-1.0.0.aar!jni/arm64-v8a/libquiche.so: contains 'quiche_set_thread_random_state'" python3 "$guard" "$pub"
fails_with "G1 a static archive with the pin embedded in a klib fails" "included/libquiche.a: contains 'quiche_clear_thread_random_state'" python3 "$guard" "$pub"
fails_with "G1 the pin's state is named" "contains 'SOCKET_RANDOM_STATE'" python3 "$guard" "$pub"
publication "$pub" "$marker_c"
fails_with "G1 a native with the simulation marker fails" "contains 'socket_quiche_sim_build'" python3 "$guard" "$pub"
build "$seam_c" "$work/natives/macos-arm64/lib/libquiche.$ext"
fails_with "G1 a built native with the pin fails" "contains 'quiche_set_thread_random_state'" python3 "$guard" --natives-only "$work/natives"
build "$clean_c" "$work/natives/macos-arm64/lib/libquiche.$ext"
passes "G1 a clean built native passes" python3 "$guard" --natives-only "$work/natives"

# G3: the seeding API's classes.
publication "$pub" "$clean_c"
add_to_jar "$pub" "com/ditchoom/socket/quic/QuicheRandomPin.class" "class"
fails_with "G3 a class file of the seeding API fails" "contains 'QuicheRandomPin'" python3 "$guard" "$pub"
publication "$pub" "$clean_c"
add_to_jar "$pub" "com/ditchoom/socket/quic/DriverClock.class" 'Lcom/ditchoom/socket/quic/QuicheEntropy$Seeded;'
fails_with "G3 a reference to the seeding API in another class fails" "contains 'QuicheEntropy\$Seeded'" python3 "$guard" "$pub"

# G4: the simulation module, by file name and by dependency.
publication "$pub" "$clean_c"
add_to_jar "$pub" "META-INF/native/host/libquiche_sim.$ext" "x"
fails_with "G4 a file of the simulation natives fails" "its name contains 'quiche_sim'" python3 "$guard" "$pub"
publication "$pub" "$clean_c"
printf '<project><dependencies><dependency><artifactId>socket-quic-sim</artifactId></dependency></dependencies></project>\n' \
  > "$pub/com/ditchoom/socket-quic-quiche-jvm/1.0.0/socket-quic-quiche-jvm-1.0.0.pom"
fails_with "G4 a POM that depends on the simulation module fails" "names 'socket-quic-sim'" python3 "$guard" "$pub"
publication "$pub" "$clean_c"
printf '{"variants":[{"dependencies":[{"group":"com.ditchoom","module":"socket-quic-sim"}]}]}\n' \
  > "$pub/com/ditchoom/socket-quic-quiche-jvm/1.0.0/socket-quic-quiche-jvm-1.0.0.module"
fails_with "G4 Gradle module metadata that depends on the simulation module fails" "names 'socket-quic-sim'" python3 "$guard" "$pub"

# Closed: what could not be read is a failure.
publication "$pub" "$clean_c"
printf 'PK\003\004 not a zip' > "$pub/com/ditchoom/socket-quic-quiche-jvm/1.0.0/broken.jar"
fails_with "an archive that does not unpack fails" "is an archive that does not unpack" python3 "$guard" "$pub"
fails_with "a path that does not exist fails" "does not exist" python3 "$guard" "$work/nowhere"
mkdir -p "$work/empty"
fails_with "an empty directory fails" "refusing to pass an empty scan" python3 "$guard" "$work/empty"
mkdir -p "$work/no-archive"; build "$clean_c" "$work/no-archive/libquiche.$ext"
fails_with "a publication scan that found no archive fails" "refusing to pass a scan of no publication" python3 "$guard" "$work/no-archive"
mkdir -p "$work/no-native/a"; printf 'x' > "$work/no-native/a/f.txt"; (cd "$work/no-native/a" && zip -q -r ../only.jar .)
fails_with "a scan that read no quiche native fails" "refusing to pass a scan that read no quiche native" python3 "$guard" "$work/no-native"
fails_with "no path is a usage error" "usage:" python3 "$guard"

# G2: the loader's own answer.
build "$clean_c" "$work/lookup/libquiche.$ext"
passes "G2 a library with no pin passes" python3 "$lookup" "$work/lookup/libquiche.$ext"
build "$seam_c" "$work/lookup/libquiche.$ext"
fails_with "G2 a library whose pin resolves fails" "a lookup of quiche_set_thread_random_state succeeds" python3 "$lookup" "$work/lookup/libquiche.$ext"
build "$marker_c" "$work/lookup/libquiche.$ext"
fails_with "G2 a simulation library fails" "a lookup of socket_quiche_sim_build succeeds" python3 "$lookup" "$work/lookup/libquiche.$ext"
build "$unrelated_c" "$work/lookup/libquiche.$ext"
fails_with "G2 a library a lookup cannot find quiche in fails" "this lookup proves nothing" python3 "$lookup" "$work/lookup/libquiche.$ext"
printf 'not a library' > "$work/lookup/libquiche.$ext"
fails_with "G2 a file that does not load fails" "does not load" python3 "$lookup" "$work/lookup/libquiche.$ext"
fails_with "G2 a missing library fails" "does not exist" python3 "$lookup" "$work/lookup/missing.$ext"
fails_with "G2 no library is a usage error" "usage:" python3 "$lookup"

exit "$fail"
