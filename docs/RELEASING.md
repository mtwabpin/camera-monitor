# Building and publishing on GitHub
| Workflow | Runs on | Does |
|---|---|---|
| `build.yml` | each push to `main` that changes more than texts, pull requests, by hand | unit tests, lint, release build, check of the permissions; keeps the unsigned APK for 14 days |
| `release.yml` | a pushed tag `v*` | checks the version, runs `build.yml`, signs the APK, checks the signature, publishes the release |

The device tests need an emulator and stay on the owner's computer (`tools/emulator.sh`).

## A new version
1. In `app/build.gradle.kts` raise `versionCode` and `versionName`.
2. Write `docs/releases/X.Y.Z.md`; it becomes the text of the release.
3. Commit, push `main`, and wait until Build is green.
4. `git tag vX.Y.Z && git push origin vX.Y.Z`

The release stops before it publishes anything when the tag isn't the version, the notes are missing, `versionCode` isn't higher than the last
release's, a test fails, the app asks for a new permission, or the APK carries another certificate. Then fix it, delete the tag
(`git push --delete origin vX.Y.Z && git tag -d vX.Y.Z`) and tag again.

## The key
- `tools/make-key.sh` made it once, in `~/.config/camera-monitor-key`: the key and its password. **Keep a private backup of that folder.** GitHub
  never gives a secret back, and without the key an installed app can't be updated any more, only removed and installed again.
- `tools/make-key.sh --secrets` stores both in the environment `release` on GitHub. Only runs on a `v*` tag can use it.
- Only the last job of `release.yml` sees the key. Gradle, its plugins and the project's code run in another job, without the key and without the
  right to publish.
- Certificate (SHA-256): `a7738365bb5ad088f07717f455983154bc86ecbc27d08cebcc9ea115ba695b25`
- A debug build from a computer is signed with that computer's debug key. It can't be installed over a release, and a release not over it.
