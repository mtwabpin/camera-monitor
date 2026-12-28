# Camera Monitor (working title): plan

An Android app that turns the phone into a monitor and remote for a Sony camera on a USB cable. The owner has an **a6600** and asked for a
first usable version as soon as possible. The idea comes from the app Monitor+; this is an independent app with its own name, design and code.

## What is proven (28 Dec 2026, on the owner's camera, from a Linux laptop)
See `docs/a6600/MEASUREMENTS.md`. In short: PC Remote mode, USB id 054c:0d10, PTP over bulk transfers, live pictures are JPEGs from
GetObject 0xffffc002. 30 pictures/s at 1024x680 in photo mode, 15 to 20 at 1024x576 in movie mode. The camera sets the pace.
**Not proven:** anything on a phone, and any command that changes something on the camera.

## Drops
**Drop 1, the MVP. Everything else waits for it.**
1. Connect over USB host. Offer the app when the camera is plugged in, ask for USB access, start the session. Survive unplugging, the camera
   going to sleep and the app going to the background.
2. When something is wrong, say what to do in plain words: camera in charging, storage or MTP mode (054c:0994, 054c:0d0f and others), no USB host
   on this phone, access refused, no answer.
3. Live picture, full screen, right proportions for 3:2 and 16:9, screen stays on. Always show the newest picture and drop old ones: low
   delay is more important than showing every picture. Show pictures per second and size, and allow hiding them.
4. Record the live picture to an MP4 (H.264, AAC from the phone's microphone) that appears in the gallery. Use real arrival times, because the rate
   is 15 to 30 and not even. Works without microphone permission too, then without sound. A file must stay playable when the cable is pulled out
   or the app is closed while recording. A setting shifts the sound by some milliseconds.
5. A simulated camera, so that the app can be tried in the emulator and by the owner without a cable: a "Try without a camera" button.

**Drop 2, control:** aperture, shutter speed, ISO, exposure compensation, take a photo, half press to focus, start and stop recording on the
camera, recording sign and battery. Show what the camera reports as read-only as not changeable. Monitor+ says that this camera only takes
steps up and down for exposure. Each command that writes is tried on the owner's camera, with the owner, before it counts as done.

**Drop 3, picture tools** as shaders on the phone: focus peaking, zebra, false colour, histogram, grid and frame lines, LUTs from .cube files,
and a choice to record with or without the LUT.

**Later, only when the owner asks:** HDMI capture cards (sharper and smoother), waveform and vectorscope, touch focus and tracking, other Sony
cameras, Wi-Fi, a store release, the final name.

## Building blocks
- `ptp`: plain Kotlin without Android. Containers, session, Sony commands, property parsing, live picture parsing. Talks to a small transport interface.
  Tested on the computer with the files in `docs/a6600`.
- `simulator`: a transport that answers like the a6600: the start commands, properties, "too early" (0x200f), drawn test pictures (moving
  pattern with a running clock, no photos) at 15, 20 and 30 per second in both sizes, and faults: unplugged, silent, half an answer, broken JPEG.
- `app`: USB transport, picture path, recorder, screens. Kotlin and Compose. OpenGL ES or another path of the lead's choice for the picture, picked so
  that drop 3 can add shaders and the recorder can use the same output.

Choices for the lead, unless the owner says otherwise: Android 10 or newer (minSdk 29), package `dev.mtwabpin.cameramonitor`, no network
permission at all, no analytics, no accounts.

## Done means, for drop 1
- Unit tests of `ptp` against the saved data and the simulator's faults.
- On an emulator with the simulated camera: picture, rotation, recording, a played-back file with checked length, picture count and sound, unplug
  while recording, background and return. Say clearly that this is simulated.
- One installable debug APK at `out/camera-monitor-drop-1.apk`, and a half-page `docs/TRY.md` for the owner: cable, camera settings, what to look for.
- Then the owner tries it on the phone with the camera. Only that proves USB on the phone.
