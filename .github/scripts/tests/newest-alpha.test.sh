#!/usr/bin/env bash
# newest-alpha.sh: the highest number wins, whatever the order and the number of digits; look-alikes do not count; none is an error.
set -u
script="$(cd "$(dirname "$0")/.." && pwd)/newest-alpha.sh"
fail=0
is() { # <what> <want> <refs>
  got="$(printf '%s\n' "$3" | bash "$script" 2>/dev/null)"
  if [ "$got" = "$2" ]; then echo "ok: $1"; else echo "FAIL: $1: got '$got', want '$2'"; fail=1; fi
}
is "the highest number, not the last line" integrate/5.0-alpha19 "refs/heads/integrate/5.0-alpha19
refs/heads/integrate/5.0-alpha09
refs/heads/integrate/5.0-alpha18"
is "three digits are more than two" integrate/5.0-alpha100 "refs/heads/integrate/5.0-alpha100
refs/heads/integrate/5.0-alpha99"
is "a leading zero is not octal" integrate/5.0-alpha10 "refs/heads/integrate/5.0-alpha08
refs/heads/integrate/5.0-alpha10
refs/heads/integrate/5.0-alpha09"
is "a name with something after the number is no alpha branch" integrate/5.0-alpha18 "refs/heads/integrate/5.0-alpha18
refs/heads/integrate/5.0-alpha20-probe
refs/heads/ci/integrate/5.0-alpha21
refs/heads/integrate/5x0-alpha22"
if printf 'refs/heads/main\n' | bash "$script" >/dev/null 2>&1; then echo "FAIL: no alpha branch must be an error"; fail=1; else echo "ok: no alpha branch is an error"; fi
exit $fail
