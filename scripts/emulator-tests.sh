#!/bin/bash
# The tests on an Android emulator: pictures of every screen, accessibility, the update from 1.0, the core against a throwaway
# SSH server on this machine, and random taps. Linux only, with /dev/kvm. For GitHub's machines: it makes a user "sshtest".
#   scripts/emulator-tests.sh pictures|checks|core|random
# Results are in build-emulator/: pictures/, cut-text.txt, accessibility.txt, speed.txt, *.log.
set -euo pipefail
cd "$(dirname "$0")/.."
PART=$1; OUT=$PWD/build-emulator; mkdir -p "$OUT"; API=${API:-35}
SDK=${ANDROID_HOME:?}; PATH="$SDK/platform-tools:$SDK/emulator:$SDK/cmdline-tools/latest/bin:$PATH"; PKG=com.picad.netssh
IMAGE="system-images;android-$API;google_apis;x86_64"
if [ "$PART" != apks ] && ! adb devices | grep -q "emulator-"; then
  [ -w /dev/kvm ] || sudo chmod 666 /dev/kvm
  (set +o pipefail; yes | sdkmanager emulator platform-tools "$IMAGE" > "$OUT/sdk.log" 2>&1) || { tail "$OUT/sdk.log"; exit 1; }
  export ANDROID_AVD_HOME="$HOME/.android/avd"; mkdir -p "$ANDROID_AVD_HOME"   # the two tools look in different folders without it
  avdmanager create avd -f -n netssh -k "$IMAGE" -d pixel_7 > /dev/null < <(echo no)
  nohup emulator -avd netssh -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 4096 -cores 4 > "$OUT/emulator.log" 2>&1 &
  sleep 5; kill -0 $! || { cat "$OUT/emulator.log"; exit 1; }
  timeout 300 adb wait-for-device shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done'
  for s in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global $s 0; done
fi
adb install -r app/build/outputs/apk/debug/app-debug.apk > /dev/null; adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk > /dev/null
adb logcat -c || true

run() { # name, instrumentation arguments
  local name=$1; shift
  timeout 2400 adb shell am instrument -w "$@" $PKG.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | tee "$OUT/$name.log" | grep -E "^(OK|Tests run|[0-9]+\) |FAILURES|java\.lang\.Assertion|INSTRUMENTATION_(FAILED|ABORTED)|Process crashed)" || true
  grep -qE "^OK \([1-9]" "$OUT/$name.log"
}
fail=0
case $PART in
  pictures) T=$PKG.ScreensTest; run pictures -e class "$T#solid,$T#solidLargeText,$T#glass,$T#glassLargeText" || fail=1;;
  checks) T=$PKG.ScreensTest; run checks -e class "$T#accessibility,$T#settingsAreKept,$T#addChangeDelete,$PKG.UpgradeTest" || fail=1;;
  core)
    PASS=$(openssl rand -hex 12); [ "${GITHUB_ACTIONS:-}" ] && echo "::add-mask::$PASS"
    id sshtest > /dev/null 2>&1 || sudo useradd -m -s /bin/bash sshtest; echo "sshtest:$PASS" | sudo chpasswd
    sudo mkdir -p /run/sshd; D=$(mktemp -d); ssh-keygen -q -t ed25519 -N "" -f "$D/host"
    printf 'Port 2222\nListenAddress 127.0.0.1\nListenAddress ::1\nHostKey %s\nPidFile %s/pid\nPasswordAuthentication yes\nKbdInteractiveAuthentication no\nUsePAM no\nAllowUsers sshtest\nMaxStartups 100\nSubsystem sftp internal-sftp\n' "$D/host" "$D" > "$D/config"
    sudo chown root "$D/host"; sudo /usr/sbin/sshd -f "$D/config" -E "$D/log"
    run core -e class $PKG.CoreTest,$PKG.DesktopTest -e sshPort 2222 -e sshUser sshtest -e sshPassword "$PASS" || fail=1
    sudo tail -5 "$D/log" || true; sudo kill "$(cat "$D/pid")";;
  random)
    # Time until the first screen, five cold starts.
    for _ in 1 2 3 4 5; do adb shell am force-stop $PKG; sleep 2; adb shell am start -W -n $PKG/.MainActivity | grep TotalTime; done | tee -a "$OUT/speed.txt"
    # No system keys, so the taps stay in the app.
    for seed in 11 22 33; do
      adb shell monkey -p $PKG -s $seed --throttle 40 --pct-syskeys 0 --pct-anyevent 0 --pct-appswitch 1 -v 12000 > "$OUT/random-$seed.log" 2>&1 || true
      if grep -qE "^// (CRASH|NOT RESPONDING)|System appears to have crashed" "$OUT/random-$seed.log"; then fail=1; echo "Seed $seed:"; grep -A 15 -E "^// (CRASH|NOT RESPONDING)" "$OUT/random-$seed.log" | head -40; elif grep -q "^Events injected" "$OUT/random-$seed.log"; then echo "Seed $seed: $(grep "^Events injected" "$OUT/random-$seed.log")"; else fail=1; echo "Seed $seed stopped early:"; tail -5 "$OUT/random-$seed.log"; fi
    done;;
esac
adb pull "/sdcard/Android/data/$PKG/files/." "$OUT/" > /dev/null 2>&1 || true
adb logcat -d -b crash > "$OUT/crash.log" || true
for f in cut-text accessibility speed; do [ ! -s "$OUT/$f.txt" ] || { echo "== $f: $(wc -l < "$OUT/$f.txt") lines"; sort -u "$OUT/$f.txt" | sed -n 1,150p; }; done
exit $fail
