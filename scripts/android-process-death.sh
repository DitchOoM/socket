# shellcheck shell=bash
# Sourced by scripts/android-emulator-tests.sh.

# Prints one line per process the saved logcat shows dying: its kind, a tab, then its name, how it died, and
# the last test it started. A native crash (libc `Fatal signal`, debuggerd's `Abort message`) is named with
# its signal, thread and abort message; a death with no native crash recorded says so. The name is
# debuggerd's or ActivityManager's, else the one libc prints after the pid.
#
# Kinds:
#   expected       a process of this project that ends itself on purpose, found by its exact name (see below), and
#                  died with no native crash. The same process crashing with a signal stays `ours`.
#   ours           a process of this project (`com.ditchoom.*`).
#   other          any other process.
# Argument: the logcat file (threadtime format).
named_process_deaths() {
  awk '
    function note(pid) { if (!(pid in seen)) { seen[pid] = 1; order[++n] = pid } }
    $6 == "TestRunner:" && $7 == "started:" { last[$3] = $8 }
    / F libc +: Fatal signal / {
      sig[$3] = $0; sub(/.*Fatal signal [0-9]+ \(/, "", sig[$3]); sub(/\).*/, "", sig[$3])
      thr[$3] = $0; sub(/.* in tid [0-9]+ \(/, "", thr[$3])
      if (thr[$3] ~ /\), pid [0-9]+ \(/) {
        comm[$3] = thr[$3]; sub(/.*\), pid [0-9]+ \(/, "", comm[$3]); sub(/\)$/, "", comm[$3])
        sub(/\), pid [0-9]+ \(.*/, "", thr[$3])
      } else {
        sub(/\)$/, "", thr[$3])
      }
      note($3)
    }
    / F DEBUG +: pid: [0-9]+, tid: / {
      cur = $0; sub(/.*DEBUG +: pid: /, "", cur); sub(/,.*/, "", cur)
      pkg[cur] = $0; sub(/.*>>> /, "", pkg[cur]); sub(/ <<<.*/, "", pkg[cur])
    }
    / F DEBUG +: Abort message: / && cur != "" {
      msg[cur] = $0; sub(/.*Abort message: /, "", msg[cur]); gsub(/^.|.$/, "", msg[cur])
    }
    / ActivityManager: Process .* \(pid [0-9]+\) has died/ {
      p = $0; sub(/.*\(pid /, "", p); sub(/\).*/, "", p)
      name = $0; sub(/.*ActivityManager: Process /, "", name); sub(/ \(pid.*/, "", name)
      if (!(p in pkg)) pkg[p] = name
      note(p)
    }
    END {
      # Processes a test ends on purpose, by exact name: :file'"'"'s StrictCaseService kills its own process (Process.killProcess) once it has
      # answered, so that each StrictMode case runs in a process of its own.
      selfending["com.ditchoom.file.test:strictcase"] = 1
      for (i = 1; i <= n; i++) {
        p = order[i]
        who = (p in pkg) ? pkg[p] : ((p in comm) ? comm[p] : "process")
        if (p in sig) {
          how = "crashed with " sig[p] " on thread " thr[p] " (pid " p ")"
          if (p in msg) how = how "; abort message: " msg[p]
        } else {
          how = "died with no native crash recorded (pid " p ")"
        }
        if (!(p in sig) && (who in selfending)) kind = "expected"
        else if (who ~ /^com\.ditchoom\./) kind = "ours"
        else kind = "other"
        print kind "\t" who " " how "; last test started: " ((p in last) ? last[p] : "none")
      }
    }
  ' "$1" 2>/dev/null
}

# Reports each death in the logcat $1 as a workflow annotation for the API level $2: an error for a process
# of ours or any other, a notice for one that ends itself on purpose. Returns 1 when a process of ours
# died, which fails the run whatever its tests reported. Needs gh_escape.
report_process_deaths() {
  local logcat="$1" api="$2" kind death ours_died=0
  while IFS=$'\t' read -r kind death; do
    case "$kind" in
      expected)
        echo "::notice title=Process ended on purpose (API ${api})::$(gh_escape "${death}")"
        ;;
      ours)
        ours_died=1
        echo "::error title=Our process died (API ${api})::$(gh_escape "${death}
Logcat: ${logcat} (artifact android-test-reports-${api})")"
        ;;
      *)
        echo "::error title=Process died (API ${api})::$(gh_escape "${death}
Logcat: ${logcat} (artifact android-test-reports-${api})")"
        ;;
    esac
  done < <(named_process_deaths "$logcat")
  [ "$ours_died" = 0 ]
}
