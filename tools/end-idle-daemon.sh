#!/usr/bin/env bash
# Ends this project's idle Gradle daemon to free its memory. Only call it while holding the build lock (tools/gradle.sh does).
# Ours is known by its JDK, compared as plain text. Never "gradlew --stop": that also stops the daemons of other projects.
#   tools/end-idle-daemon.sh [--list]
set -euo pipefail
for pid in $(pgrep -u "$(id -u)" -f org.gradle.launcher.daemon.bootstrap.GradleDaemon || true); do
  exe=$(tr '\0' '\n' < "/proc/$pid/cmdline" 2>/dev/null | head -1 || true)
  [ "$exe" = "$JAVA_HOME/bin/java" ] || continue
  if [ "${1:-}" = --list ]; then echo "$pid $exe"; else kill "$pid"; fi
done
