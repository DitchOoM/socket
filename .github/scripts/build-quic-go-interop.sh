#!/usr/bin/env bash
# Build quic-go's interop server and client for a native lane (quic-interop-native.yaml): <out-dir>.
#
# They are written for the runner's container: /certs, /www and /downloads at the root and port 443. A native
# lane cannot make those paths (macOS has a read-only root), so a copy is patched to read CERTS, WWW,
# DOWNLOADS, LOGS and PORT from the environment, as our endpoint does. Each edit is checked, so a reshaped upstream
# source fails here rather than building a binary that ignores the environment.
#
# With --commit it prints the quic-go commit it builds, which names the cache entry of the result. With --repin it moves that commit to
# quic-go's newest; quic-interop-peer-pins.yaml does so every week, on a pull request.
set -euo pipefail
commit=500c021cc0ba52bbf160df3d4ed27fe00d3c6587
[ "$1" != --commit ] || { echo "$commit"; exit 0; }
if [ "$1" = --repin ]; then
  newest=$(git ls-remote "${QUIC_GO_REPO:-https://github.com/quic-go/quic-go}" HEAD | cut -f1)
  [[ "$newest" =~ ^[0-9a-f]{40}$ ]] || { echo "::error::could not read quic-go's newest commit"; exit 1; }
  sed "s/^commit=[0-9a-f]*\$/commit=$newest/" "$0" > "$0.new"
  cat "$0.new" > "$0"; rm "$0.new"
  exit 0
fi
out=$1
src=$(mktemp -d)
cd "$src"
git init --quiet
git fetch --quiet --depth 1 https://github.com/quic-go/quic-go "$commit"
git checkout --quiet FETCH_HEAD
git log -1 --format='quic-go %H %cs'
perl -pi -e 's#"/certs/cert.pem"#os.Getenv("CERTS")+"/cert.pem"#; s#"/certs/priv.key"#os.Getenv("CERTS")+"/priv.key"#; s#http\.Dir\("/www"\)#http.Dir(os.Getenv("WWW"))#g; s#":443"#":"+os.Getenv("PORT")#g' interop/server/main.go
perl -pi -e 's#os\.Create\("/downloads" \+#os.Create(os.Getenv("DOWNLOADS") +#' interop/client/main.go
perl -pi -e 's#os\.Create\("/logs/log\.txt"\)#os.Create(os.Getenv("LOGS") + "/log.txt")#' interop/server/main.go interop/client/main.go
for want in 'os.Getenv("CERTS")+"/cert.pem"' 'http.Dir(os.Getenv("WWW"))' '":"+os.Getenv("PORT")'; do
  grep -qF "$want" interop/server/main.go || { echo "::error::quic-go's interop server changed shape: '$want' was not patched in"; exit 1; }
done
grep -qF 'os.Create(os.Getenv("DOWNLOADS") +' interop/client/main.go || { echo "::error::quic-go's interop client changed shape: the downloads path was not patched"; exit 1; }
if grep -n -E '"/(certs|www|downloads|logs)' interop/server/main.go interop/client/main.go; then
  echo "::error::quic-go's interop endpoints still name a container path (listed above)"
  exit 1
fi
mkdir -p "$out"
exe=""
case "$(go env GOOS)" in windows) exe=.exe ;; esac
go build -o "$out/qgo-server$exe" ./interop/server
go build -o "$out/qgo-client$exe" ./interop/client
ls -la "$out"
