#!/usr/bin/env bash
# Install and launch the WcBindingsSmoke app on an iOS simulator with
# segmented timeouts and failure diagnostics.
#
# Why: the apple smoke step twice hung at launch for the full 90s
# alarm with no output (exit 142), and the log could not distinguish
# a slow/wedged simulator from a hang inside the app. This script
# timestamps every stage, bounds bootstatus/install/launch
# separately, reports which app markers have appeared at 15/30/60/90s
# during launch, and on any failure dumps simulator state and logs
# plus a classification:
#   - no WC_BINDINGS_SMOKE_START: launch/simulator side, app init
#     was never reached (or stdout was never attached)
#   - START without OK/FAIL: app init was reached, hang is inside
#     the smoke sequence (HANDLE_READY further narrows it to after
#     CoreHandle construction)
#
# Usage (from the rust/ working directory, as in CI):
#   bash WhereverCodeWorker/WcBindingsSmoke/ci-smoke-launch.sh "$APP"
# Timeouts are overridable for local stub tests; defaults are the CI
# values. Device loading remains NOT_RUN.
set -uo pipefail

APP="${1:?usage: ci-smoke-launch.sh <path-to-WcBindingsSmoke.app>}"
BUNDLE_ID="org.wherevercode.wc-bindings-smoke"
LOG="target/wc-smoke.log"
BOOTSTATUS_TIMEOUT="${WC_SMOKE_BOOTSTATUS_TIMEOUT:-180}"
INSTALL_TIMEOUT="${WC_SMOKE_INSTALL_TIMEOUT:-120}"
LAUNCH_TIMEOUT="${WC_SMOKE_LAUNCH_TIMEOUT:-90}"

mkdir -p target

stage() {
  echo "[smoke $(date -u '+%H:%M:%SZ')] $*"
}

# Run a command under a hard alarm; the timer survives exec, so a
# wedged simctl is killed with SIGALRM (rc 142) instead of eating
# the whole step timeout with no diagnostics.
run_with_timeout() {
  local seconds="$1" label="$2"
  shift 2
  stage "$label (timeout ${seconds}s)"
  perl -e 'alarm shift; exec @ARGV' "$seconds" "$@"
  local rc=$?
  stage "$label rc=$rc"
  return "$rc"
}

dump_diagnostics() {
  stage "diagnostics: simulator state"
  xcrun simctl list devices | grep -E "$UDID|Booted" || true
  stage "diagnostics: smoke log so far"
  cat "$LOG" 2>/dev/null || echo "(no smoke log)"
  if grep -q WC_BINDINGS_SMOKE_START "$LOG" 2>/dev/null; then
    echo "classification: app init reached (START seen) but no OK/FAIL; hang is inside the app smoke sequence"
  else
    echo "classification: no START marker; launch/simulator side, app init not reached or stdout not attached"
  fi
  stage "diagnostics: simulator system log tail"
  tail -n 100 "$HOME/Library/Logs/CoreSimulator/$UDID/system.log" 2>/dev/null \
    || echo "(system.log unavailable)"
  stage "diagnostics: app process log, last 5m"
  perl -e 'alarm 30; exec @ARGV' xcrun simctl spawn "$UDID" \
    log show --last 5m --style compact \
    --predicate 'process == "WcBindingsSmoke"' 2>&1 | tail -n 100 || true
}

UDID=$(xcrun simctl list devices available -j | python3 -c 'import json,sys; d=json.load(sys.stdin); print(next(dev["udid"] for rt,devs in d["devices"].items() if "iOS" in rt for dev in devs if dev.get("isAvailable") and "iPhone" in dev["name"]))')
stage "simulator: $UDID"
stage "boot"
xcrun simctl boot "$UDID" || true

run_with_timeout "$BOOTSTATUS_TIMEOUT" "bootstatus -b" \
  xcrun simctl bootstatus "$UDID" -b
rc=$?
if [ "$rc" -ne 0 ]; then
  dump_diagnostics
  exit "$rc"
fi

run_with_timeout "$INSTALL_TIMEOUT" "install" \
  xcrun simctl install "$UDID" "$APP"
rc=$?
if [ "$rc" -ne 0 ]; then
  dump_diagnostics
  exit "$rc"
fi

stage "launch (alarm ${LAUNCH_TIMEOUT}s, marker checks at 15/30/60/90s)"
: > "$LOG"
perl -e 'alarm shift; exec @ARGV' "$LAUNCH_TIMEOUT" \
  xcrun simctl launch --console-pty "$UDID" "$BUNDLE_ID" \
  </dev/null > "$LOG" 2>&1 &
launch_pid=$!
elapsed=0
while kill -0 "$launch_pid" 2>/dev/null; do
  sleep 1
  elapsed=$((elapsed + 1))
  case "$elapsed" in
    15|30|60|90)
      stage "launch segment ${elapsed}s: markers so far:"
      grep -E 'WC_BINDINGS_SMOKE_(START|HANDLE_READY|OK|FAIL)' "$LOG" \
        || echo "(no marker yet)"
      ;;
  esac
  if [ "$elapsed" -gt $((LAUNCH_TIMEOUT + 15)) ]; then
    stage "launch still running past alarm+15s; killing"
    kill -9 "$launch_pid" 2>/dev/null || true
    break
  fi
done
wait "$launch_pid"
launch_rc=$?
stage "launch rc=$launch_rc after ~${elapsed}s"
cat "$LOG"
if [ "$launch_rc" -ne 0 ]; then
  dump_diagnostics
  exit "$launch_rc"
fi
if ! grep -q WC_BINDINGS_SMOKE_OK "$LOG"; then
  stage "launch exited 0 but WC_BINDINGS_SMOKE_OK missing"
  dump_diagnostics
  exit 1
fi
stage "iOS smoke app: link + simulator runtime OK"
