#!/usr/bin/env bash
exec python3 -I "$(dirname "$0")/gate-tasks.py" "$@"
