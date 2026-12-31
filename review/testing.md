# Test coverage and verification

[Review overview](README.md) · [Reviewed tree](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The [core test directory](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core) contains eight `*Test.kt` files and a separately gated [LivePeer](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/LivePeer.kt#L30-L35) fixture. The Python suite uses a loopback HTTP server. The table distinguishes executed checks from source inspection.

| Check | Result and limits |
| --- | --- |
| Repository inventory | Matched all 30 submodule paths to pinned Git entries. Parsed 699 XML files, both TOML files and the Cargo lockfile. This checks structure only. |
| Gateway unit tests | All five passed with Python 3.12.14, slixmpp 1.10.0, aiohttp 3.14.5, http-ece 1.2.1 and cryptography 51.0.1. Ran `python3 -B -S -m unittest -v test_gateway` in a separate network namespace with loopback and an isolated module path. |
| Gateway protocol checks | Simulated discovery, successful publish and refusal at the IQ handler. A loopback burst with a later 410 reproduced ARC-03. A fixed-clock experiment with mocked HTTP counted the map operations in PERF-03. |
| Native helper | Compiled only the blur helper from `app/jni/image.c` lines 95–188 with GCC and LeakSanitizer, outside the app. QLT-05 records scope and results. |
| Database model | Used SQLite 3.53.1 to compare the global order and path checks with and without trial indexes. Replayed a no-match scan with media lookups. See PERF-01 and PERF-02. |
| Android API contracts | Compared the unguarded startup and service calls with Android’s official API introduction levels. No emulator or device run. |
| Android, JVM and native builds | Unrun. The environment had a Java 21 runtime. The project requests [a Java 25 toolchain](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/buildSrc/src/main/kotlin/java-toolchain-convention.gradle.kts#L1-L6), plus [SDK, NDK, CMake and Rust versions](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/version.properties#L18-L32). The required compiler, Android tools, CMake and Rust were unavailable on PATH. The core test tasks require a host JNI build. |
| External integration | No live XMPP peer, push distributor, Android account, signed package or external submodule build was used. The optional test checkout was absent. |

The executed probes used local fixtures and isolated temporary builds. No test harness or change to production code is included in this review. No line-coverage percentage was measured.

<a id="tst-01"></a>

## TST-01 — An ordinary checkout lacks app-level startup and service tests

**Severity** Medium · **Confidence** High

Core tests can exercise account push state while missing failures in actual application startup, service scheduling, boot handling and Android API availability.

**Evidence**

Gradle registers the optional test projects only when `tests/.git` exists. The app's test plugin and dependencies use the same condition. The tree has no tracked `tests/`, `app/src/test/` or `app/src/androidTest/` suite and no matching test submodule. The account suite selects SDK 34 with the manifest disabled and directly drives core push state.

**Recommended solution**

Keep a small app smoke suite in the main repository independent of optional benchmarks. Exercise the real manifest, application class and service with local fakes for network dependencies.

**Regression check**

From a clean checkout with no optional test tree, verify test discovery and run cold start, no-account service start, wake-up scheduling and push registration changes across the supported API boundaries.

**Source**

[settings.gradle.kts L47–55](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/settings.gradle.kts#L47-L55) · [app/build.gradle.kts L1006–1009](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L1006-L1009) · [app/build.gradle.kts L1221–1225](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L1221-L1225) · [AccountTest.kt L16–20](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L16-L20) · [AccountTest.kt L406–423](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L406-L423) · [BaseApplication.kt L37–59](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/BaseApplication.kt#L37-L59) · [app/src/main/AndroidManifest.xml L152–159](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/AndroidManifest.xml#L152-L159) · [app/src/main/AndroidManifest.xml L181–189](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/AndroidManifest.xml#L181-L189)

<a id="tst-02"></a>

## TST-02 — Gateway tests stop at the sender boundary

**Severity** Low · **Confidence** High

The suite can pass even if component discovery or IQ response construction breaks. A working HTTP sender alone does not establish that the XMPP server can use the component.

**Evidence**

The five tests exercise the sender, parsing, loopback delivery and resolver. The suite never creates `Gateway` or invokes its IQ handling methods. Separate review probes exercised the handler with a fake sender and captured outgoing IQs, but these checks are absent from the tracked suite.

**Recommended solution**

Add a component fixture that records outgoing stanzas and uses a fake sender. Assert discovery identity, advertised features, reply addresses, request ID preservation and the distinction between temporary and permanent refusals.

**Regression check**

Run the fixture offline with successful discovery and publish, an unknown request and a rejected publication. Require exactly one correctly addressed result or error per request.

**Source**

[push-gateway/test_gateway.py L7–23](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/test_gateway.py#L7-L23) · [push-gateway/test_gateway.py L37–65](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/test_gateway.py#L37-L65) · [push-gateway/gateway.py L113–140](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L113-L140)

## Regression priorities

| First checks | Failure to inject | Expected result |
| --- | --- | --- |
| BUG-01 and BUG-02 | Notification reply and explicit chat override, then a cold restart | Saved draft remains and the override still controls notification content. |
| BUG-03 and BUG-04 | Early Android startup and a failed local save after authentication | The service starts on supported devices and sign-in finishes exactly once. |
| ARC-01 and ARC-02 | Interrupt first sync or omit a final archive response | A restart recovers the full page and partial results are released on timeout. |
| BUG-05 to BUG-08 | Media replies, repeated search pages, mixed authors and a rejected room removal | Stored and transmitted replies agree, results are complete and leaving survives reconnect. |
| QLT-01 to QLT-03 | Dirty disposable checkout and hosts with differing native tools | No implicit changes to working files, stable compiler selection and loadable host libraries. |
