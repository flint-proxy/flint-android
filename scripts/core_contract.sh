#!/usr/bin/env bash
# The contract of the two cores, on a device: each class of tests of
# android/service/src/androidTest runs in a process of its own against each
# real core, through the seam the app uses (CoreAdapter).
#
#   core_contract.sh [mihomo|concord ...] [-- Class ...]
#
# The test APK is built first unless CONTRACT_APK names one. With more than
# one device attached, set ANDROID_SERIAL.
set -euo pipefail
cd "$(dirname "$0")/.."

cores=()
classes=()
into=cores
for arg in "$@"; do
  case $arg in
    --) into=classes ;;
    *) if [ $into = cores ]; then cores+=("$arg"); else classes+=("$arg"); fi ;;
  esac
done
[ ${#cores[@]} -gt 0 ] || cores=(mihomo concord)
tests=android/service/src/androidTest/java/io/github/oviron/flint/service/contract
if [ ${#classes[@]} -eq 0 ]; then
  for file in "$tests"/*ContractTest.kt; do classes+=("$(basename "$file" .kt)"); done
fi

apk=${CONTRACT_APK:-}
if [ -z "$apk" ]; then
  (cd android && ./gradlew --quiet :service:assembleDebugAndroidTest)
  apk=$(find build/service/outputs/apk/androidTest -name '*.apk' | head -1)
fi
package=io.github.oviron.flint.service.test
adb install -r -t "$apk" >/dev/null
adb shell appops set $package ACTIVATE_VPN allow

failed=0
for core in "${cores[@]}"; do
  for class in "${classes[@]}"; do
    out=$(adb shell am instrument -w -e core "$core" -e class "io.github.oviron.flint.service.contract.$class" \
      $package/androidx.test.runner.AndroidJUnitRunner 2>&1 | tr -d '\r') || true
    # The instrumentation always exits with 0: only its last line tells.
    if grep -Eq '^OK \([1-9][0-9]* tests?\)' <<<"$out"; then
      echo "ok      $core $class $(grep -Eo '^OK \(.*' <<<"$out")"
    else
      echo "FAILED  $core $class"
      while IFS= read -r line; do echo "        $line"; done <<<"$out"
      failed=1
    fi
  done
done
exit $failed
