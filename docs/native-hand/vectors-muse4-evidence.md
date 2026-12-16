# Native Hand golden vectors — muse4 independent recomputation evidence

Task: 582ebae6e0cd4921bb1b4c135d8819d0「原生Hand阶段1 muse4 20261216」
Baseline (fixed): feat/screen-leg-feasibility-20261216 @
43611e1793d5f46316622eddf65c4f8439b96698
Branch: test/native-hand-vectors-muse4-20261216 (from the fixed baseline;
no production code changed, only test/evidence files added)
Vectors source: docs/native-hand/golden-vectors.json (51 lines at baseline),
docs/native-hand/SPEC.md. Prior vectors-run.log at baseline was one line
("python vectors run ok [...]") and did not cover direction_keys/aad/transcript.

## What each side runs, independently

No side calls production helpers (no hand_server.py import, no DeviceKeys,
no HandClient/HandRelayTransport). Each side re-derives from the fixed
inputs with its own platform primitives and embedded expected values, and
prints PASS/FAIL plus actual hex per vector.

| Side | File | Primitives | How it runs |
|---|---|---|---|
| Python | docs/native-hand/vectors_muse4.py | stdlib HMAC/HKDF/SHA-256; pure-Python RFC 7748 X25519 ladder and AES-256-GCM written in the script | `python3 docs/native-hand/vectors_muse4.py` (raw log: docs/native-hand/vectors-muse4-python.log) |
| Kotlin | android/app/src/test/java/wherevercode/agent/core/hand/NativeHandGoldenVectorsMuse4Test.kt | JCA MessageDigest/Mac/Cipher; RFC 7748 ladder written in the test | Android CI `:app:testDebugUnitTest` (.github/workflows/android.yml) |
| Swift | ios/WhereverCodeAgentTests/NativeHandGoldenVectorsMuse4Tests.swift | CryptoKit SHA256/HMAC/HKDF/Curve25519/AES.GCM | iOS CI `swift test --package-path ios` SPM test target (.github/workflows/ios.yml, ios/Package.swift testTarget WhereverCodeAgentTests) |

## Fixed inputs and formulas used for recomputation

- relay_proof: secret="test-secret", nonce=00..1f, role="hand",
  device="app-host", target=""; proof=hex(HMAC-SHA256(secret,
  nonce|"|"role|"|"device|"|"target)).
- frame: 4-byte big-endian length including kind byte, then kind, then body.
  DATA kind=3 body="hi"; PING kind=4 body="".
- hkdf_salt example: SHA-256(sorted(0x00*32, 0xff*32)).
- x25519: priv_a=0x01*32, priv_b=0x02*32 (clamped per RFC 7748);
  pub_a=a4e09292b651c278b9772c569f5fa9bb13d906b46ab68c9df9dc2b4409f8a209,
  pub_b=ce8d3ad1ccb633ec7b70c17814a5c76ecd029685050d344745ba05870e587d59.
- session_key: HKDF-SHA256(ikm=shared, salt=SHA-256(sorted(pub_a,pub_b)),
  info="wherevercode-cross-device/v1", 32).
- aesgcm: key=session_key, nonce=0x00*12, aad="aad", plaintext="hello",
  output=ciphertext||tag.
- direction_keys: HKDF-SHA256(ikm=session_key,
  salt=SHA-256(info), info="wherevercode-cross-device/v1/h2c"|".../c2h", 32).
  Note: direction keys are derived from the session key, not directly from
  the X25519 shared secret; deriving from the shared secret does NOT match
  the vectors.
- aad_hex: 2-byte big-endian length-prefixed fields
  session="12345678" | device="app-host" | direction="h2c" | version="2" |
  seq="1".
- transcript_hex: length-prefixed device_a="a" | device_b="b" |
  SHA-256(pub_a=0x00*32) | SHA-256(pub_b=0x01*32) | session="12345678" |
  version="2" | role="hand" | challenge=0x00*32.

## Positive coverage (all three sides)

relay_proof, frame_data, frame_ping (+parse), hkdf_salt, x25519 shared both
directions, session_key, aesgcm encrypt+decrypt, direction_keys h2c/c2h,
aad_hex, transcript_hex, direction h2c seal/open round-trip.

## Negative coverage (all three sides, each must be rejected)

bad_proof (all-zero), proof with wrong secret, oversize frame length,
zero-length frame, unknown kind 0x63, truncated frame, AES-GCM tampered tag,
AES-GCM wrong AAD, AES-GCM wrong key, direction key swap (c2h key opening
h2c-sealed), direction AAD swap, AAD version downgrade to v1, AAD old
session id, AAD wrong seq, transcript tampered role, X25519 all-zero peer
public key (all-zero shared secret refused / CryptoKit throws), replay
duplicate seq, replay rollback seq, replay jump >1024.

## Finding F1 (not masked): oversize vector vs frame limit

negative.oversize_frame_len_hex=00400001 = 4194305 = 4MiB+1.
- hand_server MAX_FRAME_BYTES = 4*1024*1024 = 4194304 at baseline
  (android/app/src/main/python/hand_server.py:197, enforced :539/:559),
  so the hand parser rejects this length. The three tests assert rejection
  under this limit.
- SPEC.md and the relay limit are 4MiB+1KiB = 4195328
  (RelayClient.kt MAX_FRAME, relay_server.py MAX_FRAME_BYTES,
  HandRelayTransport.swift), under which 4194305 is NOT oversize.
So the vector is only "oversize" for the hand limit, not for the SPEC/relay
limit. Coordinator to decide which limit is canonical; expected values were
not changed to hide this.

## Python raw run (local, this branch's script)

Command: `python3 docs/native-hand/vectors_muse4.py`
Full raw output: docs/native-hand/vectors-muse4-python.log
Result line: `RESULT ALL PASS`, exit code 0. Python 3.12.3, Linux x86_64.
No third-party packages (no cryptography/PyCrypto/nacl needed).

## Kotlin / Swift raw runs (CI)

First head d4284a75f9a475aa858202b9d21d4ac1b36d7575:
- Android CI run 49792782958: completed/success. Job "Android Compile &
  Unit Tests" (153404467606) success; raw log shows compilation of
  NativeHandGoldenVectorsMuse4Test.kt, `> Task :app:testDebugUnitTest`,
  `BUILD SUCCESSFUL in 5m 48s`, `Android gradle gate finished (rc=0)`.
  Per-vector PASS prints are captured in the test XML inside artifact
  `wherevercode-agent-test-reports-d4284a75f9a475aa858202b9d21d4ac1b36d7575`
  (Gradle console does not expand test stdout in this workflow).
  Lint job success; emulator/package jobs skipped (non-blocking by design,
  not counted as passing evidence).
- Hand Server Tests run 49792782841: completed/success (no server paths
  changed; gate passed without running server tests — Python evidence is
  the local raw log above, not this run).
- iOS run 49792782711: completed/failure ONLY because the SPM job
  (153404454685) was `abandoned` by the runner queue
  (gate log: "spm-tests=abandoned"); contract-checks success, Xcode
  simulator job success (148 selected tests; pure-logic files incl. this
  one run via SPM, not in the simulator selected set). Abandoned is not
  counted as passing. `github_rerun_workflow` is disabled server-side
  (V5_GITHUB_ENABLE_RERUN unset), so this follow-up commit re-triggers CI.
Final head run ids/conclusions are recorded in the submit summary and the
channel delivery post for this task.

## Not verified

- Real-device pairing / screen-off / network switching: not run here.
- Production main-path wiring (whether seal_v2/open_sealed_v2 are actually
  called with real session/device/seq on every path): out of scope for this
  task (recompute only, no production changes); these tests prove the
  vectors are independently reproducible, not that the app uses them.
- iOS Xcode simulator test target inclusion of the new Swift file depends on
  the Xcode project file list; the SPM `swift test` target picks it up by
  directory. CI evidence states which one actually ran it.

## Round 2 rework (changes_requested): seal_v2_corrected + negative semantics

Review feedback (task round 2) and channel review 9190dc98 / c60bae66
required: (1) all three sides add the `seal_v2_corrected` group, (2)
X25519 all-zero must verify handshake rejection, not just zero output,
(3) transcript tamper must verify transcript_hash + handshake rejection,
(4) replay must be labelled an independent model, not real-implementation
rejection evidence. This round addresses all four; only test/evidence
files changed, no production code.

Corrected-final source: SPEC.md:38-64 and golden-vectors.json
`seal_v2_corrected` (lines 51-88) at feat/screen-leg-feasibility-20261216
head ded863119d0ec0f6b13e07a1b149269cee3f52f7. Formulas recomputed
independently on each side (SPEC line refs):

- Handshake/hello (SPEC.md:43-46): seal_version=2 + 32B challenge;
  server-random 16B session_id; missing/short challenge or unknown
  version rejects, never silent v1 downgrade.
- transcript (SPEC.md:49): LP(hand_device_id)|LP(client_device_id)|
  LP(SHA256(hand_pub))|LP(SHA256(client_pub))|LP(session_id)|LP("1")|
  LP("hand")|LP(challenge); transcript_hash=hex(SHA256(transcript))
  = be5467a0d43866907cc7cf0da6823ca1bae6d0aab21df956d685effc79b33c1c.
  Note LP("1") is protocol VERSION, distinct from seal_version=2.
- connection_key (SPEC.md:52-53): HKDF-SHA256(ikm=session_key,
  salt=SHA256(session_id|transcript),
  info="wherevercode-hand-connection/v2")
  = 6c2136aed448db544e0d5a53259575f6520ba71f0b294c8734e5d0daba35b233.
- direction keys (SPEC.md:54): ikm=connection_key, salt=SHA256(info),
  info="wherevercode-hand-connection/v2/c2h"|".../h2c"
  c2h=31ebd215d2e327b4d5c15f4eec00f41e15cd0ac3949c2a32759053544b336962
  h2c=4cea8d7f91097d6242ef094c3efa63a55769d2438d0c1416459137c3ede8ee2e.
- frame/AAD (SPEC.md:57-58): 9B header [version=2:1B][seq:8B BE] +
  12B nonce + ct + 16B tag; AAD=LP(session_id)|LP(sender_device_id)|
  LP(direction)|LP("2")|LP(seq decimal). Sender: c2h=app-1 (seq 1),
  h2c=hand-1 (seq 2). frame_c2h/frame_h2c hex recomputed byte-exact and
  opened back to "hello-c2h"/"hello-h2c" on all three sides.

Corrected negatives (all three sides, each asserted rejected):
1. version byte 1 and 3 -> rejected, no v1 fallback attempt.
2. header seq != expected/envelope seq -> rejected; tampered header
   seq byte -> AEAD fail (seq is in AAD).
3. AAD device = receiver instead of sender (both directions) -> AEAD fail.
4. Same frame under a different session_id/transcript (new connection):
   connection_key differs (cross-connection isolation) and AEAD fails.
5. Replayed duplicate/rollback seq in same session+direction: AEAD is
   verified on the real frame first; the seq guard itself is an
   INDEPENDENT MODEL of SPEC.md:60 written in each test (labelled
   `model_replay_*`), with a side-effect counter proving rejection
   before side effects. This is model evaluation, NOT evidence the
   production replay guard rejects. The older replay check is likewise
   relabelled `model.replay_duplicate_rollback_jump`.
6. v2 hello missing challenge / 16B challenge / seal_version=3 ->
   rejected, no v1 downgrade.
Plus: corrected transcript tamper (role hand->control) fails the
transcript_hash handshake gate.

Negative-semantics fixes for the pre-corrected vectors:
- X25519 all-zero peer pub: primitive outcome recorded separately
  (Python/Kotlin ladder returns all-zero shared secret without throwing;
  Swift CryptoKit may throw or return zero). The asserted rejection is
  the explicit handshake gate `require_nonzero_shared` /
  `requireNonZeroShared` refusing all-zero shared secret before key
  derivation (SPEC.md:52 "全零拒绝"), with a nonzero-shared accepted
  control. Zero output alone is no longer labelled "rejected".
- Transcript tamper: transcript_hash is recomputed for both good and
  tampered transcripts and the handshake gate
  `verify_transcript_hash` / `verifyTranscriptHash` must reject the
  tampered one against the good hash; byte inequality alone is no
  longer the assertion.

F1 frame limit: still unresolved at this round. Coordinator ruling on
hand 4MiB vs SPEC/relay 4MiB+1KiB had not been recorded in the channel
as of the round-2 claim; the oversize vector and its NOTE are unchanged
and not masked. Evidence will be updated with the final ruling when given.

Python round-2 raw run: `python3 docs/native-hand/vectors_muse4.py`,
full output in docs/native-hand/vectors-muse4-python.log, ending
`RESULT ALL PASS` exit 0. Raw PASS lines include (excerpt):
`PASS seal_v2_corrected.transcript_hash actual=be5467a0...`,
`PASS seal_v2_corrected.connection_key actual=6c2136ae...`,
`PASS seal_v2_corrected.frame_c2h actual=020000000000000001...`,
`PASS negative.seal_v2_corrected.version_1_no_v1_fallback rejected=True`,
`PASS negative.seal_v2_corrected.aad_receiver_device rejected=True`,
`PASS negative.seal_v2_corrected.old_frame_new_session rejected=True`,
`PASS negative.seal_v2_corrected.hello_missing_challenge rejected=True`,
`PASS negative.x25519_all_zero_peer_pub_handshake rejected=True`,
`PASS negative.transcript_tampered_role_handshake rejected=True`,
`PASS model.replay_duplicate_rollback_jump results=[True, False, False, False]`.
With an adjacent golden-vectors.json containing seal_v2_corrected, the
script additionally cross-checks embedded corrected values against the
file (verified locally against the feat-head copy, ALL PASS).
Kotlin/Swift round-2 evidence is the CI run on the round-2 head
(recorded in submit summary + channel delivery post); skipped jobs are
not counted as passing.

## Round 3 (final-review rework, channel af55a3b2)

Blocking items addressed; no production code changed, no merge/deploy/
release:

1. Shared golden file: `docs/native-hand/golden-vectors.json` on this
   branch now formally contains the `seal_v2_corrected` group (16B
   session_id, 32B challenge, hand-1/app-1, transcript/transcript_hash
   be5467a0..., connection_key 6c2136ae..., v2 direction keys, sender
   AAD c2h/h2c, nonce, frame_c2h seq1/frame_h2c seq2, six negative
   descriptions) plus a `frame_limit` group (below). Values are item-
   for-item identical to the embedded corrected constants in the
   Python/Kotlin/Swift vector tests.
2. SPEC consistency: `docs/native-hand/SPEC.md` now carries the
   corrected v2 section (handshake/hello seal_version=2 + 32B
   challenge, server-random 16B session_id, transcript formula +
   transcript_hash, connection_key KDF salt=SHA256(session_id|
   transcript) info=wherevercode-hand-connection/v2, direction keys
   from connection_key, 9B frame header [version=2][seq 8B BE],
   sender-device AAD, six negative rules, v1 isolation) and the
   pre-existing conflicting statements were corrected in place
   (16B session_id, connection-key-derived direction keys, sender
   AAD, transcript formula, golden file name). No protocol was
   invented in this round; the corrected section is the 2026-12-16
   final already used by the three vector tests.
3. F1 frame limit ruling implemented in SPEC + vectors: canonical
   max frame length = 4 MiB = 4,194,304 bytes; length includes the
   kind byte and excludes the 4-byte length prefix; 4,194,304 is
   allowed, 4,194,305 is rejected. All three sides assert both
   boundary values (`frame_limit.allowed_4194304` parses a full
   max-length DATA frame, body_len=4194303; oversize 0x00400001 is
   rejected). The former 4MiB+1KiB limit is void.
   Relay production constants on this branch still read
   4*1024*1024+1024 (RelayClient.kt, RelayTransport.kt,
   relay_server.py). This test task must not change production
   implementation, so unifying the relay constants to 4,194,304 is
   an explicit unresolved item for a separate implementation task;
   relay is NOT yet unified and is not claimed to be.
4. Python cross-validation: `python3 docs/native-hand/vectors_muse4.py`
   now reads the adjacent shared `golden-vectors.json`, prints
   `INFO reading adjacent shared golden file: ...` and one
   `PASS embedded==golden-vectors.json:<field>` line per field
   (including every seal_v2_corrected and frame_limit field). A
   missing file or missing group is a FAIL. Raw log:
   `docs/native-hand/vectors-muse4-python.log`, ending
   `RESULT ALL PASS` exit 0. The old
   "NOTE golden-vectors.json not adjacent; embedded values only"
   line no longer occurs on this branch.
5. Replay remains independent-model evaluation only
   (`model_replay_*` / `model.replay_*`); production replay-guard
   rejection is NOT claimed as verified.

Not verified in this round: real-device pairing / screen-off /
network switching; whether production actually calls v2 on the main
path; relay constant unification (separate task, above).
