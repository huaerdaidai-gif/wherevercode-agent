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
