# Camera Monitor (working title)
An Android app that shows and records the live picture of a Sony camera (tested model: a6600) over a USB cable. Independent project; not
connected with Sony. Plan: [docs/PLAN.md](docs/PLAN.md). Trying it: [docs/TRY.md](docs/TRY.md). Measurements: [docs/a6600](docs/a6600/MEASUREMENTS.md).

- `ptp`: the camera's protocol in plain Kotlin. `simulator`: a camera that answers like the a6600. `app`: the Android app.
- Build: `tools/gradle.sh :app:assembleDebug` (Nix with flakes for JDK 21, Android SDK at `$ANDROID_HOME`). Tests: `tools/gradle.sh test`.
- The app asks for USB and the microphone. It has no network permission.

The protocol was learned by reading [libgphoto2](https://github.com/gphoto/libgphoto2) (LGPL) and
[AlphaWire](https://github.com/watsonmw/alphawire) (MIT); the code here is our own. Thanks to both projects.
The app uses AndroidX, Jetpack Compose, Media3 and Kotlin coroutines (Apache 2.0).
