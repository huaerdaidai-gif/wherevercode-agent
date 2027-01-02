#!/usr/bin/env bash
# Install and launch the WcBindingsSmoke app on an iOS simulator,
# treating simulator boot readiness as a recoverable stage instead
# of a single point of failure.
#
# Why: the apple smoke step repeatedly died before install/launch
# because the one pre-created simulator picked first sat in
# boot/Data Migration past the bootstatus alarm (rc 142, no smoke
# log, app init never reached). Retrying the whole CI run blindly
# just re-rolls the same device. This script instead:
#   1. creates a fresh ephemeral simulator on the newest available
#      iOS runtime when possible (a brand-new device has no pending
#      data migration), falling back to the pre-created devices;
#   2. waits for boot readiness per device with segmented progress
#      (device state every 15s), and on bootstatus timeout does
#      shutdown + erase + one re-boot of the same device, then
#      moves on to the next candidate device;
#   3. bounds the whole device hunt by an overall deadline so the
#      10-minute CI step still fails with diagnostics, not a kill;
#   4. classifies every failure: simulator-not-ready (bootstatus
#      never completed, install never attempted), launch-side
#      (booted and installed but no WC_BINDINGS_SMOKE_START), or
#      app-side (START seen without OK/FAIL = hang inside the app
#      smoke sequence; HANDLE_READY narrows it further). Only the
#      first two classes retry on another device; an app-side hang
#      fails immediately so a real regression is never masked by
#      device shopping.
#
# Usage (from the rust/ working directory, as in CI):
#   bash WhereverCodeWorker/WcBindingsSmoke/ci-smoke-launch.sh "$APP"
# Timeouts and the candidate list are overridable for local stub
# tests; defaults are the CI values. Device loading remains
# NOT_RUN.
set -uo pipefail

APP="${1:?usage: ci-smoke-launch.sh <path-to-WcBindingsSmoke.app>}"
BUNDLE_ID="org.wherevercode.wc-bindings-smoke"
LOG="target/wc-smoke.log"
BOOTSTATUS_TIMEOUT="${WC_SMOKE_BOOTSTATUS_TIMEOUT:-180}"
BOOTSTATUS_RETRY_TIMEOUT="${WC_SMOKE_BOOTSTATUS_RETRY_TIMEOUT:-120}"
INSTALL_TIMEOUT="${WC_SMOKE_INSTALL_TIMEOUT:-120}"
LAUNCH_TIMEOUT="${WC_SMOKE_LAUNCH_TIMEOUT:-90}"
CREATE_TIMEOUT="${WC_SMOKE_CREATE_TIMEOUT:-60}"
ERASE_TIMEOUT="${WC_SMOKE_ERASE_TIMEOUT:-60}"
DEADLINE_SECONDS="${WC_SMOKE_DEADLINE:-480}"
MAX_DEVICES="${WC_SMOKE_MAX_DEVICES:-3}"
START_EPOCH=$(date +%s)
CREATED_UDID=""
UDID=""

mkdir -p target

stage() {
  echo "[smoke $(date -u '+%H:%M:%SZ')] $*"
}

remaining() {
  local now
  now=$(date +%s)
  echo $((START_EPOCH + DEADLINE_SECONDS - now))
}

# Cap a stage timeout by the overall deadline; prints 0 when the
# deadline is already exhausted so callers stop instead of starting
# a stage that cannot finish inside the CI step.
capped() {
  local want="$1" left
  left=$(remaining)
  if [ "$left" -le 0 ]; then
    echo 0
  elif [ "$want" -gt "$left" ]; then
    echo "$left"
  else
    echo "$want"
  fi
}

cleanup_created() {
  if [ -n "$CREATED_UDID" ]; then
    stage "cleanup: deleting ephemeral simulator $CREATED_UDID"
    xcrun simctl shutdown "$CREATED_UDID" >/dev/null 2>&1 || true
    xcrun simctl delete "$CREATED_UDID" >/dev/null 2>&1 || true
    CREATED_UDID=""
  fi
}
trap cleanup_created EXIT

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

device_state() {
  xcrun simctl list devices 2>/dev/null \
    | grep -F "$1" | head -1 || echo "(device $1 not listed)"
}

# bootstatus -b in the background with 15s segmented progress, so
# a slow-but-progressing boot (Data Migration) is visibly distinct
# from a wedged one, and the alarm bounds the wait either way.
wait_boot_ready() {
  local udid="$1" timeout="$2" label="$3"
  stage "$label: bootstatus -b $udid (timeout ${timeout}s)"
  perl -e 'alarm shift; exec @ARGV' "$timeout" \
    xcrun simctl bootstatus "$udid" -b &
  local pid=$! elapsed=0
  while kill -0 "$pid" 2>/dev/null; do
    sleep 1
    elapsed=$((elapsed + 1))
    if [ $((elapsed % 15)) -eq 0 ]; then
      stage "$label: bootstatus ${elapsed}s elapsed, state: $(device_state "$udid")"
    fi
    if [ "$elapsed" -gt $((timeout + 15)) ]; then
      stage "$label: bootstatus still running past alarm+15s; killing"
      kill -9 "$pid" 2>/dev/null || true
      break
    fi
  done
  wait "$pid"
  local rc=$?
  stage "$label: bootstatus rc=$rc after ~${elapsed}s"
  return "$rc"
}

dump_diagnostics() {
  stage "diagnostics: simulator state"
  device_state "$UDID"
  stage "diagnostics: smoke log so far"
  cat "$LOG" 2>/dev/null || echo "(no smoke log)"
  if grep -q WC_BINDINGS_SMOKE_START "$LOG" 2>/dev/null; then
    echo "classification: app-side; START seen but no OK/FAIL, hang is inside the app smoke sequence"
  elif [ "${BOOTED:-0}" -eq 1 ]; then
    echo "classification: launch-side; simulator booted but no START marker, app init not reached or stdout not attached"
  else
    echo "classification: simulator-not-ready; bootstatus never completed, install/launch never attempted"
  fi
  stage "diagnostics: simulator system log tail"
  tail -n 100 "$HOME/Library/Logs/CoreSimulator/$UDID/system.log" 2>/dev/null \
    || echo "(system.log unavailable)"
  stage "diagnostics: app process log, last 5m"
  perl -e 'alarm 30; exec @ARGV' xcrun simctl spawn "$UDID" \
    log show --last 5m --style compact \
    --predicate 'process == "WcBindingsSmoke"' 2>&1 | tail -n 100 || true
}

# One device, end to end. Returns 0 on smoke OK, 2 for a
# simulator/launch-side failure worth retrying on another device,
# 1 for an app-side failure that must fail the step as-is.
try_device() {
  UDID="$1"
  BOOTED=0
  local budget rc
  stage "device attempt: $UDID ($(device_state "$UDID"))"
  xcrun simctl boot "$UDID" >/dev/null 2>&1 || true

  budget=$(capped "$BOOTSTATUS_TIMEOUT")
  if [ "$budget" -le 0 ]; then
    stage "deadline exhausted before bootstatus on $UDID"
    return 2
  fi
  if ! wait_boot_ready "$UDID" "$budget" "boot"; then
    # Boot never became ready (the Data Migration wedge): erase
    # the device state that migration is stuck on and re-boot
    # once before giving up on this candidate.
    stage "boot not ready on $UDID; shutdown + erase + re-boot once"
    xcrun simctl shutdown "$UDID" >/dev/null 2>&1 || true
    budget=$(capped "$ERASE_TIMEOUT")
    if [ "$budget" -gt 0 ]; then
      run_with_timeout "$budget" "erase $UDID" \
        xcrun simctl erase "$UDID" || true
    fi
    xcrun simctl boot "$UDID" >/dev/null 2>&1 || true
    budget=$(capped "$BOOTSTATUS_RETRY_TIMEOUT")
    if [ "$budget" -le 0 ] \
      || ! wait_boot_ready "$UDID" "$budget" "boot-after-erase"; then
      stage "device $UDID never became ready; trying next candidate"
      dump_diagnostics
      xcrun simctl shutdown "$UDID" >/dev/null 2>&1 || true
      return 2
    fi
  fi
  BOOTED=1
  stage "device $UDID booted and ready"

  budget=$(capped "$INSTALL_TIMEOUT")
  if [ "$budget" -le 0 ]; then
    stage "deadline exhausted before install on $UDID"
    return 2
  fi
  if ! run_with_timeout "$budget" "install" \
    xcrun simctl install "$UDID" "$APP"; then
    stage "install failed on $UDID (simulator-side); trying next candidate"
    dump_diagnostics
    return 2
  fi

  budget=$(capped "$LAUNCH_TIMEOUT")
  if [ "$budget" -le 0 ]; then
    stage "deadline exhausted before launch on $UDID"
    return 2
  fi
  stage "launch (alarm ${budget}s, marker checks at 15/30/60/90s)"
  : > "$LOG"
  perl -e 'alarm shift; exec @ARGV' "$budget" \
    xcrun simctl launch --console-pty "$UDID" "$BUNDLE_ID" \
    </dev/null > "$LOG" 2>&1 &
  local launch_pid=$! elapsed=0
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
    if [ "$elapsed" -gt $((budget + 15)) ]; then
      stage "launch still running past alarm+15s; killing"
      kill -9 "$launch_pid" 2>/dev/null || true
      break
    fi
  done
  wait "$launch_pid"
  local launch_rc=$?
  stage "launch rc=$launch_rc after ~${elapsed}s"
  cat "$LOG"
  if [ "$launch_rc" -eq 0 ] && grep -q WC_BINDINGS_SMOKE_OK "$LOG"; then
    stage "iOS smoke app: link + simulator runtime OK (device $UDID)"
    return 0
  fi
  dump_diagnostics
  if grep -q WC_BINDINGS_SMOKE_START "$LOG"; then
    # App init was reached: this is the app's failure, not the
    # simulator's. Do not shop for another device.
    stage "app-side failure on $UDID; not retrying on another device"
    return 1
  fi
  stage "launch-side failure on $UDID; trying next candidate"
  return 2
}

# Candidate list: a fresh ephemeral device first (no pending data
# migration), then the pre-created available iPhones. Stub tests
# pin the list with WC_SMOKE_UDIDS and WC_SMOKE_SKIP_CREATE=1.
CANDIDATES=()
if [ -n "${WC_SMOKE_UDIDS:-}" ]; then
  IFS=',' read -r -a CANDIDATES <<< "$WC_SMOKE_UDIDS"
else
  if [ "${WC_SMOKE_SKIP_CREATE:-0}" != "1" ]; then
    budget=$(capped "$CREATE_TIMEOUT")
    if [ "$budget" -gt 0 ]; then
      stage "creating ephemeral simulator on newest iOS runtime"
      CREATED_UDID=$(perl -e 'alarm shift; exec @ARGV' "$budget" \
        python3 - <<'PYEOF' 2>/dev/null || true
import json, subprocess, sys

def simctl(*args):
    return subprocess.run(
        ["xcrun", "simctl", *args], capture_output=True, text=True)

runtimes = json.loads(simctl("list", "runtimes", "-j").stdout)["runtimes"]
ios = [r for r in runtimes
       if r.get("isAvailable") and "iOS" in r.get("name", "")]
if not ios:
    sys.exit(1)
runtime = max(ios, key=lambda r: [int(p) for p in
              r.get("version", "0").split(".") if p.isdigit()])
types = json.loads(simctl("list", "devicetypes", "-j").stdout)["devicetypes"]
iphones = [t for t in types if t["name"].startswith("iPhone")]
if not iphones:
    sys.exit(1)
# Prefer a mainstream recent model; any iPhone type boots the app.
pick = next((t for t in iphones if "iPhone 16" in t["name"]),
            next((t for t in iphones if "iPhone 15" in t["name"]),
                 iphones[0]))
created = simctl("create", "wc-bindings-smoke",
                 pick["identifier"], runtime["identifier"])
if created.returncode != 0:
    sys.exit(1)
print(created.stdout.strip())
PYEOF
)
      if [ -n "$CREATED_UDID" ]; then
        stage "ephemeral simulator: $CREATED_UDID"
        CANDIDATES+=("$CREATED_UDID")
      else
        stage "ephemeral simulator creation failed; using pre-created devices"
      fi
    fi
  fi
  while IFS= read -r udid; do
    [ -n "$udid" ] && CANDIDATES+=("$udid")
  done <<EOF
$(xcrun simctl list devices available -j | python3 -c '
import json, sys
d = json.load(sys.stdin)
for rt, devs in d["devices"].items():
    if "iOS" not in rt:
        continue
    for dev in devs:
        if dev.get("isAvailable") and "iPhone" in dev["name"]:
            print(dev["udid"])
')
EOF
fi

if [ "${#CANDIDATES[@]}" -eq 0 ]; then
  stage "no available iPhone simulator candidate found"
  exit 1
fi
stage "simulator candidates: ${CANDIDATES[*]} (max $MAX_DEVICES attempts, deadline ${DEADLINE_SECONDS}s)"

attempt=0
last_rc=1
for udid in "${CANDIDATES[@]}"; do
  attempt=$((attempt + 1))
  if [ "$attempt" -gt "$MAX_DEVICES" ]; then
    stage "device attempt cap $MAX_DEVICES reached"
    break
  fi
  if [ "$(remaining)" -le 0 ]; then
    stage "overall deadline ${DEADLINE_SECONDS}s exhausted"
    break
  fi
  try_device "$udid"
  last_rc=$?
  if [ "$last_rc" -eq 0 ]; then
    exit 0
  fi
  if [ "$last_rc" -eq 1 ]; then
    exit 1
  fi
done

stage "smoke failed on all attempted simulator candidates (last rc=$last_rc)"
exit 1
