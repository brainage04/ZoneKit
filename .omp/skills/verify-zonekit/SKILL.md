---
name: verify-zonekit
description: Verify the ZoneKit FocusBlock Android screen after changes to offline status or lunch duration.
---

## Doctor

Use Bash in a clean checkout. Set `ANDROID_VERIFY_HOST` to a machine with KVM, `ANDROID_VERIFY_SDK` to its Android SDK with platform 37.1 and `ANDROID_VERIFY_EMULATOR_SDK` to its SDK with the emulator, which may be the same. Run `nomad-heavy --status` and require that machine to be ready. Run `ssh "${ANDROID_VERIFY_HOST:?}" "test -w /dev/kvm && test -d '${ANDROID_VERIFY_SDK:?}/platforms/android-37.1' && test -f '${ANDROID_VERIFY_EMULATOR_SDK:?}/system-images/android-35/google_apis/x86_64/system.img'"`. Stop on failure. Keep the emulator lock throughout the run. Use only a fresh mirror with no signing files or previous `build-proof`.

## Launch

Submit the block as a background Bash job with `timeout: 0`. The lock serializes runs with RewardCardsOffline.

```bash
set -eo pipefail
sdk=${ANDROID_VERIFY_SDK:?}
host=${ANDROID_VERIFY_HOST:?}
proof=$(mktemp -d -t zonekit-verify.XXXXXXXX)
echo "proof=$proof"
test ! -e build-proof
setsid --fork --wait nomad-heavy --host "$host" --mem 8G --env ZONEKIT_EMULATOR_SDK="${ANDROID_VERIFY_EMULATOR_SDK:?}" --env ANDROID_HOME="$sdk" --env ANDROID_SDK_ROOT="$sdk" \
  --lock /tmp/rco-emulator.lock --cleanup --checkout "$PWD" --fetch build-proof -- \
  .omp/skills/verify-zonekit/drive.sh |& tee "$proof/run.log"
mv build-proof "$proof/frames"
```

Require `emulator-5584 booted`, a successful install and `Activity: io.github.brainage04.focusblock/.MainActivity`.

## Drive

The helper reads labels in UI Automator dumps and taps their current bounds. It never supplies a server, token or location. Read `skill://verify-zonekit/features/README.md` for the actions and expected results.

## Evidence

Require `Verified offline status and lunch duration`. The offline tap does not verify Refresh. Report that path as blocked without a test server and token. Compare each XML file with its matching frame. Open each PNG in `$proof/frames`. Reject blank frames and unrelated screens. After a surprise, repeat Doctor before relaunching.

## Cleanup

The helper removes its disposable signing key, stops its emulator and private ADB server, and deletes the AVD. Nomad removes the mirror. On failure move any fetched `build-proof` into `$proof` before retrying. Keep the log and frames together.
