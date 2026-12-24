#!/usr/bin/env bash
#
# Run a command in a network namespace of its own, with its own loopback up: no other process of the runner can send to it, so a test
# that counts datagrams or their order sees only what it sent itself.
#
#   netns-run.sh <command> [args...]            refused namespaces = exit 75, the command is NOT run
#   netns-run.sh --optional <command> [args...] refused namespaces = a warning, the command runs in the runner's namespace
#
# Rootless: `unshare -r -n` maps the caller to root inside a user namespace that owns the network namespace, so no sudo and nothing
# outside it changes. Ubuntu 24.04's AppArmor refuses that until .github/actions/allow-user-namespaces has run. The namespace has NO
# route out: whatever the command needs from the network (Gradle's dependencies) must be on disk already (`--offline`).
# Inside, the caller is root, and Java takes its home from the user database: /root. The Gradle wrapper then looked for its
# distribution and cache in /root/.gradle and failed. So the caller's home goes in explicitly: HOME, GRADLE_USER_HOME (the caller's own
# when set, else $HOME/.gradle) and -Duser.home in GRADLE_OPTS. tests/netns-run.test.sh pins the three.
# The command's own exit status is the script's. tests/netns-run.test.sh holds the three outcomes.
set -u

optional=0
if [ "${1:-}" = "--optional" ]; then
  optional=1
  shift
fi
if [ "$#" -eq 0 ]; then
  echo "usage: netns-run.sh [--optional] <command> [args...]" >&2
  exit 64
fi

if ! probe="$(unshare -r -n true 2>&1)"; then
  if [ "$optional" -eq 1 ]; then
    echo "::warning::NETNS-NOT-USED: this host refuses unprivileged network namespaces (${probe:0:200}); the command runs on the host's network"
    exec "$@"
  fi
  echo "::error::NETNS-REFUSED: this host refuses unprivileged network namespaces (${probe:0:200}); the command was not run" >&2
  exit 75
fi

export NETNS_CALLER_HOME="${HOME:?netns-run.sh: HOME is not set}"
export NETNS_CALLER_GRADLE_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"

# `ip link set lo up` and the caller's home are the only changes made inside; if it fails the command would run with no loopback at all, so it does not run.
exec unshare -r -n sh -c 'ip link set lo up || { echo "::error::NETNS-NO-LOOPBACK: ip link set lo up failed" >&2; exit 76; }; export HOME="$NETNS_CALLER_HOME" GRADLE_USER_HOME="$NETNS_CALLER_GRADLE_HOME" GRADLE_OPTS="${GRADLE_OPTS:+$GRADLE_OPTS }-Duser.home=$NETNS_CALLER_HOME"; exec "$@"' netns-run "$@"
