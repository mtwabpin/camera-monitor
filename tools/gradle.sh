#!/usr/bin/env bash
# Runs Gradle for this project: one build at a time over all worktrees, and only when tools/memory-free.sh agrees.
#   tools/gradle.sh :ptp:test
set -euo pipefail
cd "$(dirname "$0")/.."
env=.direnv/env.sh
if [ ! -s "$env" ] || [ flake.lock -nt "$env" ]; then mkdir -p .direnv; nix print-dev-env 2>/dev/null > "$env.new"; mv "$env.new" "$env"; fi
set +u; source "$env" >/dev/null 2>&1; set -u
export JAVA_HOME
exec flock -o "${XDG_RUNTIME_DIR:-/tmp}/camera-monitor-gradle.lock" bash -c '
  for i in $(seq 20); do
    state=$(tools/memory-free.sh) && exec ./gradlew --console=plain "$@"
    # Our own daemon is idle now, because we hold the lock.
    [ "$i" = 1 ] && tools/end-idle-daemon.sh
    sleep 2
  done
  echo "Not built: $state" >&2; exit 75' gradle "$@"
