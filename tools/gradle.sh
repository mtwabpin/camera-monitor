#!/usr/bin/env bash
# Runs Gradle for this project: one build at a time over all worktrees, and only with 6 GB of memory available.
#   tools/gradle.sh :ptp:test
set -euo pipefail
cd "$(dirname "$0")/.."
env=.direnv/env.sh
if [ ! -s "$env" ] || [ flake.lock -nt "$env" ]; then mkdir -p .direnv; nix print-dev-env 2>/dev/null > "$env.new"; mv "$env.new" "$env"; fi
set +u; source "$env" >/dev/null 2>&1; set -u
export JAVA_HOME
exec flock -o "${XDG_RUNTIME_DIR:-/tmp}/camera-monitor-gradle.lock" bash -c '
  for i in $(seq 30); do
    mb=$(awk "/MemAvailable/ {print int(\$2/1024)}" /proc/meminfo)
    [ "$mb" -ge 6144 ] && exec ./gradlew --console=plain "$@"
    # Our own daemon is idle now, because we hold the lock. It is known by our JDK; never use "gradlew --stop", which also stops the
    # daemons of other projects.
    [ "$i" = 1 ] && pkill -u "$(id -u)" -f "^$JAVA_HOME/bin/java .*org.gradle.launcher.daemon.bootstrap.GradleDaemon" || true
    sleep 2
  done
  echo "Not built: only $mb MB of memory are available, 6144 are needed." >&2; exit 75' gradle "$@"
