1: # Third-party notices
2: 
3: The project source is licensed under Apache-2.0 (see the repository `LICENSE`).
4: 
5: ## Termux Node runtime
6: 
7: `android/tools/provision-node.sh` downloads these `aarch64` Termux packages and
8: includes their shared libraries in a generated APK. The binaries are not
9: committed in this source tree. Package versions were checked against the live
10: Termux package index; the downloaded archives' SHA-256 digests matched the
11: index.
12: 
13: | Package | Version pinned by script | License / notice |
14: |---|---:|---|
15: | Node.js LTS | 24.22.3 | MIT and bundled third-party notices: `termux/nodejs-lts_24.22.3-copyright.txt` |
16: | ICU | 79.1 | Unicode License v3: `termux/libicu-79.1-LICENSE.txt` |
17: | OpenSSL | 3.6.5 | Apache-2.0: `termux/Apache-2.0.txt`; package notice: `termux/openssl_3.6.5-copyright.txt` |
18: | c-ares | 1.34.9 | MIT: `termux/c-ares_1.34.9-copyright.txt` |
19: | SQLite | 3.54.1-1 | Public domain / CC0 dedication notice: `termux/Public-Domain.txt` |
20: | zlib | 1.4 | zlib license: `termux/zlib_1.4-copyright.txt` |
21: | libc++ | 30 | University of Illinois/NCSA Open Source License: `termux/NCSA.txt` |
22: 
23: The Termux package copyright entries for libc++ and SQLite are symlinks to the
24: Termux license collection; the target texts are included above. The ICU package
25: copyright entry in the inspected archive was a 404 placeholder, so its license
26: text is included from the matching upstream ICU 79.1 release tag.
27: 
28: ## shoes core (gateway B2)
29: 
30: `android/tools/provision-shoes.sh` downloads the pinned upstream
31: cfal/shoes v0.3.8 release asset
32: `shoes-aarch64-unknown-linux-musl.tar.gz` (SHA-256
33: `e394e1f447102935a286ab8616970f762a9cd53ee816033e0e151cb7788aca55`,
34: matching upstream `SHA256SUMS`), verifies it, and installs the
35: statically linked aarch64 binary as `jniLibs/arm64-v8a/libshoes.so`
36: in generated APKs. The binary is not committed in this source tree.
37: shoes is MIT licensed: `shoes-0.3.8/LICENSE`; upstream dependency
38: notices: `shoes-0.3.8/THIRD_PARTY_NOTICES.md` (the full licenses
39: bundle ships inside the upstream tarball and its presence is checked
40: by the provision script).
41: 
42: ## Gateway rule data (v2fly domain-list-community)

`GatewayRuleData.kt` embeds a subset (103 entries, `data/category-ads`
direct entries) extracted from v2fly/domain-list-community
(master@2bf8665122405d576138a21d3c7d98858850b3ef, checked 2026-12-24)
for the gateway ad-block rule set. The dataset is MIT licensed;
the full MIT license text is included at
`android/v2fly-domain-list-community-MIT.txt` and the source/version/
extraction manifest is pinned in `GatewayRuleData.kt`. The full
geosite dataset is not embedded (package-size decision pending).

## Android and Gradle dependencies
43: 
44: Dependency graphs were resolved using Gradle 8.2 and Temurin JDK 17 for
45: `releaseRuntimeClasspath`, `debugUnitTestRuntimeClasspath`, and the Gradle
46: `buildEnvironment`. No compile, test, or APK task was run. Artifact POM license
47: metadata was reviewed; where an artifact omitted a license label, its parent
48: POM was checked. Resolved Android/Gradle artifacts are not vendored in this
49: source tree.
50: 
51: License families and included applicable notices:
52: 
53: - AndroidX, Kotlin, kotlinx.coroutines, Google libraries, Android Gradle Plugin,
54:   Kotlin Gradle Plugin, and Apache Commons Compress: Apache-2.0 (full text in
55:   the repository `LICENSE`).
56: - Chaquopy Gradle plugin 15.0.1 (historical: no longer declared in the current
57:   Android build files since the native Hand server removed the Chaquopy
58:   dependency; notices retained for older builds): MIT
59:   (`android/Chaquopy-MIT.txt`). Its bundled
60:   CPython 3.11.6 and CA bundle notices are included as
61:   `android/CPython-3.11.6-PSF-License.txt` and
62:   `android/certifi-2023.11.17-ca-bundle-notice.txt`; the MPL-2.0 text is
63:   `android/MPL-2.0.txt`. The build plugin dependency graph was included in the
64:   `buildEnvironment` review.
65: - JSch 0.2.21 and its bundled JZlib/jBCrypt code: revised BSD, BSD, and ISC
66:   (`android/jsch-*.txt`).
67: - JUnit 4.13.2: EPL-1.0 (`android/JUnit-EPL-1.0.txt`).
68: - Robolectric 4.11.1 and Checker Framework annotations: MIT
69:   (`android/Robolectric-MIT.txt`).
70: - Bouncy Castle 1.76: Bouncy Castle license
71:   (`android/Bouncy-Castle-License.html`).
72: - ASM 9.6: BSD-3-Clause (`android/BSD-3-Clause.txt`).
73: - `javax.annotation-api` 1.3.2: CDDL-1.0 / GPL-2.0 with classpath exception
74:   (`android/javax.annotation-api-CDDL-GPL-1.3.2.txt`).
75: - ICU4J 73.2: Unicode/ICU license (the Unicode License v3 text is included as
76:   `termux/libicu-79.1-LICENSE.txt`).
77: - `org.json` 20240303: public domain.
78: - Guava 31.1-jre, AutoValue annotations 1.10.4, and listenablefuture 1.0 had no
79:   license label on their artifact POM; their parent POMs specify Apache-2.0.
80:   Hamcrest 1.3's parent POM specifies BSD.
81: 
82: Direct application dependency coordinates are declared in
83: `android/app/build.gradle.kts`; plugin coordinates are in
84: `android/build.gradle.kts` and `android/settings.gradle.kts`. The dependency
85: reports and downloaded package artifacts used for this review are kept outside
86: the repository in the audit evidence directory.
87: 
88: Additional direct dependencies declared in `android/app/build.gradle.kts` /
89: `android/build.gradle.kts` (checked 2026-12-19 against main
90: `fa67cd826278e5ea28e11ad2172ca6c041535d15`):
91: 
92: - ZXing core 3.5.3 (`com.google.zxing:core`, QR pairing scan): Apache-2.0
93:   (full text in the repository `LICENSE`).
94: - Mozilla Rhino 1.8.1 (`org.mozilla:rhino`, **test-only**
95:   `testImplementation`, not packaged in the APK): MPL-2.0
96:   (`android/MPL-2.0.txt`).
97: - KSP Gradle plugin (`com.google.devtools.ksp`): Apache-2.0.
98: 
99: ## iOS dependencies
100: 
101: `ios/Package.swift` declares no external Swift Package dependencies; the app
102: links only the system `sqlite3` library. There are no third-party iOS
103: components to notice at this revision.
104: 
105: ## Server dependencies
106: 
107: The `server/` Python code ships without a `requirements.txt`/`pyproject.toml`
108: and uses the Python standard library; no third-party server dependency was
109: found in the 2026-12-19 spot check (common web/HTTP client libraries absent).
110: A full import audit was not run; see
111: `docs/compliance-checklist-20261219.md`.