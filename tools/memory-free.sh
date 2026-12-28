#!/usr/bin/env bash
# Says whether a build or an emulator may start: CLAUDE.md wants 6 GB available; this asks for 7, and for no memory pressure.
# MemAvailable alone is too low here: the ZFS cache counts as used memory, although it shrinks when somebody needs the memory. Added is what the
# cache can give back, but never more than what lies above its lower limit.
set -euo pipefail
arc=/proc/spl/kstat/zfs/arcstats; [ -r $arc ] || arc=/dev/null
awk '
  /^MemAvailable/ { free = $2 * 1024 }
  $1 ~ /^(mru|mfu)_evictable_data$/ { cache += $3 }
  $1 == "size" { size = $3 }  $1 == "c_min" { floor = $3 }
  $1 == "some" { split($2, p, "="); pressure = p[2] }
  END {
    above = size - floor; if (above < 0) above = 0; if (cache > above) cache = above
    gb = (free + cache) / 1e9
    printf "%.1f GB available (%.1f of it ZFS cache), memory pressure %.2f\n", gb, cache / 1e9, pressure
    exit !(gb >= 7 && pressure < 1)
  }' /proc/meminfo $arc /proc/pressure/memory
