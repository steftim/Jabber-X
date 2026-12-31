# Architecture and recovery

[Review overview](README.md) · [Reviewed tree](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The [Gradle project mapping](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/settings.gradle.kts#L43-L45) binds `:tdlib` to `xmpp-core`. The Android UI still sends TDLib-shaped requests. [Client.send](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/java/org/drinkless/tdlib/Client.java#L51-L67) queues them on a [single core executor](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/CoreThread.kt#L8-L19). Session and account logic coordinate SQLite, Smack and file workers. The optional Python gateway has a separate event loop.

The following cases identify which component owns a decision, how another component interprets it and what must hold when work fails.

<a id="arc-01"></a>

## ARC-01 — First sync advances the archive cursor before the page is durable

**Severity** High · **Confidence** High

If the process dies at the start of first sync, the next automatic sync can skip a page of existing messages. A conversation represented only on that page may be missing locally. The affected messages can still be present on the server.

**Evidence**

With an empty `before`, `loadRecent` saves `ARCHIVE_LAST` and `ARCHIVE_TIME` before entering the message ingestion transaction. The continuation `BACKFILL_BEFORE` is written later. An interruption after both checkpoint writes can therefore leave the message table empty. On restart, the time option selects `catchUp` after the saved last ID. On completion an empty continuation ends backfill. A subsequent manual history request may recover some messages.

**Recommended solution**

Commit page rows, per-chat markers, remaining page count and the next cursor atomically. If ingestion has non-database side effects, keep a durable pending-page marker and replay it idempotently before normal catch-up. Publish updates only after commit.

**Regression check**

Interrupt the first login after each checkpoint write, during ingestion and before continuation persistence. Reopen the same database, sync again and compare all IDs and unread counts with an uninterrupted run.

**Source**

[Account.kt L944–957](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L944-L957) · [Account.kt L1175–1192](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1175-L1192) · [Account.kt L1209–1217](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1209-L1217) · [Account.kt L1223–1254](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1223-L1254) · [Store.kt L177–186](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L177-L186) · [Store.kt L201–217](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L201-L217) · [AccountTest.kt L1387–1398](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L1387-L1398)

<a id="arc-02"></a>

## ARC-02 — Archive timeouts release the callback but retain partial results

**Severity** Medium · **Confidence** High

Repeated archive queries without a final response can retain old message pages for the lifetime of an otherwise responsive connection.

**Evidence**

The account removes its callback after 30 seconds and pings the server. The transport has a separate map from query IDs to accumulated results. Entries are removed on send failure, a matching final response or authentication. A successful ping does not remove the timed-out entry. The existing silent archive test injects a disconnect.

**Recommended solution**

Give each archive operation an idempotent cancellation path that releases both maps on completion, timeout and shutdown. Ignore stale page fragments and late final responses.

**Regression check**

Send part of a page, withhold its final IQ and answer pings. Repeat across several timeout intervals. Both maps should drain and any late final IQ should produce no second callback.

**Source**

[Account.kt L1149–1173](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1149-L1173) · [SmackTransport.kt L71–76](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L71-L76) · [SmackTransport.kt L210–214](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L210-L214) · [SmackTransport.kt L249–255](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L249-L255) · [SmackTransport.kt L338–358](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L338-L358) · [AccountTest.kt L1575–1584](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L1575-L1584)

<a id="arc-03"></a>

## ARC-03 — A delayed push is acknowledged before its delivery outcome is known

**Severity** Medium · **Confidence** High

During a burst the gateway can tell the XMPP server that a publish succeeded even when the follow-up HTTP request later reports that the endpoint is gone. Immediate and delayed requests convey different failure information.

**Evidence**

A local check fed two publish IQs for one node to `Gateway.on_iq` inside a 0.3-second interval. The first HTTP POST returned 201. Both IQs received `result` while only one POST had occurred. The delayed POST returned 410. The gateway logged `delayed push refused: item-not-found` and the captured replies stayed unchanged. The direct send path translates 410 into an IQ error.

**Recommended solution**

Share a pending completion among publishes coalesced into the next delivery and resolve the IQs from its outcome, with a bounded timeout. If acknowledgment is intended to mean queue acceptance, document that contract and define how a later permanent rejection reaches the subscription owner.

**Regression check**

Use the loopback HTTP fixture with a successful first request followed by 410, 503 and timeout in separate runs. Verify both the number of POSTs and the outcome associated with each IQ.

**Source**

[push-gateway/gateway.py L77–97](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L77-L97) · [push-gateway/gateway.py L103–110](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L103-L110) · [push-gateway/gateway.py L120–140](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L120-L140) · [push-gateway/test_gateway.py L13–27](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/test_gateway.py#L13-L27) · [push-gateway/test_gateway.py L43–52](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/test_gateway.py#L43-L52)

<a id="arc-04"></a>

## ARC-04 — The app advertises a VP9 encoder it leaves out of the APK

**Severity** Medium · **Confidence** High

Eligible keyboard GIFs can take a WebM sticker path that cannot use its native encoder. The fallback costs work and can change the resulting media format.

**Evidence**

Calls are disabled and `libtgcallsjni.so` is excluded. The non-legacy flag still enables VP9 and the native target is requested. The only `createVp9Encoder` implementation is compiled into that excluded library. Short transparent GIFs prefer sticker encoding, which calls this native method. The generation manager catches failures and tries the next encoding when one is available.

**Recommended solution**

Derive the feature flag, target list, loader and packaging decision from the same capability. Either split the encoder into a shipped library or skip the sticker candidate while the library is unavailable.

**Regression check**

Inspect packaged libraries in a non-legacy APK with calls off. Send a short transparent keyboard GIF and verify that every attempted encoding has a loaded implementation.

**Source**

[app/build.gradle.kts L24–25](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L24-L25) · [app/build.gradle.kts L635–638](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L635-L638) · [app/build.gradle.kts L665–669](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L665-L669) · [app/build.gradle.kts L875–879](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L875-L879) · [app/jni/tgvoip/CMakeLists.txt L28](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/tgvoip/CMakeLists.txt#L28) · [app/jni/tgvoip/CMakeLists.txt L39–41](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/tgvoip/CMakeLists.txt#L39-L41) · [app/jni/tgvoip/vp9_encoder.cpp L59](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/jni/tgvoip/vp9_encoder.cpp#L59) · [app/src/sinceMarshmallow/kotlin/tgx/flavor/NLoader.kt L22–28](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/sinceMarshmallow/kotlin/tgx/flavor/NLoader.kt#L22-L28) · [GifGenerationInfo.java L137–150](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/filegen/GifGenerationInfo.java#L137-L150) · [GifConverter.java L260–268](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/filegen/GifConverter.java#L260-L268) · [GifConverter.java L284–289](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/filegen/GifConverter.java#L284-L289) · [TdlibFileGenerationManager.java L768–786](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/filegen/TdlibFileGenerationManager.java#L768-L786) · [TdlibFileGenerationManager.java L840–865](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/filegen/TdlibFileGenerationManager.java#L840-L865) · [Account.kt L1628](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1628) · [Files.kt L113–135](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Files.kt#L113-L135)
