#!/usr/bin/env bash
# Runs Gradle for this project.
#   tools/gradle.sh :ptp:test
set -euo pipefail
cd "$(dirname "$0")/.."
env=.direnv/env.sh
if [ ! -s "$env" ] || [ flake.lock -nt "$env" ]; then mkdir -p .direnv; nix print-dev-env 2>/dev/null > "$env.new"; mv "$env.new" "$env"; fi
set +u; source "$env" >/dev/null 2>&1; set -u
export JAVA_HOME
exec ./gradlew --console=plain "$@"
