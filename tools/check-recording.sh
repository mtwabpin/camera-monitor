#!/usr/bin/env bash
# Checks a recording of the simulated camera: tracks, lengths, and the picture number that the test picture carries as 16 black and white
# blocks at its bottom edge (white block at x 32, number from x 64, 32 px each, black block after it).
#   tools/check-recording.sh FILE.mp4 [PICTURES_PER_SECOND]
set -euo pipefail
f=$1; rate=${2:-15}
ffprobe -v error -show_entries stream=codec_type,codec_name,width,height,sample_rate,channels,start_time,duration,nb_frames:format=duration \
  -of compact=p=0 "$f"
errors=$(ffmpeg -v error -i "$f" -fps_mode passthrough -enc_time_base:v demux -f null - 2>&1 | wc -l); echo "decoding errors: $errors"
paste -d' ' \
  <(ffprobe -v error -select_streams v -show_entries frame=pts_time -of csv=p=0 "$f" | tr -d ',') \
  <(ffmpeg -v error -i "$f" -fps_mode passthrough -enc_time_base:v demux -vf "crop=576:12:32:ih-18,scale=18:1:flags=area,format=gray" -f rawvideo - | od -An -v -tu1 -w18) |
awk -v rate="$rate" '
  { frames++
    if ($2 < 128 || $19 > 127) { unread++; next }
    n = 0; for (i = 3; i <= 18; i++) n = n * 2 + ($i > 127)
    if (seen) { d = n - last; if (d == 0) same++; else if (d < 0) back++; else if (d > 1) { gaps++; missing += d - 1 }
                t = ($1 - lastT) * 1000; if (t > longest) longest = t; if (t <= 0) badtime++
                off = ($1 - firstT) - (n - first) / rate; if (off < 0) off = -off; if (off > worst) worst = off }
    else { first = n; firstT = $1; seen = 1 }
    last = n; lastT = $1 }
  END { printf "pictures in the file: %d, numbers %d to %d, unreadable %d\n", frames, first, last, unread
        printf "repeated %d, backwards %d, missing %d in %d gaps, bad time stamps %d\n", same, back, missing, gaps, badtime
        printf "longest pause %.0f ms, worst difference to an even %s/s: %.0f ms\n", longest, rate, worst * 1000 }'
