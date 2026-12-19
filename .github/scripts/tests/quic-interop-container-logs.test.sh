#!/usr/bin/env bash
#
# The peer's own log is read from Docker after `docker compose up --abort-on-container-exit` returned, not only from the stream
# the runner kept in output.txt. Run 50488734084 (our-client / nginx / rebind-addr): nginx's "quic no available client ids for
# new path" came about 30 ms before our client exited, was not in output.txt, and the gate saw a failure it knows as another.
#   - container_log.save writes everything a stopped container logged (a stand-in `docker` prints it) to <dir>/container.log;
#   - quic-interop-pins.py apply makes the vendored runner call it for both endpoints, and fails when the runner changes;
#   - the evidence builder counts the peer's line from container.log when output.txt lacks it, counts a line in both once,
#     and still reports none when neither has it.
set -uo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../../.."
pins="$here/../quic-interop-pins.py"
extract="$here/../quic-interop-evidence.py"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pass=0
fail=0
check() { # <name> <condition: 0 = holds>
  if [ "$2" = 0 ]; then pass=$((pass + 1)); else fail=$((fail + 1)); printf 'FAIL %s\n' "$1"; fi
}

LINE='2026/12/19 12:55:50 [info] 23#0: *2 quic no available client ids for new path while handling decrypted packet, client: 193.167.0.71'

# A stand-in docker: `ps -a` lists containers, `logs <id>` prints what that container wrote.
mkdir -p "$tmp/bin" "$tmp/store"
cat >"$tmp/bin/docker" <<'SH'
#!/usr/bin/env bash
case "$1" in
  ps) printf 'aaa111 server\nbbb222 client\nccc333 sim\n' ;;
  logs) cat "$STORE/$2.log" || exit 1 ;;
  *) exit 2 ;;
esac
SH
chmod +x "$tmp/bin/docker"
printf 'booting\n%s\n' "$LINE" >"$tmp/store/aaa111.log"
printf 'client says hi\n' >"$tmp/store/bbb222.log"

mkdir -p "$tmp/dirs/server" "$tmp/dirs/client"
PATH="$tmp/bin:$PATH" STORE="$tmp/store" python3 -I -c '
import sys
sys.path.insert(0, sys.argv[1])
import container_log
print(container_log.save("server", sys.argv[2] + "/server"))
print(container_log.save("client", sys.argv[2] + "/client"))
print(container_log.save("ghost", sys.argv[2] + "/client"))
' "$root/test-harness/quic-interop" "$tmp/dirs" >"$tmp/save.out"
check "save reports success for the server and the client, and names a missing container" "$([ "$(cat "$tmp/save.out")" = "$(printf 'None\nNone\nno container named ghost')" ]; echo $?)"
check "the server's whole log is kept" "$(grep -qF "$LINE" "$tmp/dirs/server/container.log"; echo $?)"
check "the client's log is kept in the client's dir" "$(grep -qF 'client says hi' "$tmp/dirs/client/container.log"; echo $?)"

# apply patches a copy of the vendored runner; the copy imports and calls the module, and the module is beside it.
cp -R "$root/test-harness/quic-interop/runner" "$tmp/runner"
python3 -I "$pins" apply "$root/test-harness/quic-interop/peer-images.json" "$tmp/runner" >/dev/null
check "apply puts container_log.py in the runner" "$([ -f "$tmp/runner/container_log.py" ]; echo $?)"
check "the patched runner imports it" "$(grep -q '^import container_log$' "$tmp/runner/interop.py"; echo $?)"
check "the patched runner saves both endpoints' logs after copying them" \
  "$(python3 -I - "$tmp/runner/interop.py" <<'PY'
import sys
s = open(sys.argv[1]).read()
copy = s.index('self._copy_logs("server", server_log_dir)')
save = s.index('container_log.save(name, log_dir_of.name)')
loop = s.index('for name, log_dir_of in (("client", client_log_dir), ("server", server_log_dir)):')
sys.exit(0 if copy < loop < save and s.count("container_log.save") == 1 else 1)
PY
echo $?)"
check "the vendored runner itself is untouched (its tree id is the pinned one)" \
  "$([ "$(python3 -I "$pins" tree "$root/test-harness/quic-interop/runner")" = "$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1]))["runnerTree"])' "$root/test-harness/quic-interop/peer-images.json")" ]; echo $?)"
cp -R "$root/test-harness/quic-interop/runner" "$tmp/runner2"
sed -i.bak 's/self._copy_logs("server", server_log_dir)/self._copy_logs("srv", server_log_dir)/' "$tmp/runner2/interop.py" && rm "$tmp/runner2/interop.py.bak"
python3 -I "$pins" apply "$root/test-harness/quic-interop/peer-images.json" "$tmp/runner2" >/dev/null 2>&1
check "apply refuses a runner whose interop.py no longer copies the server's logs once (and a changed tree)" "$([ $? != 0 ]; echo $?)"

# The evidence builder: our client, peer nginx.
test_dir() { # <name>
  mkdir -p "$tmp/$1/logs/nginx_ditchoom/rebind-addr/sim" "$tmp/$1/logs/nginx_ditchoom/rebind-addr/server"
}
count() { # <logs root> -> the runner's count of the peer's line, or "none"
  python3 -I "$extract" "$1" our-client nginx "$1/ev.json" &&
    python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1]))["tests"]["rebind-addr"]["runner"].get("peer_no_client_id_for_new_path","none"))' "$1/ev.json"
}
streamed="server  | $LINE"
# 1. the stream lost the line, the container's own log has it.
test_dir lost; printf 'sim     | Packets: 1\nclient exited with code 1\n' >"$tmp/lost/logs/nginx_ditchoom/rebind-addr/output.txt"
printf 'booting\n%s\n' "$LINE" >"$tmp/lost/logs/nginx_ditchoom/rebind-addr/server/container.log"
check "a line missing from output.txt but in the container's log is counted" "$([ "$(count "$tmp/lost/logs")" = 1 ]; echo $?)"
# 2. the line is in both: once.
test_dir both; printf '%s\nclient exited with code 1\n' "$streamed" >"$tmp/both/logs/nginx_ditchoom/rebind-addr/output.txt"
printf '%s\n' "$LINE" >"$tmp/both/logs/nginx_ditchoom/rebind-addr/server/container.log"
check "a line in both is counted once" "$([ "$(count "$tmp/both/logs")" = 1 ]; echo $?)"
# 3. only the stream has it (a runner that kept no container log).
test_dir stream; printf '%s\nclient exited with code 1\n' "$streamed" >"$tmp/stream/logs/nginx_ditchoom/rebind-addr/output.txt"
check "a line only in output.txt is still counted" "$([ "$(count "$tmp/stream/logs")" = 1 ]; echo $?)"
# 4. neither has it: nothing is claimed.
test_dir none; printf 'client exited with code 1\n' >"$tmp/none/logs/nginx_ditchoom/rebind-addr/output.txt"
printf 'booting\n' >"$tmp/none/logs/nginx_ditchoom/rebind-addr/server/container.log"
check "no line anywhere is no count" "$([ "$(count "$tmp/none/logs")" = none ]; echo $?)"

if [ "$fail" != 0 ]; then echo "$fail failed, $pass passed"; exit 1; fi
echo "ok: $pass checks (the peer's whole container log is kept and read; the gate's rule is unchanged)"
