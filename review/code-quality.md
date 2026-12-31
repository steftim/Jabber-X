# Code quality and dependency management

[Review overview](README.md) · [Reviewed tree](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The release helper, native build and application resource lifetimes have different owners. Each recommendation identifies the operation that should own validation or cleanup. The current branch and call-feature settings are reflected in the severity ratings.

<a id="qlt-01"></a>

## QLT-01 — The version helper can discard tracked work on the current branch

**Severity** High · **Confidence** High

Running the helper in a developer checkout can move the checked-out branch to another branch’s commit and erase staged or unstaged tracked edits, even if the requested version file is invalid.

**Evidence**

The documented clone checks out `jabberx`. The helper fetches `origin` and immediately invokes a hard reset to `origin/main` before checking the file. It never switches to a dedicated branch or checks the working tree, then attempts a commit and push. Both upstream branch names were present during review. This conclusion comes from inspecting the script. The destructive command was never run.

**Recommended solution**

Remove the implicit reset. Validate the property, file, intended branch and clean state first. Use a disposable checkout for automated releases and make publication an explicit operation.

**Regression check**

In a disposable test repository, simulate a modified tracked file and an invalid version path. Assert the helper refuses safely and leaves the branch, file contents, index and remotes unchanged.

**Source**

[scripts/version_bump.sh L4–10](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/scripts/version_bump.sh#L4-L10) · [scripts/version_bump.sh L31–40](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/scripts/version_bump.sh#L31-L40) · [README.md L50–53](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/README.md#L50-L53)

<a id="qlt-02"></a>

## QLT-02 — The core native build can use a different toolchain than the project pins

**Severity** Medium · **Confidence** High

The same sources and Cargo lockfile can select different compilers on two machines. Setting a conventional NDK root can also result in a missing linker.

**Evidence**

The task declares sources and ABIs as inputs and passes the SDK and output directory. The shell script takes the last installed NDK path from a glob and invokes `cargo` and `rustc` from PATH. With `ANDROID_NDK_ROOT` already pointing at a version directory the glob still expects another directory before `toolchains`. An empty match is tolerated, producing a linker path rooted at `/`. The tlottie task already models a Rust installation and version.

**Recommended solution**

Pass the selected NDK toolchain and Rust binaries explicitly. Check paths before spawning parallel jobs and include toolchain versions and the host target in Gradle inputs.

**Regression check**

Resolve the build with two NDK versions and an intentionally different default Rust. Check the actual compiler paths, then change a pin and verify the task reruns.

**Source**

[version.properties L18–28](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/version.properties#L18-L28) · [BuildPqTask.kt L16–29](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/buildSrc/src/main/kotlin/tgx/gradle/task/BuildPqTask.kt#L16-L29) · [xmpp-core/pq/build.sh L4–24](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/pq/build.sh#L4-L24) · [BuildTlottieTask.kt L32–36](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/buildSrc/src/main/kotlin/tgx/gradle/task/BuildTlottieTask.kt#L32-L36) · [BuildTlottieTask.kt L55–60](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/buildSrc/src/main/kotlin/tgx/gradle/task/BuildTlottieTask.kt#L55-L60)

<a id="qlt-03"></a>

## QLT-03 — Host tests assume the Linux shared library filename

**Severity** Medium · **Confidence** High

On a native macOS or Windows Rust host the copy step can fail before any core JVM tests start, including tests that do not call JNI.

**Evidence**

The script detects the host target but copies only `libjabberx_pq.so`. A Rust `cdylib` normally produces `libjabberx_pq.dylib` on macOS or `jabberx_pq.dll` on Windows. Every Gradle `Test` task in `xmpp-core` depends on the host build and supplies the hard-coded Linux path to `System.load`.

**Recommended solution**

Read the host artifact name from Cargo’s build output or map it by host platform. Pass the resolved absolute path to the test process. Separate native integration tests so pure JVM tests can run independently.

**Regression check**

Build and load the host library on Linux, macOS and Windows. Run a pure formatting test without a native build and a separate JNI smoke test with the host artifact.

**Source**

[README.md L21–27](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/README.md#L21-L27) · [README.md L38–48](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/README.md#L38-L48) · [xmpp-core/build.gradle.kts L61–66](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/build.gradle.kts#L61-L66) · [xmpp-core/build.gradle.kts L74](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/build.gradle.kts#L74) · [xmpp-core/pq/Cargo.toml L9–11](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/pq/Cargo.toml#L9-L11) · [xmpp-core/pq/build.sh L14](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/pq/build.sh#L14) · [xmpp-core/pq/build.sh L24–26](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/pq/build.sh#L24-L26) · [PqNative.kt L12–19](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/PqNative.kt#L12-L19)

<a id="qlt-04"></a>

## QLT-04 — Voice waveform generation leaves native allocations behind

**Severity** Low · **Confidence** High

Repeated recording saves leave a small allocation behind each time. The file-based fallback also has incomplete cleanup on an early return.

**Evidence**

`Recorder.getWaveform` calls `getWaveform2`. On successful Java array allocation, the function allocates `bitstreamLength + 4` bytes, copies the first `bitstreamLength` bytes with `SetByteArrayRegion` and frees only `samples`. For 100 bars that buffer is 67 bytes. In `getWaveform`, an opened Opus file with a nonpositive sample count returns before `op_free`. The successful path releases Java array elements with `JNI_COMMIT`, which can also require a final release when JNI made a copy.

**Recommended solution**

Use a fixed-size local output buffer, a common cleanup path for the Opus handle and release mode zero for the final Java array release. Keep ownership local to each call.

**Regression check**

Repeat waveform generation under a native allocation tracker and feed a zero-duration fixture to the fallback. Check stable outstanding buffers and file handles.

**Source**

[Recorder.java L274–282](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/helper/Recorder.java#L274-L282) · [Recorder.java L394–396](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/helper/Recorder.java#L394-L396) · [app/jni/voice.c L885–899](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/voice.c#L885-L899) · [app/jni/voice.c L947–961](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/voice.c#L947-L961) · [app/jni/voice.c L967–1022](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/voice.c#L967-L1022)

<a id="qlt-05"></a>

## QLT-05 — The large-radius blur helper leaks its entire scratch buffer

**Severity** Low · **Confidence** High

Each qualifying `fastBlurMore` call retains eight bytes per pixel. The only explicit full-avatar opt-in found was in the call UI, and calls are disabled in this snapshot. The allocation defect is reproducible independently of that UI.

**Evidence**

The function allocates `rgb` and returns at line 188 without releasing it. Its smaller-radius counterpart frees its buffer. An isolated GCC harness using the unmodified helper ran ten 160 × 160 RGBA blurs with stride 640 and radius 7. LeakSanitizer attributed 2,048,000 bytes in ten allocations to that function with stack and register roots disabled. This measures the helper, not current Android memory usage.

**Recommended solution**

Free the buffer at the end of the large-radius path or share a scoped scratch allocation between the two blur implementations.

**Regression check**

Repeat the isolated loop with leak detection after cleanup. Compare the output pixels against the existing implementation and exercise both dispatch paths.

**Source**

[app/jni/image.c L95–115](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/image.c#L95-L115) · [app/jni/image.c L177–188](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/image.c#L177-L188) · [app/jni/image.c L294–295](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/image.c#L294-L295) · [app/jni/image.c L324–328](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/image.c#L324-L328) · [AvatarView.java L280–284](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/widget/AvatarView.java#L280-L284) · [AvatarView.java L327–337](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/widget/AvatarView.java#L327-L337) · [ImageReader.java L445–451](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageReader.java#L445-L451) · [CallController.java L401](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/CallController.java#L401) · [app/build.gradle.kts L24–25](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L24-L25)
