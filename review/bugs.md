# User-visible bugs and failure handling

[Review overview](README.md) · [Reviewed tree](https://github.com/steftim/Jabber-X/tree/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The first four issues affect saved work, notification preferences, application startup and access to an account. The remaining sections cover message delivery, search and Android lifecycle behavior. The [architecture review](architecture.md) covers recovery across components.

<a id="bug-01"></a>

## BUG-01 — A notification reply erases an unrelated draft

**Severity** High · **Confidence** High

Users can lose an unsent message they saved in a chat when they answer a notification for that chat.

**Evidence**

`performExternalReply` constructs `InputMessageText` with `clearDraft=false`. The send queue preserves that input. The text adapter passes only the text and reply target to the lower-level send method. That method clears the draft for every non-media message before it flushes the queue. `setDraft` updates SQLite and publishes the empty draft, even if the new message is still offline.

**Recommended solution**

Pass `clearDraft` through the text adapter. Require callers that generate text, including separate attachment captions, to choose explicitly whether to discard a draft.

**Regression check**

Save a draft, reply from a notification while offline, reopen the account and check that the draft survives. Repeat with a composer send using `clearDraft=true` and expect the draft to clear.

**Source**

[TdlibManager.java L222–240](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/TdlibManager.java#L222-L240) · [Tdlib.java L4980–4984](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/Tdlib.java#L4980-L4984) · [Tdlib.java L5009–5015](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/Tdlib.java#L5009-L5015) · [TdApi.java L37020–37023](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/java/org/drinkless/tdlib/TdApi.java#L37020-L37023) · [TdApi.java L37036–37041](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/java/org/drinkless/tdlib/TdApi.java#L37036-L37041) · [Account.kt L443–447](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L443-L447) · [Account.kt L525–531](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L525-L531) · [Account.kt L540–541](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L540-L541) · [Store.kt L322](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L322)

<a id="bug-02"></a>

## BUG-02 — A chat can show message previews after the user turns them off

**Severity** High · **Confidence** High

The per-chat preview switch loses its override. With previews enabled for the whole category, the next notification can include the message content the user chose to hide.

**Evidence**

The settings screen sends `useDefaultShowPreview=false` and `showPreview=false` for this case. The core stores only the mute fields and immediately publishes a settings object with both preview fields set to true. The Android cache replaces the edited object with that response. Notification construction also reads the category preference directly.

**Recommended solution**

Persist the override and the inheritance flag alongside mute settings. Resolve the effective preview preference in one place and use it for both the settings response and notification construction.

**Regression check**

Use two chats under a category with previews enabled. Turn previews off for one chat, inspect the next notification in each, restart, then change the category setting and check both chats again.

**Source**

[SettingsNotificationController.java L1430–1433](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L1430-L1433) · [SettingsNotificationController.java L2194–2196](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L2194-L2196) · [TdlibNotificationManager.java L2546–2568](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/TdlibNotificationManager.java#L2546-L2568) · [Tdlib.java L5499–5501](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/Tdlib.java#L5499-L5501) · [Tdlib.java L9403–9416](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/telegram/Tdlib.java#L9403-L9416) · [Account.kt L1390–1406](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1390-L1406) · [Account.kt L1425–1427](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1425-L1427) · [Account.kt L1780–1784](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1780-L1784)

<a id="bug-03"></a>

## BUG-03 — Startup and foreground service paths use newer Android APIs than declared

**Severity** High · **Confidence** High

The project documents builds for Android 4.x and defines flavors starting at API 16, 21 and 23. An APK installed on an older supported device can fail on an unavailable method before the user can sign in.

**Evidence**

`BaseApplication.onCreate` calls `Core.initialize`, which requests a power manager using [the class-based lookup](https://developer.android.com/reference/android/content/Context#getSystemService(java.lang.Class%3CT%3E)) introduced in API 23. The service also uses this lookup and [setAndAllowWhileIdle](https://developer.android.com/reference/android/app/AlarmManager#setAndAllowWhileIdle(int,%20long,%20android.app.PendingIntent)) without an API 23 guard. On API 23 the no-account branch still calls [stopForeground(int)](https://developer.android.com/reference/android/app/Service#stopForeground(int)), added in API 24. These are API contract checks. Device installation remains unverified.

**Recommended solution**

Use a compatible service lookup, alarm scheduling fallback and foreground-stop wrapper. If the project drops older devices, align the flavor definitions, build instructions and actual minimum SDK.

**Regression check**

Start the app and launch the service after a package update with zero and one account on the lowest supported SDK, API 21, 23, 24 and the latest SDK. Run Android lint with NewApi enabled.

**Source**

[README.md L82–85](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/README.md#L82-L85) · [buildSrc/src/main/kotlin/Config.kt L275–290](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/buildSrc/src/main/kotlin/Config.kt#L275-L290) · [app/build.gradle.kts L620–645](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/build.gradle.kts#L620-L645) · [app/src/main/AndroidManifest.xml L129–130](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/AndroidManifest.xml#L129-L130) · [app/src/main/AndroidManifest.xml L181–189](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/AndroidManifest.xml#L181-L189) · [BaseApplication.kt L37–59](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/BaseApplication.kt#L37-L59) · [Core.kt L54–60](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Core.kt#L54-L60) · [ConnectionService.java L95–104](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/ConnectionService.java#L95-L104) · [ConnectionService.java L123–129](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/ConnectionService.java#L123-L129) · [ConnectionService.java L145–148](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/ConnectionService.java#L145-L148) · [ConnectionService.java L181–187](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/ConnectionService.java#L181-L187)

<a id="bug-04"></a>

## BUG-04 — A local save error can leave sign-in locked after authentication

**Severity** High · **Confidence** High

A successful server login followed by a local persistence exception can leave the screen waiting for a result and the authenticated transport without an owner.

**Evidence**

The controller locks navigation while the request is pending. The connection callback clears `login` and its own handler before storing the credentials. If the vault or database throws before `reply.receive`, execution never reaches the reply or `open`. The executor logs the exception. The normal network failure branch closes the transport and sends an error, but does not cover this path.

**Recommended solution**

Give the sign-in operation ownership of the transport until transfer succeeds. Catch local save errors, close the orphaned transport, keep the session retryable and send exactly one safe error response.

**Regression check**

Inject a vault that throws after the fake server authenticates. Repeat with a failing database write. Check that the transport closes, the UI unlocks and a retry succeeds.

**Source**

[JidController.java L154–157](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/JidController.java#L154-L157) · [JidController.java L186–203](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/JidController.java#L186-L203) · [Core.kt L103–109](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Core.kt#L103-L109) · [Session.kt L140–177](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Session.kt#L140-L177) · [PasswordVault.kt L22–39](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/PasswordVault.kt#L22-L39) · [Store.kt L209–214](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L209-L214) · [CoreThread.kt L21–28](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/CoreThread.kt#L21-L28)

<a id="bug-05"></a>

## BUG-05 — Media replies lose the message they refer to

**Severity** Medium · **Confidence** High

Choosing Reply and sending a photo, document, voice note or album can produce an unrelated message in both histories.

**Evidence**

`SendMessage` resolves the target, and `SendMessageAlbum` assigns it to the first item. The text branch forwards that target. The media branch calls the lower-level overload without it, defaulting to null. The outgoing stanza takes its reply from the stored row. The optional caption is sent separately.

**Recommended solution**

Pass the resolved reply into the media send call. Keep one reply on the first album item and avoid duplicating it on the separate caption.

**Regression check**

Extend the existing text-reply restart test with a photo, a voice note and a captioned album. Assert both the outgoing reference and the reloaded local target.

**Source**

[MessagesController.java L10708–10716](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/MessagesController.java#L10708-L10716) · [MessagesController.java L10780–10796](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/MessagesController.java#L10780-L10796) · [Account.kt L525–527](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L525-L527) · [Account.kt L540–548](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L540-L548) · [Account.kt L579–590](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L579-L590) · [Account.kt L772–774](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L772-L774) · [Account.kt L1720–1728](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1720-L1728) · [AccountTest.kt L944–958](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L944-L958)

<a id="bug-06"></a>

## BUG-06 — In-chat search stops at the first 20 matches

**Severity** Medium · **Confidence** High

Someone looking for an older result can reach the end of the search controls while further matches remain in the same chat.

**Evidence**

The Android navigator requests 20 rows. The core reports `rows.size` as the total and also returns a continuation ID for a full page. With 21 matches, the first response reports 20. The navigator enables loading only if the loaded size is smaller than the total, and returns early when the next index reaches 20. The current in-chat assertion checks one match.

**Recommended solution**

Use the continuation in the navigator and represent unknown totals explicitly, or provide an accurate count using the same filters. Avoid a second full text scan on the shared core thread.

**Regression check**

Walk forward and backward across 19, 20, 21 and 41 matches. Check that every matching ID occurs once and the controls stop at the real boundary.

**Source**

[MessagesSearchManager.java L37–38](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManager.java#L37-L38) · [MessagesSearchManager.java L178–183](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManager.java#L178-L183) · [MessagesSearchManager.java L266–273](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManager.java#L266-L273) · [MessagesSearchManager.java L293–321](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManager.java#L293-L321) · [Account.kt L1857–1865](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1857-L1865) · [TdApi.java L28366–28378](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/java/org/drinkless/tdlib/TdApi.java#L28366-L28378) · [AccountTest.kt L1671–1685](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L1671-L1685)

<a id="bug-07"></a>

## BUG-07 — Group search ignores the selected sender

**Severity** Medium · **Confidence** High

Selecting one participant as the search filter in a group can return messages from other participants.

**Evidence**

For a group sender filter with no type filter, the middleware forwards `senderId` and skips local filtering. The core passes chat, position, text and media kinds to history. Neither the call nor the SQL predicates use the sender. The message adapter already distinguishes self, recorded room participants and chat senders.

**Recommended solution**

Apply the requested sender before counting and paging. Reuse the same sender mapping used to display a message, including the local user.

**Regression check**

Interleave two members and the local account, then search by sender alone and with text. Put more than one page of other senders ahead of the first matching row.

**Source**

[MessagesSearchManager.java L179–183](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManager.java#L179-L183) · [MessagesSearchManagerMiddleware.java L56–68](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/component/chat/MessagesSearchManagerMiddleware.java#L56-L68) · [Account.kt L467–475](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L467-L475) · [Account.kt L1857–1865](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1857-L1865) · [Store.kt L438–446](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Store.kt#L438-L446)

<a id="bug-08"></a>

## BUG-08 — Leaving a room can be undone by a stale bookmark

**Severity** Medium · **Confidence** High

A user who leaves a bookmarked room can be joined again on the next full connection if the server did not remove the bookmark.

**Evidence**

`quit` clears the local wanted flag. The leave path requests removal if a transport exists and immediately clears the local bookmark flag. The retract callback discards both success and failure. When the next non-resumed session loads an old autojoin bookmark, `onBookmarks` sees a room that is no longer wanted, registers it and joins it.

**Recommended solution**

Persist a pending removal until the server confirms it. Retry after reconnect and reconcile stale autojoin records with that pending local action. Preserve intentional joins from another device once the removal is settled.

**Regression check**

Reject the first retract, reconnect with the old bookmark, and check that no join occurs. Then acknowledge the retry and test an intentional later rejoin.

**Source**

[Groups.kt L363–375](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Groups.kt#L363-L375) · [Groups.kt L450–458](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Groups.kt#L450-L458) · [Groups.kt L590–594](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Groups.kt#L590-L594) · [Rooms.kt L257–258](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Rooms.kt#L257-L258) · [Rooms.kt L290–301](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Rooms.kt#L290-L301) · [SmackTransport.kt L211–218](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L211-L218) · [SmackTransport.kt L458–459](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/SmackTransport.kt#L458-L459) · [AccountTest.kt L1285–1295](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/test/kotlin/jabberx/core/AccountTest.kt#L1285-L1295)

<a id="bug-09"></a>

## BUG-09 — Avatar write failures can leave downloads stuck

**Severity** Medium · **Confidence** High

A failed disk write can leave the avatar marked as downloading indefinitely. A second download request for the same ID will not start another fetch until the state is reset.

**Evidence**

The download sets `isDownloading` before requesting the avatar. The callback runs on the core thread and calls `target.writeBytes` before `downloadFinished`. On a full disk an IOException skips the cleanup. The executor logs the exception, and the next request sees the still-active work item.

**Recommended solution**

Write through a temporary file on the file worker, then post one success or failure completion to the core. Check the work identity before publishing and discard partial output on failure.

**Regression check**

Force the destination write to fail, verify an inactive file update and retry the same file ID after restoring space.

**Source**

[Account.kt L83](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L83) · [Account.kt L248–251](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L248-L251) · [Account.kt L599–608](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L599-L608) · [Account.kt L1624](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Account.kt#L1624) · [Files.kt L290–312](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Files.kt#L290-L312) · [Files.kt L364–376](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/Files.kt#L364-L376) · [CoreThread.kt L21–28](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/xmpp-core/src/main/kotlin/jabberx/core/CoreThread.kt#L21-L28)

<a id="bug-10"></a>

## BUG-10 — Image callbacks cross threads through an unsynchronized set

**Severity** Medium · **Confidence** Medium

Overlapping image requests can modify the same temporary watcher set concurrently. The race can affect callback retention or delivery.

**Evidence**

`toGalleryFile` registers a watcher on a background caller. `loadFile` adds it to an `ArraySet` before handing the request to the image thread. A previous load can finish on that thread and remove its watcher at the same time. Only completion holds the main watcher lock. The atomic reference protects the reference slot, and the downstream watcher reference is weak.

**Recommended solution**

Confine both add and remove to the image thread, or guard the temporary set consistently. Deliver user callbacks outside the collection lock.

**Regression check**

Overlap new gallery requests with completions using a barrier. Count exactly one completion per successful request and verify the temporary set drains.

**Source**

[U.java L1580–1585](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/U.java#L1580-L1585) · [U.java L1617–1623](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/U.java#L1617-L1623) · [ImageLoader.java L19–20](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageLoader.java#L19-L20) · [ImageLoader.java L57–79](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageLoader.java#L57-L79) · [ImageLoader.java L313–335](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/ImageLoader.java#L313-L335) · [WatcherReference.java L22–34](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/loader/WatcherReference.java#L22-L34)

<a id="bug-11"></a>

## BUG-11 — A settings child screen can remove its parent’s push listener

**Severity** Low · **Confidence** High

The delivery label can stay stale after a trip into Private Chats or Groups and back.

**Evidence**

The main settings controller registers one static listener. The scoped settings page uses another instance of the same controller. Its destruction unconditionally clears the listener, even though it did not register the main delivery row. Focus recovery does not restore that subscription. A later registration failure can therefore update preferences without refreshing the label.

**Recommended solution**

Return a registration handle or remove by listener identity. Subscribe and refresh when the owning screen becomes visible.

**Regression check**

Open a child page, go back and deliver a registration failure followed by a new endpoint. Check both status changes without reopening settings.

**Source**

[UnifiedPush.java L49](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/UnifiedPush.java#L49) · [UnifiedPush.java L61–70](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/UnifiedPush.java#L61-L70) · [UnifiedPush.java L217–236](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/service/UnifiedPush.java#L217-L236) · [SettingsNotificationController.java L1603–1612](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L1603-L1612) · [SettingsNotificationController.java L2206–2220](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L2206-L2220) · [SettingsNotificationController.java L2932–2950](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L2932-L2950) · [SettingsNotificationController.java L3230–3235](https://github.com/steftim/Jabber-X/blob/b115053dd5df7de00a56648b02ee78a1b4c41fb6/app/src/main/java/org/thunderdog/challegram/ui/SettingsNotificationController.java#L3230-L3235)
