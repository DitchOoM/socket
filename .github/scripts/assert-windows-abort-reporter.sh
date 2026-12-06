#!/usr/bin/env bash
# Fails unless quiche_jni.dll carries the SIGABRT reporter exactly where it should: in the DLL CI's Windows
# test lanes load (`present`, built with -DQJ_ABORT_REPORTER) and never in the one that ships (`absent`).
# The reporter's banner (socket-quic-quiche/src/jni/quiche_jni.c, qj_report_abort) is a string literal the
# linker keeps in .rdata after --strip-all, so its bytes are in the file exactly when the code is.
#
# Usage: assert-windows-abort-reporter.sh present|absent <quiche_jni.dll>
set -euo pipefail

marker='quiche_jni: abort() via'
expect="${1:-}"
dll="${2:-}"
case "$expect" in
  present | absent) ;;
  *) echo "usage: $0 present|absent <quiche_jni.dll>" >&2; exit 2 ;;
esac
[ -s "$dll" ] || { echo "::error::$dll is missing or empty, so whether it carries the abort reporter is unknown"; exit 1; }

found=absent
if grep -qaF -- "$marker" "$dll"; then found=present; fi
if [ "$found" != "$expect" ]; then
  case "$expect" in
    absent) echo "::error::$dll carries the CI-only abort reporter ('$marker'); a published DLL is built without -DQJ_ABORT_REPORTER" ;;
    present) echo "::error::$dll lacks the abort reporter ('$marker'); CI's Windows test DLL is built with -DQJ_ABORT_REPORTER" ;;
  esac
  exit 1
fi
echo "ok: abort reporter $expect in $dll"
