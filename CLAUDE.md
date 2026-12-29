# Working in this repo
Read `docs/PLAN.md` and `docs/a6600/MEASUREMENTS.md` first.

- **Speed matters:** the owner wants drop 1 as soon as possible. Build the shortest path that works, show it early, polish later. No approval
  stops between steps of drop 1. Ask the owner only when a decision is really theirs, and keep working on something else meanwhile.
- **Work in parallel** with subagents where parts don't depend on each other. Fix the interfaces between `ptp`, `simulator` and `app` first, then
  give each subagent its own folder or git worktree. Check their results yourself.
- **NixOS host:** a command that isn't on PATH isn't missing. Use `nix shell nixpkgs#<pkg> -c <cmd>` or a dev shell in this repo's `flake.nix`
  (JDK, ffmpeg and so on). Never install globally or change the system configuration, and never run `nix-collect-garbage`.
- **Android SDK** is at `$ANDROID_HOME` (platforms 35 to 37.1, build-tools 36.0.0, NDK, emulator, system images). It is shared: use it, don't change or
  remove anything in it. Prebuilt SDK tools run here already. Gradle 9.9.1, AGP 9.5.3, Kotlin 2.4.21 and Compose BOM 2026.11.01 are used by another
  project here, so they are probably in `~/.gradle` already; prefer them.
- **Share the machine:** 12 threads, 30 GB of memory, used by the owner and by another agent (Kolahal) that builds and runs emulators. Nobody
  waits for free memory: zram and the ZFS cache give way. At most one Gradle build and one emulator of ours. Use your own AVD with its own name
  and port 5580 or higher, always pass `-s` to adb, and never touch other emulators, never run `adb kill-server`.
- **On battery** work goes on as usual, builds and emulators too. Only below 25% on battery finish the step, save, and pause the heavy ones.
- **The owner's phone and camera:** use them only when the owner has said in this session that they are ready. Install only this app. Never format, delete or change
  settings on the camera outside a test that the owner agreed to.
- **Stay in this folder.** Don't read or change other projects, `~/Projects/GitHub/kolahal` included: it holds signing files.
- **Own code only.** Never download, unpack or decompile Monitor+, and don't copy its name, texts, icons or screens. Learn the protocol from
  libgphoto2 (LGPL) and AlphaWire (MIT) by reading, and write our own; name both in the README. Sony's Camera Remote Command documents are only for companies:
  don't download them.
- **Git:** `origin` is the public repository `mtwabpin/camera-monitor`. Push `main` when a piece of work is finished and its tests pass. Only the owner decides
  about making it public or about releases. The identity is already set in this clone (mtwabpin, unsigned); don't change it. Small
  commits with clear messages, ending only with `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`. No personal names, emails, home paths or serial numbers in files.
- **Privacy:** the app asks for USB, microphone and nothing else. Real pictures from the owner's camera never go into the repository.
- Check library APIs against current docs or source, not memory. Report measured numbers and failures as they are, and say what is only simulated.
