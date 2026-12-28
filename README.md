# Camera Monitor (working title)
An Android app that shows and records the live picture of a Sony camera (tested model: a6600) over a USB cable. Independent project; not
connected with Sony. Plan: [docs/PLAN.md](docs/PLAN.md). Trying it: [docs/TRY.md](docs/TRY.md). Measurements: [docs/a6600](docs/a6600/MEASUREMENTS.md).

- `ptp`: the camera's protocol in plain Kotlin. `simulator`: a camera that answers like the a6600. `app`: the Android app.
- Build: `tools/gradle.sh :app:assembleDebug` (Nix with flakes for JDK 21, Android SDK at `$ANDROID_HOME`). Tests: `tools/gradle.sh test`.
- The app asks for USB and the microphone. It has no network permission.

The protocol was learned by reading [libgphoto2](https://github.com/gphoto/libgphoto2) (LGPL) and
[AlphaWire](https://github.com/watsonmw/alphawire) (MIT); the code here is our own. Thanks to both projects.
The app uses AndroidX, Jetpack Compose, Media3 and Kotlin coroutines (Apache 2.0).

## State of drop 1 (28 Dec 2026)
**Only simulated so far:** emulator with Android 16 and the simulated camera. USB on a phone, a phone's own video encoder and the real camera with
this app are untested. The emulator has no USB host, so `UsbTransport` and the questions for access have never run.

| Tested in the emulator | Result |
|---|---|
| Unit tests | 149 pass (ptp 75, simulator 70, app 4) |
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

Known limits: a recording ends when the app is left. Each file has 4 MB reserved for its index. If the app is killed after more than about an hour of
recording, up to a fifth of it can be lost. Whether sound and picture match has not been measured.
