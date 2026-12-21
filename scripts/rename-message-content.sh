#!/bin/zsh
# S4: RequestContent + ResponseContent -> one MessageContent (http-core). Run from the repo root; safe to rerun.
# 1) drops the ResponseContent interface from http-core ServerLane.kt (MessageContent, from RequestContent, replaces both)
# 2) renames the words RequestContent / ResponseContent in every *.kt and in docs/docs (not release notes, the alpha09 migration, or the frozen ABI snapshots)
# 3) apiDump is rerun by hand afterwards (it rewrites */api/**).
set -eu
setopt no_nomatch
python3 - <<'PY'
import re,io
p='http-core/src/commonMain/kotlin/com/ditchoom/http/ServerLane.kt'
import os
if not os.path.exists(p): raise SystemExit(0)
s=open(p).read()
m=re.search(r'\n/\*\*\n \* The response content, pulled.*?\n\}\n', s, re.S)
if m and 'fun interface ResponseContent' in m.group(0):
    s=s[:m.start()]+s[m.end():]
    open(p,'w').write(s)
PY
[ -f http-core/src/commonMain/kotlin/com/ditchoom/http/ServerLane.kt ] && git mv http-core/src/commonMain/kotlin/com/ditchoom/http/ServerLane.kt http-core/src/commonMain/kotlin/com/ditchoom/http/RequestEvents.kt  # ktlint: the file holds RequestEvents alone now
files=$(grep -rlwE 'RequestContent|ResponseContent' --include='*.kt' --include='*.md' . | grep -v '/build/\|docs/reorg\|release-notes\|migration/alpha09\|/\.git/' || true)
for f in ${(f)files}; do
  perl -pi -e 's/\b(?:RequestContent|ResponseContent)\b/MessageContent/g' "$f"
done
# a class that implemented both interfaces now names MessageContent twice ("A supertype appears twice")
for f in ${(f)files}; do
  perl -0pi -e 's/\bMessageContent,\s*\n?\s*MessageContent\b/MessageContent/g' "$f"
done
echo "renamed in: $(echo "$files" | wc -l | tr -d ' ') files"
