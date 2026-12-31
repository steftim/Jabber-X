# Performance and resource use

[Review overview](README.md) · [Reviewed tree](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The SQLite experiments used an in-memory database with the relevant table definitions, migrations and indexes from `Store.kt`. The Python check used an isolated event loop. These experiments establish query plans and work counts. Android wall-clock latency, production throughput and battery use remain unmeasured.

<a id="perf-01"></a>

## PERF-01 — Global message search sorts full candidates and looks up attachments one at a time

**Severity** Medium · **Confidence** High

An uncommon search term can tie up the single executor that also handles incoming messages and requests from other accounts. The result limit does not cap how many rows are read.

**Evidence**

Global search orders by `id DESC, chat_id DESC`. The primary key starts with `chat_id`. SQLite 3.53.1 reported `SCAN messages` and `USE TEMP B-TREE FOR ORDER BY`. Kotlin decodes each candidate and separately loads a file for each media row. A no-match model with 10,000 rows, every fourth row media, traversed all rows and issued 2,500 extra lookups. A trial `(id DESC, chat_id DESC)` index removed the temporary sort in the fixture. It still required scanning candidates.

**Recommended solution**

Join or project attachment names, add an index for the global order after measuring write costs, and process cancellable batches outside the shared request loop. Preserve the current Unicode case matching and stable tie-break across chats.

**Regression check**

Benchmark early, rare and absent matches in a large multilingual history. Record SQLite plans, statement counts and the delay of a concurrent account event. Check equal message IDs across chats at page boundaries.

**Source**

[SearchManager.java L982–1020](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/dialogs/SearchManager.java#L982-L1020) · [Client.java L57–67](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/java/org/drinkless/tdlib/Client.java#L57-L67) · [CoreThread.kt L8–19](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/CoreThread.kt#L8-L19) · [Account.kt L1705–1706](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1705-L1706) · [Account.kt L1879–1890](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1879-L1890) · [Store.kt L92–95](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L92-L95) · [Store.kt L274](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L274) · [Store.kt L450–471](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L450-L471) · [Store.kt L629](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L629)

<a id="perf-02"></a>

## PERF-02 — Bulk cache cleanup scans the files table for every selected path

**Severity** Medium · **Confidence** High

Clearing many files can require quadratic database work while other core requests wait. The file deletion also runs on the same execution path.

**Evidence**

`clean` selects cached items and invokes `delete` for every ID. For a managed path, `isPathShared` checks for another row with the same path before deletion. The declared index covers URLs. The exact query `SELECT 1 FROM files WHERE path=? AND id<>?` produced `SCAN files` on the review fixture. With unique paths and remote URLs, rows are retained with empty paths, so the table need not shrink during the sweep. A trial path index produced a covering index lookup.

**Recommended solution**

Index the path or collect shared-path counts in one pass. Batch metadata updates and hand disk operations to a bounded worker, preserving the final shared-owner check and reporting actual deletion failures.

**Regression check**

Clear 100, 1,000 and 10,000 cached files with a mixture of unique paths, shared paths and excluded chats. Check query plans, retained files and reported reclaimed bytes.

**Source**

[SettingsCacheController.java L738–746](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsCacheController.java#L738-L746) · [Account.kt L1612–1615](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1612-L1615) · [Files.kt L393–405](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Files.kt#L393-L405) · [Files.kt L426–433](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Files.kt#L426-L433) · [Store.kt L118–119](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L118-L119) · [Store.kt L273–277](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L273-L277) · [Store.kt L284–291](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L284-L291)

<a id="perf-03"></a>

## PERF-03 — Each outbound send rebuilds the entire recent-endpoint map

**Severity** Medium · **Confidence** High

A burst spread across many devices creates quadratic bookkeeping on the event loop before the HTTP work yields. The single-device coalescing test does not exercise that distribution.

**Evidence**

`Sender.send` replaces `last` with a comprehension over every entry and then stores the current URL. For N distinct endpoints in one interval it inspects N × (N − 1) / 2 existing entries. A fixed-clock run of the actual send method with mocked HTTP responses recorded 499,500 pre-rebuild entries over 1,000 calls and 1,000 retained endpoints at the end.

**Recommended solution**

Use an expiry queue plus the latest timestamp per endpoint, or an ordered map that moves renewed keys to the end. Evict expired entries incrementally and leave the delayed-send semantics explicit.

**Regression check**

Compare one hot endpoint with many distinct endpoints. Advance a fake clock across expiry and verify that refreshing one key does not delete its new timestamp when an older entry expires.

**Source**

[push-gateway/gateway.py L54–57](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L54-L57) · [push-gateway/gateway.py L77–101](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/gateway.py#L77-L101) · [push-gateway/test_gateway.py L43–48](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/push-gateway/test_gateway.py#L43-L48)

<a id="perf-04"></a>

## PERF-04 — Removing one image watcher scans every pending image

**Severity** Low · **Confidence** High

Rapid recycling of gallery cells can delay image completions while the loader searches unrelated requests under its shared monitor.

**Evidence**

Detaching a receiver requests a null file, which removes its watcher. The loader checks every record and each record searches its watcher list. If N pending files each have one watcher and are detached in succession with no intervening completion, the loop visits N × (N + 1) / 2 records. Completions also need the watcher monitor.

**Recommended solution**

Pass the previous file key into removal or maintain a reverse mapping from watcher to active keys. Cancel the actor only after its last watcher leaves.

**Regression check**

Recycle a large grid while loads are pending. Count visited records and verify two views sharing the same request still receive independent cancellation behavior.

**Source**

[MediaGalleryAdapter.java L154–157](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/attach/MediaGalleryAdapter.java#L154-L157) · [MediaGalleryAdapter.java L471–480](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/attach/MediaGalleryAdapter.java#L471-L480) · [ImageReceiver.java L703–708](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageReceiver.java#L703-L708) · [ImageReceiver.java L934–942](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageReceiver.java#L934-L942) · [ImageLoader.java L189–217](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageLoader.java#L189-L217) · [ImageLoader.java L313–334](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageLoader.java#L313-L334) · [ImageWatchers.java L57–62](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageWatchers.java#L57-L62)

<a id="perf-05"></a>

## PERF-05 — Gallery rotation metadata outlives the bitmap cache

**Severity** Low · **Confidence** High

Loading many distinct rotated thumbnails can retain path keys after bitmap eviction. Reusing the same key after resetting its orientation to zero can also restore the old rotation.

**Evidence**

Gallery keys use the path and optional thumbnail details, bypassing the helper that sets `keyHasFileId`. The cache records nonzero rotations for all keys but adds only instance keys to `instanceKeys`. Eviction calls `forgetInstanceKey`, which removes the rotation only when a matching instance key exists. A later zero-rotation insert skips the map write, and a cache hit reapplies the old entry. This finding concerns metadata only.

**Recommended solution**

Store orientation with each cached bitmap or discard unreferenced rotation entries regardless of instance membership. Replace a previous nonzero value when the new orientation is zero.

**Regression check**

Cache a 90-degree gallery image, evict it, then cache the same key at zero degrees. Check the orientation after a hit and verify that metadata stays bounded after many unique evictions.

**Source**

[Media.java L503–510](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/core/Media.java#L503-L510) · [ImageGalleryFile.java L380–383](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageGalleryFile.java#L380-L383) · [ImageFile.java L415–424](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageFile.java#L415-L424) · [ImageActor.java L126–128](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageActor.java#L126-L128) · [ImageCache.java L90–101](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageCache.java#L90-L101) · [ImageCache.java L162–175](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageCache.java#L162-L175) · [ImageCache.java L216–225](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageCache.java#L216-L225) · [ImageCache.java L240–269](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageCache.java#L240-L269)
