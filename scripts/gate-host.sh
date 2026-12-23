#!/usr/bin/env bash
# Chooses the machine for one gate (scripts/gate-snapshot.sh --host auto, which is the default).
#
#   scripts/gate-host.sh <gradle args...>
#
# stdout, one line:   choice=<local|HOST|alien-A|alien-B> why=<reason>
# stderr: one line per machine, with its CPU use, its free slots and why it was or was not eligible.
# exit 0 = chose, 3 = every eligible machine is full right now (retry), 2 = no machine can run these tasks.
#
# Machines (GATE_HOSTS, default "local:8 laptop:4 alien"): `local` is this Mac with N slots (GATE_SNAPSHOT_SLOTS
# overrides 8), `<ssh host>:N` another Mac with N slots, and `alien` the Linux box with its two gate lanes:
#   lane A  flock ~/prepush/lock   CPUs 0-3,12-15   Docker, fixed ports, the harness (plain jobs may use it when free)
#   lane B  flock ~/prepush/lock2  CPUs 16-23
#   lane C  flock ~/prepush/lock3  CPUs 4-11        only while ~/prepush/bench.lock is free (benchmarks own those CPUs)
# A plain job takes the first FREE lane of B, C, A; a harness job only A.
# A machine is probed by ssh (BatchMode, 5 s connect timeout; unreachable = skipped): its CPU use over one second
# (top on macOS, /proc/stat on Linux; never the load average, which macOS inflates with waiting threads) and its free
# slots (the slot lock files of gate-snapshot.sh, tried without keeping them).
#
# A machine named in its own ~/.config/gate-shared-machine is SHARED and has at most 3 slots, whatever GATE_HOSTS says (as in
# gate-snapshot.sh). A machine that runs a CI job (a GitHub runner's Runner.Worker process, which lives as long as its job) counts as
# busy until the job ends: the job is another project's, socket has no runner of its own.
#
# What cannot run where:
#   * only Linux-safe JVM tasks (jvm*Test and the allocation/timing/measure JVM tasks) may go to alien; every other
#     task (Apple, Android, JS, Kotlin/Native, ktlint, ABI, anything not named here) needs a Mac;
#   * linuxX64/linuxArm64 test, compile and link tasks run ONLY on alien (they cannot run on a Mac);
#   * Docker, the harness, h2spec and interop (fixed ports) run only on alien lane A;
#   * Lincheck runs on this Mac only;
#   * allocation, timing, measure and soak tasks run only where CPU use is under GATE_BUSY_LIMIT (70) percent.
# Among eligible machines with a free slot the least busy by CPU use wins; a tie goes to the earlier in GATE_HOSTS.
set -uo pipefail

die() { echo "gate-host: $*" >&2; echo "choice= why=$*"; exit 2; }
busy_limit="${GATE_BUSY_LIMIT:-70}"
hosts="${GATE_HOSTS:-local:${GATE_SNAPSHOT_SLOTS:-8} laptop:${GATE_SNAPSHOT_REMOTE_SLOTS:-4} alien}"
alien_name="${GATE_ALIEN_HOST:-alien}"
remote_root="${GATE_SNAPSHOT_REMOTE_ROOT:-/private/tmp/claude-501/gate-snapshots}"
if [ "$(uname -s)" = Darwin ]; then default_root=/private/tmp/claude-501/gate-snapshots; else default_root="${XDG_RUNTIME_DIR:-/tmp}/gate-snapshots"; fi
local_root="${GATE_SNAPSHOT_ROOT:-$default_root}"

# ---- what do the tasks need
tasks=()
# Tasks are the arguments that name a task: an option is not one, the value of an option that takes one is not one (a test
# filter such as --tests '*QuicInterop*' is not a task named interop), and neither is anything with a glob or a slash.
skip_next=0
for a in "$@"; do
  if [ "$skip_next" -eq 1 ]; then skip_next=0; continue; fi
  case "$a" in
    --tests|--init-script|-I|--project-dir|-p|--exclude-task|-x|--max-workers|--include-build|--build-file|-b|--settings-file|-c|--gradle-user-home|-g|--project-cache-dir|--console|--warning-mode|--priority) skip_next=1 ;;
    -*) ;;
    *[\*/?]*) ;;
    *) tasks+=("$a") ;;
  esac
done
[ "${#tasks[@]}" -gt 0 ] || die "no tasks"
linux_ok='^(jvm[A-Za-z0-9]*Test|coreAllocationTest|timingSensitiveTest|handshakeSweepTest|releaseMeasureTest|retainedMemoryTest|mainThreadSafetyTest|pendingTest|compileTestKotlinJvm|jvmJar|netnsJvmProbeClasspath|help)$'
harness_re='[Hh]arness|[Dd]ocker|h2spec|[Ii]nterop'
# Only the tasks that RUN Linux native tests need Linux; a Mac cross-compiles and links linuxX64/linuxArm64 (compileKotlinLinuxX64, link*).
linux_native_re='^linux(X64|Arm64)[A-Za-z0-9]*(Tests?|TestBinaries)$'
linux_neutral_re='^(compile|link)[A-Za-z]*Linux(X64|Arm64)$'
all_linux=1 lincheck=0 harness=0 timing=0 linux_native=0 any_mac=0 linux_names="" mac_names="" neutral_names=""
for t in "${tasks[@]}"; do
  name="${t##*:}"
  if [[ "$name" =~ $linux_native_re ]]; then linux_native=1; linux_names="$linux_names $t"
  elif [[ "$name" =~ $linux_neutral_re ]]; then neutral_names="$neutral_names $t"
  elif [[ "$name" =~ $linux_ok ]]; then :
  else all_linux=0; any_mac=1; mac_names="$mac_names $t"; fi
  [[ "$name" =~ [Ll]incheck ]] && lincheck=1
  [[ "$name" =~ $harness_re ]] && harness=1
  [[ "$name" =~ Allocation|timingSensitive|[Mm]easure|[Ss]oak|retainedMemory ]] && timing=1
done
# A Linux compile or link rides with whatever else is there: with Linux native tests it goes to alien, alone or with Mac tasks to a Mac.
if [ "$linux_native" -eq 0 ] && [ -n "$neutral_names" ]; then all_linux=0; any_mac=1; mac_names="$mac_names$neutral_names"; fi
[ "$linux_native" -eq 1 ] && [ "$any_mac" -eq 1 ] && die "split the list: [${linux_names# }] run Linux native tests, only on alien; [${mac_names# }] need a Mac"
[ "$linux_native" -eq 1 ] && [ "$lincheck" -eq 1 ] && die "Linux native tasks run only on alien and Lincheck only on this Mac: split them"
[ "$harness" -eq 1 ] && [ "$lincheck" -eq 1 ] && die "tasks need alien lane A (harness) and this Mac (Lincheck) at once: split them"
if [ "$harness" -eq 1 ]; then
  for t in "${tasks[@]}"; do
    name="${t##*:}"
    [[ "$name" =~ $linux_ok ]] || [[ "$name" =~ $harness_re ]] || [[ "$name" =~ $linux_native_re ]] || die "'$name' needs a Mac but the harness tasks run only on alien lane A: split them"
  done
fi

# ---- probes, one background job per machine
probe_text() { # <root> <slots> <alien 1|0>: prints "cpu=<busy %> free=<n> [laneA=free|busy laneB=free|busy]"
  cat <<PROBE
root='$1'; slots=$2; ci=0
named="\$HOME/.config/gate-shared-machine"
if [ \$slots -gt 3 ] && [ -s "\$named" ] && [ "\$(scutil --get ComputerName 2>/dev/null || hostname)" = "\$(cat "\$named")" ]; then slots=3; fi
# The program itself, not a command line that mentions it.
[ -z "\$(ps -axo command= 2>/dev/null | awk '\$1 ~ /\\/Runner\\.Worker\$/')" ] || ci=1
if [ "\${GATE_HOST_OS:-\$(uname -s)}" = Darwin ]; then
  idle=\$(top -l 2 -n 0 -s 1 2>/dev/null | grep 'CPU usage' | tail -1 | sed -E 's/.* ([0-9.]+)% idle.*/\1/')
else
  read -r _ u1 n1 s1 i1 w1 q1 sq1 st1 _ </proc/stat; sleep 1; read -r _ u2 n2 s2 i2 w2 q2 sq2 st2 _ </proc/stat
  tot=\$(( (u2+n2+s2+i2+w2+q2+sq2+st2) - (u1+n1+s1+i1+w1+q1+sq1+st1) )); di=\$(( (i2+w2) - (i1+w1) ))
  idle=\$(awk -v t=\$tot -v d=\$di 'BEGIN { if (t > 0) printf "%.1f", 100 * d / t; else print 100 }')
fi
case "\$idle" in ''|*[!0-9.]*) echo "cpu=? free=0"; exit 0 ;; esac
cpu=\$(awk -v i="\$idle" 'BEGIN { printf "%d", 100 - i + 0.5 }')
free=0; i=0
while [ \$i -lt \$slots ]; do
  f="\$root/.locks/slot-\$i.lock"
  if [ ! -e "\$f" ] || python3 -c 'import fcntl,sys; f=open(sys.argv[1],"a"); fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)' "\$f" 2>/dev/null; then free=\$((free+1)); fi
  i=\$((i+1))
done
out="cpu=\$cpu free=\$free slots=\$slots ci=\$ci"
if [ $3 -eq 1 ]; then
  a=busy; b=busy; c=busy
  flock -n "\$HOME/prepush/lock" true 2>/dev/null && a=free
  flock -n "\$HOME/prepush/lock2" true 2>/dev/null && b=free
  flock -n "\$HOME/prepush/lock3" flock -n "\$HOME/prepush/bench.lock" true 2>/dev/null && c=free
  out="\$out laneA=\$a laneB=\$b laneC=\$c"
fi
echo "\$out"
PROBE
}

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
n=0
for h in $hosts; do
  name="${h%%:*}"; slots="${h#*:}"; [ "$slots" = "$h" ] && slots=4
  is_alien=0; [ "$name" = "$alien_name" ] && is_alien=1
  echo "$name $slots $is_alien" >"$tmp/$n.meta"
  if [ "$name" = local ]; then
    ( bash -c "$(probe_text "$local_root" "$slots" 0)" >"$tmp/$n.out" 2>/dev/null ) &
  else
    ( ssh -o BatchMode=yes -o ConnectTimeout=5 "$name" "$(probe_text "$remote_root" "$slots" "$is_alien")" >"$tmp/$n.out" 2>/dev/null </dev/null || echo unreachable >"$tmp/$n.out" ) &
  fi
  n=$((n + 1))
done
wait

# ---- decide
best="" best_cpu=1000 best_why="" any_eligible=0
i=0
while [ "$i" -lt "$n" ]; do
  read -r name slots is_alien <"$tmp/$i.meta"
  res="$(cat "$tmp/$i.out" 2>/dev/null)"
  verdict="" lane="" cpu="" free=""
  if [ -z "$res" ] || [ "$res" = unreachable ]; then verdict="skipped: unreachable"
  else
    cpu="$(sed -n 's/.*cpu=\([0-9?]*\).*/\1/p' <<<"$res")"; free="$(sed -n 's/.*free=\([0-9]*\).*/\1/p' <<<"$res")"
    capped="$(sed -n 's/.* slots=\([0-9]*\).*/\1/p' <<<"$res")"; slots="${capped:-$slots}"
    ci_job=0; case " $res " in *' ci=1 '*) ci_job=1 ;; esac
    if [ -z "$cpu" ] || [ "$cpu" = "?" ]; then cpu=""; verdict="skipped: could not read CPU use"
    elif [ "$is_alien" -eq 1 ]; then
      if [ "$all_linux" -eq 0 ] && [ "$harness" -eq 0 ]; then verdict="not eligible: has tasks that need a Mac"
      elif [ "$lincheck" -eq 1 ]; then verdict="not eligible: Lincheck runs on this Mac"
      else
        st=busy; lane=""
        lane_state() { sed -n "s/.*lane$1=\\([a-z]*\\).*/\\1/p" <<<"$res"; }
        if [ "$harness" -eq 1 ]; then lane=A; st="$(lane_state A)"
        else
          for l in B C A; do if [ "$(lane_state $l)" = free ]; then lane=$l; st=free; break; fi; done
          [ -n "$lane" ] || lane=B
        fi
        any_eligible=1
        if [ "$ci_job" -eq 1 ]; then verdict="eligible but busy: a CI job of another project runs there"
        elif [ "$timing" -eq 1 ] && [ "$cpu" -ge "$busy_limit" ]; then verdict="eligible but busy: CPU $cpu% is over $busy_limit% for a timing/allocation task"
        elif [ "$st" != free ]; then if [ "$harness" -eq 1 ]; then verdict="eligible but lane A is held"; else verdict="eligible but every lane (B, C, A) is held"; fi
        else verdict="free: lane $lane"; fi
      fi
    else
      if [ "$linux_native" -eq 1 ]; then verdict="not eligible: Linux native tasks run only on alien"
      elif [ "$harness" -eq 1 ]; then verdict="not eligible: Docker/fixed-port tasks run only on alien lane A"
      elif [ "$lincheck" -eq 1 ] && [ "$name" != local ]; then verdict="not eligible: Lincheck runs on this Mac"
      else
        any_eligible=1
        if [ "$ci_job" -eq 1 ]; then verdict="eligible but busy: a CI job of another project runs there"
        elif [ "$timing" -eq 1 ] && [ "$cpu" -ge "$busy_limit" ]; then verdict="eligible but busy: CPU $cpu% is over $busy_limit% for a timing/allocation task"
        elif [ "$free" -le 0 ]; then verdict="eligible but all $slots slots busy"
        else verdict="free: $free of $slots slots"; fi
      fi
    fi
  fi
  echo "gate-host: $name: ${cpu:+CPU $cpu%, }$verdict" >&2
  case "$verdict" in
    free:*)
      if [ "$cpu" -lt "$best_cpu" ]; then
        best_cpu="$cpu"
        if [ "$is_alien" -eq 1 ]; then best="alien-$lane"; else best="$name"; fi
        best_why="least busy of the free machines (CPU $cpu%, $verdict)"
      fi ;;
  esac
  i=$((i + 1))
done
if [ -n "$best" ]; then echo "choice=$best why=$best_why"; exit 0; fi
if [ "$any_eligible" -eq 1 ]; then echo "choice= why=every eligible machine is full right now"; exit 3; fi
echo "choice= why=no reachable machine can run these tasks"; exit 2
