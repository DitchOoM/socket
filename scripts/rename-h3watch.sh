#!/bin/zsh
# S2: http3's internal H3Watch becomes the shared com.ditchoom.http.HttpWatch. Run from the repo root; safe to rerun.
set -eu
setopt no_nomatch
git rm -q -f http3/src/commonMain/kotlin/com/ditchoom/http/h3/H3Watch.kt 2>/dev/null || true
cat > http3/src/commonMain/kotlin/com/ditchoom/http/h3/H3LinkWatch.kt <<'KT'
@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpWatch
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.TransportConfig

/** The watch [config] asks for: [HttpWatch.Off] when it has no observer, else a newly named `h3#N` connection (the number is taken only when watched). */
internal fun h3Watch(config: TransportConfig): HttpWatch =
    when (val watch = config.watch) {
        Watch.Off -> HttpWatch.Off
        is Watch.On -> HttpWatch.of(watch, LinkNames.next("h3"))
    }
KT
files=$(grep -rlE 'H3Watch|\btell \{' --include='*.kt' http3/src webtransport/src 2>/dev/null | grep -v '/build/' || true)
for f in ${(f)files}; do
  perl -pi -e 's/^import com\.ditchoom\.http\.h3\.H3Watch$/import com.ditchoom.http.HttpWatch/; s/\bH3Watch\.of\(/h3Watch(/g; s/\bH3Watch\b/HttpWatch/g; s/\(link\.watch as HttpWatch\.On\)\.link/(link.watch as HttpWatch.On).at/g' "$f"
  if grep -q '\bHttpWatch\b' "$f" && ! grep -q '^import com.ditchoom.http.HttpWatch$' "$f" && ! grep -q '^package com.ditchoom.http$' "$f"; then
    perl -0pi -e 's/^(package [^\n]*\n\n)/$1import com.ditchoom.http.HttpWatch\n/m' "$f"
  fi
  perl -ni -e 'print unless /^import com\.ditchoom\.http\.h3\.tell$/' "$f"
  if grep -q '\btell {' "$f" && ! grep -q '^import com.ditchoom.http.tell$' "$f"; then
    perl -0pi -e 's/^(package [^\n]*\n\n)/$1import com.ditchoom.http.tell\n/m' "$f"
  fi
done
echo "touched: $(echo "$files" | wc -l | tr -d ' ') files; run ktlintFormat for import order"
