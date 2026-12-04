#!/usr/bin/env bash
# Lint of the workflows' cache steps, for the rules a green run cannot show are broken:
#   1. libquiche caches (quiche-apple-, quiche-linux-x64-, quiche-linux-arm64-, quiche-sim-*, quiche-cargo-target-)
#      key on quiche-native-key's `lib-digest`; the Android cache, whose one task builds libquiche AND the shim,
#      keys on `digest`.
#   2. Every step that restores a libquiche cache holding shims (all of the above but the cargo target tree) is
#      followed directly by quiche-cache-scrub-shims.sh naming every directory it restored. Without it a restored
#      entry pairs this run's checkout with another commit's JNI shim.
#   3. Every step using one key family names the same path list: the list is part of the cache version, so a
#      writer whose list differs (native-deps-freshness once added ios-x64) writes entries no reader can restore.
#   4. A workflow a `ci/**` push runs (review.yaml and what it calls) and every composite action saves a cache
#      only from an explicit save step whose `if` excludes ci/** pushes (or limits it to pull requests or main),
#      never from actions/cache's implicit post-job save.
# Usage: quiche-native-caches.test.sh [repo root]   (a fixture tree in the self-tests below)
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${1:-$(cd "$here/../../.." && pwd)}"

lint() { # lint <root>: prints one line per violation, exits 1 if any
  python3 -I - "$1" <<'PY'
import os, re, sys

root = sys.argv[1]
LIB = re.compile(r'^quiche-(apple|linux-x64|linux-arm64|sim-[a-z0-9-]+?|cargo-target)-v\d+-')
SHIMS = re.compile(r'^quiche-(apple|linux-x64|linux-arm64|sim-[a-z0-9-]+?)-v\d+-')
ANDROID = re.compile(r'^quiche-android-')
GUARDS = ("refs/heads/ci/", "github.event_name == 'pull_request'", "github.ref == 'refs/heads/main'")

def steps(lines):
    """(dash indent, start, end) of every `- ` item; a step's block ends at the next line at or left of its dash."""
    items = []
    for i, line in enumerate(lines):
        m = re.match(r'^(\s*)- \S', line)
        if m:
            items.append((len(m.group(1)), i))
    out = []
    for ind, start in items:
        end = len(lines)
        for j in range(start + 1, len(lines)):
            t = lines[j]
            if not t.strip() or t.lstrip().startswith('#'):
                continue
            if len(t) - len(t.lstrip()) <= ind:
                end = j
                break
        out.append((ind, start, end))
    return out

def field(block, name):
    """A step field's value: inline, or the indented block scalar / list under it."""
    for k, line in enumerate(block):
        m = re.match(r'^(\s*)(?:- )?' + re.escape(name) + r':\s*(.*)$', line)
        if not m:
            continue
        ind = len(m.group(1)) + (2 if line.lstrip().startswith('- ') else 0)
        val = m.group(2).strip()
        if val and val not in ('|', '>-', '>', '|-'):
            return val
        more = []
        for t in block[k + 1:]:
            if t.strip() and len(t) - len(t.lstrip()) <= ind:
                break
            if t.strip():
                more.append(t.strip())
        return '\n'.join(more)
    return ''

def files():
    for d in ('.github/workflows', '.github/actions'):
        for base, _, names in os.walk(os.path.join(root, d)):
            for n in sorted(names):
                if n.endswith(('.yaml', '.yml')):
                    yield os.path.join(base, n)

# Workflows a ci/** push runs: review.yaml and what it calls, transitively.
def reachable():
    seen, todo = set(), ['review.yaml']
    while todo:
        name = todo.pop()
        p = os.path.join(root, '.github/workflows', name)
        if name in seen or not os.path.exists(p):
            continue
        seen.add(name)
        todo += re.findall(r'uses:\s*\./\.github/workflows/([\w.-]+)', open(p).read())
    return {os.path.join(root, '.github/workflows', n) for n in seen}

bad = []
paths_by_family = {}
ci_files = reachable()
for path in files():
    rel = os.path.relpath(path, root)
    lines = open(path).read().split('\n')
    all_steps = steps(lines)
    for idx, (ind, start, end) in enumerate(all_steps):
        block = lines[start:end]
        uses = field(block, 'uses')
        if not uses.startswith('actions/cache'):
            continue
        key = field(block, 'key')
        cond = field(block, 'if')
        restores = uses.startswith('actions/cache@') or uses.startswith('actions/cache/restore@')
        saves = uses.startswith('actions/cache@') or uses.startswith('actions/cache/save@')
        where = f'{rel}:{start + 1}'
        if LIB.match(key) and 'outputs.lib-digest' not in key:
            bad.append(f'{where}: {key.split("$")[0]} must key on quiche-native-key\'s lib-digest')
        if ANDROID.match(key) and ('outputs.digest' not in key or 'lib-digest' in key):
            bad.append(f'{where}: {key.split("$")[0]} builds the shim too and must key on the full digest')
        if LIB.match(key):
            fam = LIB.match(key).group(0)
            paths_by_family.setdefault(fam, set()).add((tuple(field(block, 'path').split('\n')), where))
        if restores and SHIMS.match(key):
            # The first following step that is not another cache step (restores may stand in a row).
            nxt = [s for s in all_steps[idx + 1:] if s[0] == ind and not field(lines[s[1]:s[2]], 'uses').startswith('actions/cache')][:1]
            run = ' '.join(lines[nxt[0][1]:nxt[0][2]]) if nxt else ''
            if 'quiche-cache-scrub-shims.sh' not in run:
                bad.append(f'{where}: the step after this restore must run quiche-cache-scrub-shims.sh')
            else:
                for p in field(block, 'path').split('\n'):
                    if p and p not in run.split():
                        bad.append(f'{where}: the scrub step does not name the restored directory {p}')
        in_ci = path in ci_files or '/.github/actions/' in path
        if in_ci and saves:
            if uses.startswith('actions/cache@'):
                bad.append(f'{where}: actions/cache saves at post-job on a ci/** push too; use cache/restore + a guarded cache/save')
            elif not any(g in cond for g in GUARDS):
                bad.append(f'{where}: this save runs on a ci/** push; guard it with !startsWith(github.ref, \'refs/heads/ci/\')')

for fam, uses in sorted(paths_by_family.items()):
    if len({u[0] for u in uses}) > 1:
        bad.append(f'{fam}: steps name different path lists (the cache version differs): ' + ', '.join(sorted(w for _, w in uses)))

for b in bad:
    print(b)
sys.exit(1 if bad else 0)
PY
}

fail=0
report() { # report <description> <0|1>
  if [ "$2" = 0 ]; then echo "ok   $1"; else echo "FAIL $1"; fail=1; fi
}

# The repository itself.
if out=$(lint "$repo"); then
  report "the repository's cache steps follow the rules" 0
else
  printf '%s\n' "$out" >&2
  report "the repository's cache steps follow the rules" 1
fi

# Self-tests: each rule catches the breach it exists for.
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fixture() { # fixture <workflow body>: a tree whose review.yaml is the given body
  rm -rf "$work/t"
  mkdir -p "$work/t/.github/workflows" "$work/t/.github/actions"
  printf '%s\n' "$1" > "$work/t/.github/workflows/review.yaml"
}
catches() { # catches <description> <workflow body> <expected message fragment>
  fixture "$2"
  local out
  if out=$(lint "$work/t"); then report "$1" 1; return; fi
  if grep -qF "$3" <<<"$out"; then report "$1" 0; else printf '%s\n' "$out" >&2; report "$1" 1; fi
}
passes() { # passes <description> <workflow body>
  fixture "$2"
  local out
  if out=$(lint "$work/t"); then report "$1" 0; else printf '%s\n' "$out" >&2; report "$1" 1; fi
}

# shellcheck disable=SC2016  # the fixtures are workflow text: ${{ }} is GitHub's, not the shell's
good='jobs:
  natives:
    steps:
      - name: Restore quiche Linux x64
        id: r
        uses: actions/cache/restore@v6
        with:
          path: socket-quic-quiche/libs/quiche/linux-x64
          key: quiche-linux-x64-v10-${{ steps.qkey.outputs.lib-digest }}

      - name: Scrub
        run: .github/scripts/quiche-cache-scrub-shims.sh socket-quic-quiche/libs/quiche/linux-x64

      - name: Save quiche Linux x64
        if: ${{ steps.r.outputs.cache-hit != '"'"'true'"'"' && !startsWith(github.ref, '"'"'refs/heads/ci/'"'"') }}
        uses: actions/cache/save@v6
        with:
          path: socket-quic-quiche/libs/quiche/linux-x64
          key: quiche-linux-x64-v10-${{ steps.qkey.outputs.lib-digest }}'
passes "a restore, scrub and guarded save pass" "$good"
catches "a libquiche key on the full digest is caught" "${good//lib-digest/digest}" "must key on quiche-native-key's lib-digest"
catches "a restore without the scrub is caught" "${good//quiche-cache-scrub-shims.sh/true}" "must run quiche-cache-scrub-shims.sh"
catches "a scrub that misses a restored directory is caught" "${good//shims.sh socket-quic-quiche\/libs\/quiche\/linux-x64/shims.sh elsewhere}" "does not name the restored directory"
catches "an unguarded save is caught" "${good//&& !startsWith(github.ref, \'refs\/heads\/ci\/\')/}" "guard it with"
catches "a read-write actions/cache is caught" "${good//actions\/cache\/restore@v6/actions/cache@v6}" "use cache/restore + a guarded cache/save"
catches "two path lists for one key family are caught" "$good
      - name: Restore quiche Linux x64 again
        uses: actions/cache/restore@v6
        with:
          path: |
            socket-quic-quiche/libs/quiche/linux-x64
            socket-quic-quiche/libs/quiche/extra
          key: quiche-linux-x64-v10-\${{ steps.qkey.outputs.lib-digest }}
      - name: Scrub
        run: .github/scripts/quiche-cache-scrub-shims.sh socket-quic-quiche/libs/quiche/linux-x64 socket-quic-quiche/libs/quiche/extra" "different path lists"
catches "a restore followed by a non-scrub step after another restore is caught" "${good//      - name: Scrub/      - name: Restore liburing
        uses: actions/cache/restore@v6
        with:
          path: libs/liburing
          key: liburing-v1

      - name: Build
        run: true

      - name: Scrub}" "must run quiche-cache-scrub-shims.sh"
# shellcheck disable=SC2016  # workflow text, as above
catches "the Android key on the lib digest is caught" 'jobs:
  a:
    steps:
      - name: Cache Android
        uses: actions/cache/restore@v6
        with:
          path: x
          key: quiche-android-x86_64-v1-${{ steps.q.outputs.lib-digest }}' "must key on the full digest"

exit "$fail"
