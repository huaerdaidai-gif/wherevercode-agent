#!/usr/bin/env bash
# Verify the generated Kotlin and Swift bindings carry the full exported
# wc-bindings surface as declarations, not just as text.
#
# Usage (from the workspace root):
#   bash crates/wc-bindings/scripts/check-bindings-consistency.sh [out-dir]
#   bash crates/wc-bindings/scripts/check-bindings-consistency.sh --self-test [out-dir]
#
# Regenerates bindings via generate-bindings.sh, then checks, per
# language, inside the relevant declaration block (comments and string
# literals stripped first, so a name mentioned in a comment, a string,
# or as part of a longer identifier does not count):
#   - CoreHandle interface/protocol declares every exported method;
#   - the CoreHandle class itself is declared;
#   - TaskSnapshot record declares `kind: TaskKind` and
#     `state: TaskState` fields with those exact types;
#   - TaskState / TaskKind / HandleState / BindingErrorCode enums
#     declare every variant with its exact wire value;
#   - the BindingError error type declares every variant (Kotlin
#     `BindingException` subclasses, Swift `BindingError` cases);
#   - the Kotlin package / Swift FFI module declarations survive.
#
# It is a structural declaration check, not a compile check: no shell
# build compiles these bindings yet (real shell compile/link NOT_RUN).
#
# --self-test additionally proves the check can fail: it renames every
# checked declaration to a longer identifier, and separately wraps
# every checked declaration in a block comment, one at a time, and
# requires the check to reject each mutated copy. A declaration that
# only survives as a comment or as part of a longer name must not pass.
#
# When adding an export to the Rust surface, add it to the tables in
# the embedded checker in the same change.
#
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

cd "$(dirname "$0")/../../.."

SELF_TEST=0
if [ "${1:-}" = "--self-test" ]; then
  SELF_TEST=1
  shift
fi
OUT_DIR="${1:-target/bindings-consistency}"

bash crates/wc-bindings/scripts/generate-bindings.sh "$OUT_DIR"

OUT_DIR="$OUT_DIR" SELF_TEST="$SELF_TEST" python3 - <<'PYEOF'
import functools
import os
import re
import sys
from pathlib import Path

OUT = Path(os.environ["OUT_DIR"])
SELF_TEST = os.environ.get("SELF_TEST") == "1"

METHODS = [
    "handleId", "state", "isClosed", "close", "healthCheck",
    "echoTaskStateChecked", "validateTaskTransition",
    "isTerminalTaskState", "parseTaskState", "queuedTask",
    "applyTaskTransition", "taskStateName",
    "offerMention", "mentionCodecRoundtrip",
    "storageOpen", "storageGet", "storagePut", "storageDelete",
    "storageListKeys", "gatewayDecide", "gatewayIosParseSubscription", "gatewayIosValidateNode", "gatewayIosRegion", "gatewayIosParseRuleText", "gatewayIosRuleClashLine", "gatewayIosRouteResolve", "gatewayIosLoadGate", "gatewayIosStoreApplySucceeded", "gatewayIosSortLatencies", "gatewayIosPickFastest", "gatewayIosNextAfterFailure", "gatewayIosActiveNodeName", "gatewayIosFailoverRecordFailure", "gatewayIosFailoverRecordSuccess", "gatewayIosSubscriptionShouldUpdate", "gatewayIosSubscriptionIsDue", "gatewayIosClampIntervalHours", "gatewayIosSpeedTestPrecheck", "gatewayIosSpeedTestResult", "gatewayIosSwitchLogAppend", "gatewayIosSwitchLogLines", "gatewayIosSubscriptionCleanup", "gatewayIosSpeedSelection", "gatewayCoreGroupApply", "gatewayValidateUserRules", "gatewayDedupUserRules",
    "channelMentionVerdict", "channelDedupOffer",
    "channelSequenceObserve",
    "encodeSignalFrame", "consumeSignalFrame",
    "runtimeOpen", "runtimeStatus", "runtimeClose",
    "runtimeHostSubmit", "runtimeHostRunNext", "runtimeHostCancel",
    "runtimeHostPendingKeys", "runtimeAsyncSubmit", "runtimeAsyncGet",
    "runtimeAsyncCancel", "runtimeAuditAppend", "runtimeTaskStart",
    "runtimeTaskCount", "runtimeInboxOffer", "runtimeInboxOfferMention",
    "runtimeHandSubmit", "runtimeHandEmergencyStop", "runtimeHandResetStop",
    "runtimeGatewayDecide", "runtimeGatewaySetSubscription",
    "runtimeGatewaySelect", "runtimeGatewayMarkHealth",
    "runtimeTcpBind", "runtimeTcpRecv", "runtimeTcpConnect",
    "runtimeTcpSend", "runtimeFrameRoundtrip",
]
# Record fields: (field name, declared type) in both languages.
FIELDS = [("kind", "TaskKind"), ("state", "TaskState")]
# Enum variants with exact wire values: (kotlin name, swift name, value).
ENUMS = {
    "TaskState": [
        ("PENDING", "pending", 0), ("RUNNING", "running", 1),
        ("SUCCEEDED", "succeeded", 2), ("FAILED", "failed", 3),
        ("CANCELLED", "cancelled", 4), ("QUEUED", "queued", 5),
        ("CLAIMED", "claimed", 6), ("REVIEWING", "reviewing", 7),
        ("APPROVED", "approved", 8), ("NEEDS_DECISION", "needsDecision", 9),
        ("DONE", "done", 10),
    ],
    "TaskKind": [("WORK", "work", 0), ("REVIEW", "review", 1),
                 ("PACK", "pack", 2)],
    "HandleState": [("ACTIVE", "active", 0), ("CLOSED", "closed", 1)],
    "GatewayAction": [("DIRECT", "direct", 0), ("NODE", "node", 1),
                      ("REJECT", "reject", 2)],
    "GatewayIosNodeType": [("VLESS_REALITY", "vlessReality", 0), ("ANY_TLS", "anyTls", 1)],
    "GatewayIosRuleKind": [("DOMAIN", "domain", 0), ("DOMAIN_SUFFIX", "domainSuffix", 1), ("DOMAIN_KEYWORD", "domainKeyword", 2), ("IP_CIDR", "ipCidr", 3)],
    "GatewayIosRoute": [("BYPASS", "bypass", 0), ("DIRECT", "direct", 1), ("NODE", "node", 2), ("REJECT", "reject", 3)],
    "GatewayIosLoadGateKind": [("DIRECT_ALLOWED", "directAllowed", 0), ("VIA_PROXY", "viaProxy", 1), ("FAIL_CLOSED", "failClosed", 2)],
    "GatewaySelectorStrategy": [("ORDERED", "ordered", 0), ("LOWEST_LATENCY", "lowestLatency", 1), ("ROUND_ROBIN", "roundRobin", 2)],
    "GatewayCoreGroupOperation": [("SELECT", "select", 0), ("FAILOVER", "failover", 1), ("MARK_SUCCESS", "markSuccess", 2), ("MARK_FAILURE", "markFailure", 3), ("VALIDATE_ONLY", "validateOnly", 4)],
    "BindingErrorCode": [
        ("OK", "ok", 0), ("INVALID_ARGUMENT", "invalidArgument", 1),
        ("INVALID_TASK_STATE", "invalidTaskState", 2),
        ("INVALID_HANDLE", "invalidHandle", 3),
        ("HANDLE_CLOSED", "handleClosed", 4),
        ("ALREADY_CLOSED", "alreadyClosed", 5),
        ("HANDLE_ID_EXHAUSTED", "handleIdExhausted", 6),
        ("INVALID_TRANSITION", "invalidTransition", 7),
        ("STORAGE_UNAVAILABLE", "storageUnavailable", 8),
    ],
}
# BindingError variants (no Ok: success returns a value, not an error).
ERROR_VARIANTS = [
    "InvalidArgument", "InvalidTaskState", "InvalidHandle",
    "HandleClosed", "AlreadyClosed", "HandleIdExhausted",
    "InvalidTransition", "StorageUnavailable",
]

TOKEN = re.compile(r"/\*|//|\"|'")


@functools.lru_cache(maxsize=None)
def strip_comments_and_strings(src):
    """Blank comments and string/char literals, preserving length and
    newlines so offsets still map to the original text."""
    out = list(src)

    def blank(start, end):
        for i in range(start, min(end, len(out))):
            if out[i] != "\n":
                out[i] = " "

    i = 0
    while True:
        m = TOKEN.search(src, i)
        if not m:
            break
        tok, start = m.group(), m.start()
        if tok == "/*":
            depth, j = 1, m.end()
            while depth and j < len(src):
                nxt_open = src.find("/*", j)
                nxt_close = src.find("*/", j)
                if nxt_close == -1:
                    j = len(src)
                    break
                if nxt_open != -1 and nxt_open < nxt_close:
                    depth += 1
                    j = nxt_open + 2
                else:
                    depth -= 1
                    j = nxt_close + 2
            blank(start, j)
            i = j
        elif tok == "//":
            end = src.find("\n", start)
            end = len(src) if end == -1 else end
            blank(start, end)
            i = end
        elif tok == '"':
            j = m.end()
            while j < len(src) and src[j] not in '"\n':
                j += 2 if src[j] == "\\" else 1
            j = min(j + 1, len(src))
            blank(start, j)
            i = j
        else:  # single quote: only a Kotlin char literal counts
            cm = re.match(r"'(?:\\.|[^'\\\n])'", src[start:])
            if cm:
                blank(start, start + cm.end())
                i = start + cm.end()
            else:
                i = m.end()
    return "".join(out)


def extract_block(src, decl_pattern):
    """Return (block_text, block_start) for the first declaration
    matching decl_pattern, brace-matched; (None, -1) if absent.
    src must already have comments/strings stripped."""
    m = re.search(decl_pattern, src)
    if not m:
        return None, -1
    brace = src.find("{", m.end())
    if brace == -1:
        return None, -1
    depth = 0
    for i in range(brace, len(src)):
        if src[i] == "{":
            depth += 1
        elif src[i] == "}":
            depth -= 1
            if depth == 0:
                # Include the declaration header: Kotlin record fields
                # live in the constructor parentheses before the brace.
                return src[m.start():i], m.start()
    return None, -1


# Each item: (lang, label, block_decl_pattern or None for whole file,
# item_pattern with a (?P<name>...) group around the declared name).
def build_items():
    items = []
    for lang in ("kotlin", "swift"):
        if lang == "kotlin":
            iface = r"public\s+interface\s+(?P<name>CoreHandleInterface)\b"
            klass = r"open\s+class\s+(?P<name>CoreHandle)\b"
            record = r"data\s+class\s+(?P<name>TaskSnapshot)\b"
            method = lambda n: r"fun\s+`?(?P<name>" + n + r")`?\s*\("
            field = lambda n, t: (r"var\s+`?(?P<name>" + n +
                                  r")`?\s*:\s*" + t + r"\b")
            enum_decl = lambda e: (r"enum\s+class\s+(?P<name>" + e + r")\b")
            variant = lambda n, v: (r"(?m)^[ \t]*(?P<name>" + n +
                                    r")\s*\(\s*" + str(v) + r"\s*\)\s*[,;]")
            err_decl = r"sealed\s+class\s+(?P<name>BindingException)\b"
            err_variant = lambda n: r"class\s+(?P<name>" + n + r")\s*\("
            names = {e: [(k, v) for k, _s, v in vs]
                     for e, vs in ENUMS.items()}
        else:
            iface = r"public\s+protocol\s+(?P<name>CoreHandleProtocol)\b"
            klass = r"open\s+class\s+(?P<name>CoreHandle)\b"
            record = r"public\s+struct\s+(?P<name>TaskSnapshot)\b"
            method = lambda n: r"func\s+(?P<name>" + n + r")\s*\("
            field = lambda n, t: (r"public\s+var\s+(?P<name>" + n +
                                  r")\s*:\s*" + t + r"\b")
            enum_decl = lambda e: (r"public\s+enum\s+(?P<name>" + e + r")\b")
            variant = lambda n, v: (r"(?m)^[ \t]*case\s+(?P<name>" + n +
                                    r")\s*=\s*" + str(v) + r"\b")
            err_decl = r"public\s+enum\s+(?P<name>BindingError)\b"
            err_variant = lambda n: (r"(?m)^[ \t]*case\s+(?P<name>" + n +
                                     r")[ \t]*$")
            names = {e: [(s, v) for _k, s, v in vs]
                     for e, vs in ENUMS.items()}
        items.append((lang, "CoreHandle interface/protocol", None, iface))
        items.append((lang, "CoreHandle class", None, klass))
        for n in METHODS:
            items.append((lang, "CoreHandle method " + n, iface, method(n)))
        items.append((lang, "TaskSnapshot record", None, record))
        for n, t in FIELDS:
            items.append((lang, "TaskSnapshot field " + n + ": " + t,
                          record, field(n, t)))
        for enum_name, variants in names.items():
            items.append((lang, "enum " + enum_name, None,
                          enum_decl(enum_name)))
            for n, v in variants:
                items.append((lang, enum_name + " variant " + n +
                              " = " + str(v), enum_decl(enum_name),
                              variant(n, v)))
        items.append((lang, "BindingError type", None, err_decl))
        for n in ERROR_VARIANTS:
            items.append((lang, "BindingError variant " + n, err_decl,
                          err_variant(n)))
    return items


ITEMS = build_items()


def load_sources(out_dir):
    sources = {}
    for lang, suffix in (("kotlin", ".kt"), ("swift", ".swift")):
        files = sorted((out_dir / lang).rglob("*" + suffix))
        sources[lang] = [(str(f), f.read_text(encoding="utf-8"))
                         for f in files]
    return sources


def find_item(sources, item):
    """Locate one item's declaration; return (file_index, match_start,
    match_end, name_start, name_end) in original-text offsets, or None."""
    lang, _label, block_decl, pattern = item
    for idx, (_path, text) in enumerate(sources[lang]):
        stripped = strip_comments_and_strings(text)
        if block_decl is None:
            haystack, offset = stripped, 0
        else:
            haystack, offset = extract_block(stripped, block_decl)
            if haystack is None:
                continue
        m = re.search(pattern, haystack)
        if m:
            return (idx, offset + m.start(), offset + m.end(),
                    offset + m.start("name"), offset + m.end("name"))
    return None


def check(sources, out_dir):
    failures = []
    for lang in ("kotlin", "swift"):
        if not sources[lang]:
            failures.append(lang + ": no generated sources found")
    for item in ITEMS:
        if find_item(sources, item) is None:
            failures.append(item[0] + ": MISSING declaration: " + item[1])
    # Package / module declarations.
    kotlin_all = "\n".join(strip_comments_and_strings(t)
                            for _p, t in sources["kotlin"])
    if not re.search(r"(?m)^package\s+com\.wherevercode\.bindings\s*$",
                     kotlin_all):
        failures.append("kotlin: MISSING declaration: "
                        "package com.wherevercode.bindings")
    modulemaps = sorted((out_dir / "swift").rglob("*.modulemap"))
    module_ok = any(
        re.search(r"(?m)^module\s+WhereverCodeBindingsFFI\b",
                  strip_comments_and_strings(
                      f.read_text(encoding="utf-8")))
        for f in modulemaps)
    if not module_ok:
        failures.append("swift: MISSING declaration: "
                        "module WhereverCodeBindingsFFI")
    return failures


def self_test(sources, out_dir):
    problems = []
    base = check(sources, out_dir)
    if base:
        return ["self-test positive control failed: " + "; ".join(base)]
    for item in ITEMS:
        lang, label = item[0], item[1]
        found = find_item(sources, item)
        if found is None:
            problems.append("self-test cannot locate " + lang + " " + label)
            continue
        idx, m_start, m_end, n_start, n_end = found
        original = sources[lang][idx][1]
        mutations = {
            # Renaming to a longer identifier must not count as present.
            "renamed-to-longer-identifier":
                original[:n_end] + "Xyz" + original[n_end:],
            # Surviving only inside a comment must not count as present.
            "comment-only":
                original[:m_start] + "/*" + original[m_start:m_end] +
                "*/" + original[m_end:],
        }
        for kind, mutated in mutations.items():
            trial = {k: list(v) for k, v in sources.items()}
            trial[lang][idx] = (trial[lang][idx][0], mutated)
            failures = check(trial, out_dir)
            if not any(label in f for f in failures):
                problems.append(
                    "self-test " + kind + " mutation of " + lang + " " +
                    label + " was not rejected (failures: " +
                    ("; ".join(failures) or "none") + ")")
    return problems


sources = load_sources(OUT)
failures = check(sources, OUT)
for failure in failures:
    print(failure, file=sys.stderr)
if failures:
    print("bindings consistency check FAILED", file=sys.stderr)
    sys.exit(1)
print("bindings consistency check passed: %d declarations verified "
      "in kotlin and swift" % len(ITEMS))

if SELF_TEST:
    problems = self_test(sources, OUT)
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        print("bindings consistency self-test FAILED", file=sys.stderr)
        sys.exit(1)
    print("bindings consistency self-test passed: every declaration "
          "rejected when renamed to a longer identifier and when "
          "reduced to a comment")
PYEOF
