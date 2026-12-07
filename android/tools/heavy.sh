#!/usr/bin/env bash
# Runs a memory-hungry command (Gradle, emulator, big Python job) safely on a 16 GB PC:
#  - one at a time (lock), - in its own memory-capped group, so if it runs out only IT is killed, not VS Code.
# Usage: tools/heavy.sh ./gradlew assembleDebug        Cap: HEAVY_MEM=3500M (default)
set -euo pipefail
exec 9>"${XDG_RUNTIME_DIR:-/tmp}/frizz-heavy.lock"
flock -w 3000 9 || { echo "heavy.sh: another heavy job is still running" >&2; exit 75; }
avail=$(awk '/MemAvailable/{print int($2/1024)}' /proc/meminfo)
if [ "$avail" -lt "${HEAVY_MIN_FREE_MB:-2000}" ]; then echo "heavy.sh: only ${avail} MB RAM free, not starting" >&2; exit 75; fi
export TMPDIR="$HOME/.cache/frizz-scratch/tmp"; mkdir -p "$TMPDIR"
exec systemd-run --user --scope -q -p MemoryMax="${HEAVY_MEM:-3500M}" -p MemorySwapMax=1G nice -n 10 "$@"
