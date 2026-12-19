# Contributing

Thank you for your interest in wherevercode-agent. Small, focused
contributions are welcome: a reproducible bug report, a documentation fix,
a test, or a narrowly scoped code change are all useful. You do not need a
real device or a paid service to get started.

## Scope

This repository contains the independent WhereverCode Agent app (Android,
iOS, and the self-hostable server in `server/`) and its directly related
components. The older `wherevercode` platform is a separate project. Do not
introduce a runtime dependency on that platform or change it as part of a
contribution here; the app must remain independently usable.

Before starting larger work, open or comment on an issue so the scope can be
agreed first:
<https://github.com/huaerdaidai-gif/wherevercode-agent/issues>

For questions and support, see [SUPPORT.md](SUPPORT.md). For security
vulnerabilities, follow [SECURITY.md](SECURITY.md) — do not post exploit
details, credentials, or tokens in a public issue or pull request.

## Local development environment

You only need the toolchain for the area you touch.

| Area | Requirements |
| --- | --- |
| Android (`android/`) | JDK 17, Android SDK platform 34, Gradle 8.0 on your `PATH` (CI installs Gradle 8.0 via `gradle/actions/setup-gradle`, not a wrapper); set `JAVA_HOME` and `ANDROID_HOME`. Building the app needs no Python or Chaquopy. Running the full JVM unit-test suite (which includes Hand end-to-end tests) additionally needs Python 3.11 with the `cryptography` package, matching CI. See [android/README.md](android/README.md). |
| iOS (`ios/`) | macOS with Xcode (iOS 17 SDK or newer). See [ios/README.md](ios/README.md). |
| Server (`server/`) | Python 3.12 (as used by CI) and the `cryptography` package for the test suite. See [server/README.md](server/README.md). |
| Docs only | Any text editor. No build toolchain required. |

Fork the repository (or create a branch if you have write access), then:

```sh
git clone https://github.com/<your-fork>/wherevercode-agent.git
cd wherevercode-agent
git checkout -b fix/short-description   # or feat/…, docs/…, chore/…
```

Work on your branch, never directly on `main`. Keep each branch to one
topic; avoid unrelated refactoring or UI redesigns in the same change.

## Build and test commands

Run the checks for the area you changed and record the exact commands and
results in your pull request. Commands below mirror CI
(`.github/workflows/`); if they ever disagree, CI is the source of truth.

Android:

```sh
./scripts/build-android-p0.sh                      # debug build
gradle -p android :app:testDebugUnitTest           # JVM unit tests
gradle -p android :app:lintDebug                   # lint (non-blocking in CI)
```

iOS:

```sh
swift test --package-path ios                      # pure-logic tests, no simulator
xcodebuild test -project ios/WhereverCodeAgent.xcodeproj \
  -scheme WhereverCodeAgent \
  -destination 'platform=iOS Simulator,name=iPhone 16' \
  CODE_SIGNING_ALLOWED=NO                          # adjust simulator name if needed
```

Server:

```sh
python -m pip install --only-binary=:all: 'cryptography>=41,<47'
python -m unittest server.test_hand_server server.test_hand_server_copies \
  server.test_hand_device_control server.test_hand_nat \
  server.test_coverage_gate server.test_acp_client server.test_relay_tcp \
  server.test_hand_relay_autoconfig -v
python3 scripts/package_hand.py --check
(cd server && python -m unittest test_unified_web_seat -v)
```

Docs-only changes need no code tests, but check that every link you add or
touch points at a real file or page, and say so in the pull request.

## Evidence: say what you actually verified

Every pull request must state:

- the exact branch name and the full 40-character commit SHA;
- the files changed and why;
- each test/build command you ran and its result (pass, fail, or not run);
- a **NOT_RUN** list: anything relevant you did not run, such as
  real-device testing, a platform you have no toolchain for, or a manual
  check you skipped.

Be precise about the level of verification:

- **CI green is not real-device verification.** A passing build or unit
  test does not prove a feature works on a physical Android or iOS device.
  If you did test on a device, name the device model, OS version, and app
  build; if you did not, write `NOT_RUN` instead of implying coverage.
- Distinguish source-code presence, tests passing, and real-device
  verification, and label capabilities honestly as verified, experimental,
  or unsupported. Do not describe an unverified feature or integration as
  working.
- For Agent execution changes, distinguish a tool call that was requested
  from one that actually completed.

## Pull requests and review

- Use the pull request template; link the issue it addresses.
- Keep the diff reviewable: one topic, no drive-by reformatting.
- Follow the style of the surrounding code and add or update tests for
  behavior changes where practical.
- Preserve permission checks, cancellation, write guards, task ownership,
  user control over pause/stop/approvals, and secret handling.
- A maintainer reviews and merges. **Do not merge, release, publish
  packages, deploy, change repository visibility, rotate secrets, or alter
  signing without explicit maintainer approval** — even if you have the
  technical access to do so. Do not force-push or rewrite shared history.
- If review asks for changes, push new commits to the same branch and note
  the new full commit SHA and re-run results.

## Safety rules

- Never include credentials, tokens, signing keys, keystores, real user
  data, private conversations, or private infrastructure details in code,
  tests, issues, or pull requests. Use clearly fake placeholders such as
  `example.invalid` in tests and examples.
- If you add a third-party dependency, check its license compatibility and
  update the notices under [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES/README.md)
  as needed.

## License

This repository is licensed under the Apache License, Version 2.0. See
[LICENSE](LICENSE). Contributions are submitted under the repository's
license unless explicitly agreed otherwise.
