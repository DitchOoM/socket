#!/usr/bin/env bash
# scripts/android-lane-inputs.sh: a download that never answers is cut and tried again; what a cut try left behind is not in the way.
set -uo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
command -v timeout >/dev/null || { echo "skipped: no timeout(1) here"; exit 0; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin" "$tmp/out"; failed=0
check() { if [ "$2" = "$3" ]; then echo "ok: $1"; else echo "FAIL: $1: expected '$3', got '$2'"; failed=1; fi; }

# gh: the tries named in $HANGS leave a part behind and never answer, the others write the artifact.
cat > "$tmp/bin/gh" <<'GH'
#!/usr/bin/env bash
n=$(($(cat "$STATE" 2>/dev/null || echo 0) + 1)); echo "$n" > "$STATE"
while [ $# -gt 0 ]; do [ "$1" = --dir ] && dir="$2"; shift; done
if [ -e "$dir/lib.so" ]; then echo "file exists" >&2; exit 1; fi
case " $HANGS " in *" $n "*) echo part > "$dir/lib.so"; exec sleep 600 ;; esac
echo whole > "$dir/lib.so"
GH
chmod +x "$tmp/bin/gh"
run() { # <hanging tries> -> exit code
  rm -rf "$tmp/out" "$tmp/state"; mkdir -p "$tmp/out"
  (
    cd "$tmp/out" || exit 9
    export PATH="$tmp/bin:$PATH" STATE="$tmp/state" HANGS="$1" LANE_INPUTS_TRY_S=1 LANE_INPUTS_PAUSE_S=0 GITHUB_RUN_ID=1 GITHUB_REPOSITORY=o/r
    source "$here/scripts/android-lane-inputs.sh"
    lane_inputs_download inputs libs
  ) > "$tmp/log" 2>&1
  echo $?
}
check "an answer at once" "$(run '')" 0
check "one try was enough" "$(cat "$tmp/state")" 1
check "a try that hangs is cut, the next one counts" "$(run '1')" 0
check "the artifact is the whole one" "$(cat "$tmp/out/libs/lib.so")" whole
check "three that hang are a failure, not a wait" "$(run '1 2 3')" 1
check "and nothing of them is left" "$([ -e "$tmp/out/libs/lib.so" ] && echo left || echo none)" none
exit $failed
