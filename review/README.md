# Jabber-X repository review

[`steftim/Jabber-X`](https://github.com/steftim/Jabber-X) · `jabberx` · 31 December 2026

Reviewed commit [`b115053dd5df7de00a56648b02ee78a1b4c41fb6`](https://github.com/steftim/Jabber-X/commit/b115053dd5df7de00a56648b02ee78a1b4c41fb6)

The review identified **27 findings**, including **6 high-severity issues**. The first fixes should protect saved drafts and notification preferences, then make startup, sign-in and initial history recovery reliable. The release helper also warrants a separate change before anyone runs it in a working checkout.

## Priorities

| Finding | What can happen | First change to verify |
| --- | --- | --- |
| [BUG-01](bugs.md#bug-01) | Replying from a notification clears a saved draft in the same chat. | Honor `clearDraft` and reload the chat after an offline reply. |
| [BUG-02](bugs.md#bug-02) | Turning previews off for one chat can revert to the category default. | Persist the override and use it for notification content. |
| [BUG-03](bugs.md#bug-03) | Startup and service code call methods unavailable on some declared Android versions. | Use compatible APIs and run cold starts across the version boundaries. |
| [BUG-04](bugs.md#bug-04) | A local credential or database failure after authentication can leave sign-in waiting indefinitely. | Clean up the transport and return one retryable error. |
| [ARC-01](architecture.md#arc-01) | Interrupting the first archive import can skip a page during automatic recovery. | Commit the page and its checkpoint together or support safe replay. |
| [QLT-01](code-quality.md#qlt-01) | The version helper can discard tracked edits and move the current branch to `origin/main`. | Remove the implicit hard reset and isolate release work. |

## Findings by area

| Report | High | Medium | Low | Total |
| --- | ---: | ---: | ---: | ---: |
| [User-visible bugs and failure handling](bugs.md) | 4 | 6 | 1 | 11 |
| [Architecture and recovery](architecture.md) | 1 | 3 | 0 | 4 |
| [Code quality and dependency management](code-quality.md) | 1 | 2 | 2 | 5 |
| [Performance and resource use](performance.md) | 0 | 3 | 2 | 5 |
| [Test coverage and verification](testing.md) | 0 | 1 | 1 | 2 |
| **Total** | **6** | **15** | **6** | **27** |

Critical and informational counts are both zero. Each ID is counted once. The regression matrix in [testing.md](testing.md) refers back to the original findings.

## Scope and method

Three independent reviewers examined the Android client, the XMPP core, and the build and tests. A separate pass traced requests across those boundaries and checked native media code, the database and the Python push gateway. We checked candidate findings against callers, error paths, feature flags and existing tests. Overlapping reports were combined.

The inventory covered all 2,371 tracked files plus 30 pinned submodule references in the reviewed tree. It included Java and Kotlin, the Android manifest and resources, six SDK flavors, extensions and stubs, JNI and Rust integration, Gradle and CMake, dependency declarations, scripts, documentation, tests and the optional gateway. Detailed manual inspection focused on executable paths and integration contracts. Binary assets and generated API definitions were checked in context. External submodule implementations and prior revisions were outside the reviewed tree.

Each source link points to the reviewed commit. The reports distinguish source traces from reproduced behavior. The recommendation and regression check in each finding describe proposed work. This change adds documentation only.

## How to read the ratings

| Severity | Meaning |
| --- | --- |
| Critical | Widespread data loss or fundamental failure of the application. |
| High | Loss of saved work, a broken user preference with material consequences, or a major startup, access or recovery failure. |
| Medium | Incorrect behavior, a significant build or performance cost, or an important coverage gap. |
| Low | A localized impact, limited exposure or a small resource leak. |
| Informational | A verified opportunity with minimal immediate impact. |

**High confidence** means a test, API contract or direct code path supports the finding. **Medium confidence** means the code establishes the issue but a scheduling or runtime condition affects the outcome. Unverified suspicions were excluded.

## Verification limits

All five gateway tests passed. Additional checks exercised the gateway IQ handler, inspected SQLite query plans, measured a native helper’s allocations and validated the source tree structure. No Android APK, device suite, live XMPP session or complete Rust/JNI build was run. See [testing.md](testing.md) for the environment, test results, unrun checks and proposed regression cases.
