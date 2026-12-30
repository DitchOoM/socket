#!/usr/bin/env bash
# timing-loop.py against a gradlew that behaves as told: a red iteration is counted and never run again, a pass that ran nothing is no
# pass, a failure that names no test is still one, a hang is ended, the evidence of an iteration is its own, and conditions take turns.
set -u
script="$(cd "$(dirname "$0")/.." && pwd)/timing-loop.py"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fail=0
# This machine may run other builds: a stand-in jcmd lists a worker that is not ours, so no real one is ever asked or ended here.
unset GITHUB_ACTIONS
export BUSY_PROCESSES=1
sleep 600 & foreign=$!
trap 'kill "$foreign" 2>/dev/null; rm -rf "$tmp"' EXIT
mkdir "$tmp/bin"
printf '#!/usr/bin/env bash\necho "$*" >> "%s/jcmd-calls"\n[ "$1" = -l ] && echo "%s worker.org.gradle.process.internal.worker.GradleWorkerMain"\nexit 0\n' "$tmp" "$foreign" > "$tmp/bin/jcmd"
chmod +x "$tmp/bin/jcmd"; export PATH="$tmp/bin:$PATH"
check() { if [ "$2" = 0 ]; then echo "ok: $1"; else echo "FAIL: $1"; tail -20 "$tmp/log" | sed 's/^/    /'; fail=1; fi; }
cd "$tmp" || exit 1
git init -q . && git -c user.name=t -c user.email=t@example.invalid commit -q --allow-empty -m x
# Behaviour per call from the file `plan`: one word a line.
cat > gradlew <<'G'
#!/usr/bin/env bash
echo "$*" >> calls
n=$(wc -l < calls | tr -d ' ')
what=$(sed -n "${n}p" plan)
xml() { mkdir -p io/build/test-results/jvmTest; echo "<testsuite><testcase classname='a.B' name='$1'>$2</testcase><testcase classname='a.B' name='fine'/></testsuite>" > io/build/test-results/jvmTest/TEST-a.B.xml; }
case "$what" in
  red) xml "loses[jvm]" "<failure message='m'/>"; mkdir -p io/build/core-flight; echo "$n" > io/build/core-flight/bundle; exit 1 ;;
  empty) exit 0 ;;
  broken) echo "no compile"; exit 1 ;;
  hang) sleep 31337 ;;
  *) xml "loses[jvm]" "" ;;
esac
G
chmod +x gradlew
go() { # <minutes> <plan words...>; every call is followed by greens
  rm -rf calls out; minutes=$1; shift; printf '%s\n' "$@" > plan
  python3 -I "$script" --leg "L" --minutes "$minutes" --out out --quiet-minutes 0.05 "${extra[@]}" -- gradle :io:jvmTest -- -Px=1 > log 2>&1
}
says() { python3 -I -c "import json,sys; r=json.load(open('out/result.json')); i=r['iterations']; sys.exit(0 if ($1) else 1)"; }

extra=()
go 0.03 green; check "a green loop passes" $?
grep -q -- '^:io:jvmTest --rerun -Px=1 --continue --no-daemon' calls; check "the task is really run again, and gets its arguments" $?
extra=(--conditions plain,busy)
go 0.05 red green green; [ $? -eq 1 ]; check "one red iteration makes the leg red" $?
says "i[0]['failed']==['a.B.loses[jvm]'] and i[0]['tests']==2 and len(i)>1 and not i[1]['failed']"; check "it names the test and goes on" $?
says "[x['condition'] for x in i[:2]]==['plain','busy']"; check "the conditions take turns" $?
[ "$(cat out/evidence/iter-1-plain/io/build/core-flight/bundle)" = 1 ] && [ ! -e out/evidence/iter-2-busy ] && [ ! -e io/build/core-flight ]; check "the evidence is the red iteration's, and only its" $?
extra=()
go 0 empty; [ $? -eq 1 ] && says "i[0]['failed']==['(no test ran)']"; check "a pass that ran no test is red" $?
go 0 broken; [ $? -eq 1 ] && says "i[0]['failed']==['(no test named) exit 1']"; check "a failure that names no test is red" $?
go 0.05 red empty; [ $? -eq 1 ] && says "i[1]['failed']==['(no test ran)']"; check "an iteration never reads the results of the one before" $?
start=$(date +%s); go 0 hang; [ $? -eq 1 ] && says "'hung' in i[0]['failed'][0]" && [ $(($(date +%s) - start)) -lt 60 ]; check "a hang is ended and is red" $?
pids="$(ps -Ao pid,args | grep -cE "^ *[0-9]+ sleep 31337\$")"; [ "$pids" = 0 ]; check "nothing of it is left running" $?
kill -0 "$foreign" 2>/dev/null && ! grep -q "^$foreign" "$tmp/jcmd-calls" 2>/dev/null; check "another build's worker is neither asked nor ended" $?

# Kotlin/Native binaries, run through a stand-in for linux-native-crash.sh.
printf '#!/usr/bin/env bash\nshift 3\nexec "$@"\n' > crash.sh; chmod +x crash.sh; mkdir -p tcp/build udp/build
printf '#!/usr/bin/env bash\necho "[ RUN      ] a.B.x"; echo "[  FAILED  ] a.B.x (3 ms)"; echo "[  FAILED  ] 1 tests, listed below:"; exit 1\n' > tcp/build/test.kexe
printf '#!/usr/bin/env bash\necho "[ RUN      ] a.C.y"; echo "[       OK ] a.C.y (1 ms)"\n' > udp/build/test.kexe
chmod +x tcp/build/test.kexe udp/build/test.kexe
NATIVE_CRASH="$tmp/crash.sh" NATIVE_CRASH_DIR="$tmp" python3 -I "$script" --leg K --minutes 0 --out out2 -- kexe 60 tcp/build/test.kexe udp/build/test.kexe > log 2>&1
[ $? -eq 1 ] && python3 -I -c "import json; i=json.load(open('out2/result.json'))['iterations'][0]; assert i['failed']==['tcp: a.B.x'] and i['tests']==2, i"; check "a native binary's red test is named with its module" $?
python3 -I "$script" --leg K --minutes 0 --out out3 --conditions fast -- gradle :a:b > log 2>&1; [ $? -eq 2 ]; check "an unknown condition is refused" $?
exit $fail
