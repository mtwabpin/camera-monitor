#!/usr/bin/env bash
# Our own emulator, camera_monitor on port 5580. Needs mains power and 6 GB of available memory.
#   tools/emulator.sh start | stop
set -euo pipefail
serial=emulator-5580
case "${1:-}" in
  start)
    adb -s $serial get-state >/dev/null 2>&1 && { echo "already running"; exit 0; }
    grep -qs Discharging /sys/class/power_supply/BAT*/status && { echo "on battery: no emulator" >&2; exit 75; }
    mb=$(awk '/MemAvailable/ {print int($2/1024)}' /proc/meminfo)
    [ "$mb" -ge 6144 ] || { echo "only $mb MB available, 6144 needed" >&2; exit 75; }
    log=${XDG_RUNTIME_DIR:-/tmp}/camera-monitor-emulator.log
    setsid nohup "$ANDROID_HOME/emulator/emulator" -avd camera_monitor -port 5580 -no-window -no-boot-anim -no-snapshot -no-metrics \
      -gpu host -memory 2048 -cores 4 >"$log" 2>&1 < /dev/null &
    for _ in $(seq 100); do
      [ "$(adb -s $serial shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && { echo "up"; exit 0; }
      sleep 1
    done
    echo "not up after 100 s, see $log" >&2; tail -5 "$log" >&2; exit 1 ;;
  stop) adb -s $serial emu kill ;;
  *) echo "start or stop" >&2; exit 2 ;;
esac
