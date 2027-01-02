#!/usr/bin/env bash
# Stub regression for ci-smoke-launch.sh: no simulator needed.
# A fake `xcrun` on PATH simulates the failure classes the script
# must distinguish:
#   1. wedged-boot: install never succeeds on the first device
#      (simulator never ready), second device installs/launches OK
#      -> script must recover on the second device, exit 0.
#   2. app-hang: launch prints START then hangs
#      -> script must fail at once, exit 1, no second device tried.
#   3. launch-side: launch exits without START on device 1,
#      device 2 succeeds -> exit 0.
# Run from the rust/ directory:
#   bash WhereverCodeWorker/WcBindingsSmoke/ci-smoke-launch-test.sh
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin" "$WORK/run/target" "$WORK/app.app"
cd "$WORK/run"

cat > "$WORK/bin/xcrun" <<'STUB'
#!/usr/bin/env bash
# Fake simctl. Behaviour is keyed by device id suffix and the
# STUB_SCENARIO env var; every invocation is appended to $STUB_LOG.
echo "simctl $*" >> "$STUB_LOG"
[ "$1" = "simctl" ] || exit 1
shift
cmd="$1"; shift
case "$cmd" in
  list)
    echo "    StubPhone (DEV-A) (Shutdown)"
    echo "    StubPhone (DEV-B) (Shutdown)"
    ;;
  boot|shutdown|erase|delete)
    exit 0
    ;;
  install)
    udid="$1"
    if [ "$STUB_SCENARIO" = "wedged-boot" ] && [ "$udid" = "DEV-A" ]; then
      echo "Unable to lookup in current state: Booting" >&2
      exit 1
    fi
    exit 0
    ;;
  launch)
    udid="$2"
    case "$STUB_SCENARIO" in
      app-hang)
        echo "WC_BINDINGS_SMOKE_START"
        sleep 30
        ;;
      launch-side)
        if [ "$udid" = "DEV-A" ]; then
          echo "simulator failed to launch" >&2
          exit 1
        fi
        echo "WC_BINDINGS_SMOKE_START"
        echo "WC_BINDINGS_SMOKE_OK healthy"
        ;;
      *)
        echo "WC_BINDINGS_SMOKE_START"
        echo "WC_BINDINGS_SMOKE_OK healthy"
        ;;
    esac
    exit 0
    ;;
  spawn)
    exit 0
    ;;
  *)
    exit 0
    ;;
esac
STUB
chmod +x "$WORK/bin/xcrun"

failures=0
run_case() {
  local scenario="$1" want_rc="$2"
  export STUB_SCENARIO="$scenario"
  export STUB_LOG="$WORK/$scenario.log"
  : > "$STUB_LOG"
  PATH="$WORK/bin:$PATH" \
  WC_SMOKE_SKIP_CREATE=1 \
  WC_SMOKE_UDIDS="DEV-A,DEV-B" \
  WC_SMOKE_INSTALL_BUDGET=3 \
  WC_SMOKE_INSTALL_ATTEMPT_TIMEOUT=5 \
  WC_SMOKE_INSTALL_RETRY_SLEEP=1 \
  WC_SMOKE_LAUNCH_TIMEOUT=2 \
  WC_SMOKE_LAUNCH_BUDGET=3 \
  WC_SMOKE_LAUNCH_RETRY_SLEEP=1 \
  WC_SMOKE_DEADLINE=60 \
    bash "$HERE/ci-smoke-launch.sh" "$WORK/app.app" \
    > "$WORK/$scenario.out" 2>&1
  local rc=$?
  if [ "$rc" -ne "$want_rc" ]; then
    echo "FAIL $scenario: rc=$rc want $want_rc"
    cat "$WORK/$scenario.out"
    failures=$((failures + 1))
    return
  fi
  echo "ok $scenario (rc=$rc)"
}

run_case wedged-boot 0
grep -q "install DEV-A" "$WORK/wedged-boot.log" \
  || { echo "FAIL wedged-boot: install retry not attempted"; failures=$((failures + 1)); }
grep -q "launch --console-pty DEV-B" "$WORK/wedged-boot.log" \
  || { echo "FAIL wedged-boot: second device not tried"; failures=$((failures + 1)); }
grep -q "classification: simulator-not-ready" "$WORK/wedged-boot.out" \
  || { echo "FAIL wedged-boot: not-ready classification missing"; failures=$((failures + 1)); }

run_case app-hang 1
if grep -q "DEV-B" "$WORK/app-hang.log"; then
  echo "FAIL app-hang: second device tried after START (app failure masked)"
  failures=$((failures + 1))
fi
grep -q "classification: app-side" "$WORK/app-hang.out" \
  || { echo "FAIL app-hang: app-side classification missing"; failures=$((failures + 1)); }

run_case launch-side 0
grep -q "classification: launch-side" "$WORK/launch-side.out" \
  || { echo "FAIL launch-side: launch-side classification missing"; failures=$((failures + 1)); }

if [ "$failures" -ne 0 ]; then
  echo "ci-smoke-launch stub tests: $failures failure(s)"
  exit 1
fi
echo "ci-smoke-launch stub tests: all passed"
