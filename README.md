# Camera Monitor (working title)
An Android app that shows and records the live picture of a Sony camera (tested model: a6600) over a USB cable. Independent project; not
connected with Sony. Plan: [docs/PLAN.md](docs/PLAN.md). Trying it: [docs/TRY.md](docs/TRY.md). Measurements: [docs/a6600](docs/a6600/MEASUREMENTS.md).

**Install:** download the APK from [Releases](https://github.com/mtwabpin/camera-monitor/releases/latest) (Android 10 or newer, USB host mode).
Versions 0.1 and 0.1.1 must be uninstalled first, because they were signed with another key; photos and videos in the gallery stay.

- `ptp`: the camera's protocol in plain Kotlin. `simulator`: a camera that answers like the a6600. `app`: the Android app.
- Build: `tools/gradle.sh :app:assembleDebug` (Nix with flakes for JDK 21, Android SDK at `$ANDROID_HOME`). Tests: `tools/gradle.sh test`.
  GitHub builds and publishes: [docs/RELEASING.md](docs/RELEASING.md).
- The app asks for USB and the microphone. It has no network permission.

The protocol was learned by reading [libgphoto2](https://github.com/gphoto/libgphoto2) (LGPL) and
[AlphaWire](https://github.com/watsonmw/alphawire) (MIT); the code here is our own. Thanks to both projects.
The app uses AndroidX, Jetpack Compose, Media3 and Kotlin coroutines (Apache 2.0).

**Licence:** Copyright (C) 2026 mtwabpin. Camera Monitor is free software under the [GPL v3](LICENSE).

## State of drop 1 (28 Dec 2026)
**With the real camera:** the owner reports that the live picture works on a phone (Android 17) with the a6600. With the first version the camera
hung after a photo, because the app didn't fetch it. Version 0.1.1 fetches it, and the owner reports that this problem is solved. There is no log and
there are no numbers from the phone yet. RAW, bursts, long exposures, photos while recording and photos while the app is in the background **aren't
confirmed with the real camera**. What the app still assumes about the camera is in [MEASUREMENTS.md](docs/a6600/MEASUREMENTS.md).

Everything in this table ran with the **simulated** camera, in an emulator with Android 16; the unit tests ran on a computer:

| Tested with the simulated camera | Result |
|---|---|
| Unit tests | 180 pass (ptp 98, simulator 78, app 4) |
| Instrumented tests of picture and recorder | 8 pass |
| Live picture, both shapes, portrait and landscape | 15/s and 30/s, about 6 ms from the cable to the screen |
| Recording at 15/s, three times | no picture missing, sound as long as the picture |
| Recording at 30/s | 9 of 147 pictures missing in one of 4.9 s; the emulator encodes on the processor |
| Cable out while recording | file complete, picture back after plugging in |
| App killed while recording | file plays; 17 of 91 pictures missing within 1.6 s, probably because the computer was busy, not proven |
| Home screen while recording | recording ends and is saved, picture back on return |
| Rotation and change of the camera mode while recording | one file, the new shape with black bars |
| No microphone permission | recorded without sound |
| Silent camera, half an answer, damaged pictures | plain message, recovers by itself |
| One JPEG, RAW+JPEG (25 MB), three photos at once | all in the gallery, camera free, live picture stands still while a file arrives |
| Photo that already waits when the app connects | fetched at once |
| RAW+JPEG while recording | picture pauses for 1.3 s (the simulated cable carries 20 MB/s), sound without a gap |
| App left during a photo, or right after the shutter; left and opened again at once | photo still arrives; the new connection waits for it |
| Cable out in the middle of a photo | the part is kept as "_incomplete", the whole photo is fetched after plugging in |
| Phone's storage full | photo is read and dropped, so that the camera gets free; message says whether the card has it |

Known limits: a recording ends when the app is left. A photo taken while the app is in the background or closed can't be fetched before the app is
opened again; whether the camera hangs until then isn't known. Each file has 4 MB reserved for its index. If the app is killed after more than about
an hour of recording, up to a fifth of it can be lost. Whether sound and picture match has not been measured.
