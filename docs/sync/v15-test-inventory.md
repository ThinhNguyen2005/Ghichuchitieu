# Owner v15 test transfer inventory — HOLD

No Android/Room/KSP/provider tests have run on the combined tree. Actual Gradle
Full and Play commands failed before project configuration: wrapper network
unreachable; cached Gradle could not resolve required JetBrains vendor JDK 21.
The exported 15.json must come from real KSP, not this file or hand edits.

All original 29 cases below remain in the normal **test** source set under
LegacyV14 names (or SyncOutboxProcessorTest for the old implementation).
Historical helper implementations live only in test source. Their pass status
cannot establish v15 production behavior; they are not excluded and the old
demotion/unsafe-normalization expectations are explicitly superseded only for
new v15 behavior. The new OwnedLedgerStageTest executes actual Room and current
source on synthetic principals/documents, and still needs real execution.

| Previous test(s) | Owner v15 replacement / required control |
|---|---|
| Offline enqueue skips network; reconnect replay once; online retry transitions FAILED to SYNCED; duplicate operation | queueAtomicDedupAndOwnerCollision and pendingEchoKeepsQueueAndStaleDualAckRollsBack; still require actual local GoTrue/PostgREST replay on process restart and exact ACK success, no duplicate remote row. |
| Expired session retains retry budget; revoked permission blocks automatic retries; explicit retry preserves operation identity | current OwnedOutboxCommit normalizes 401 without mutation, scoped paired failure CAS for 403; personalOfflineAndWithheldMembershipPreserveRowsAndHideAccount and exactCoordinatorDeleteAndRetryProtectIdentityAndViewer protect local cache, but real provider 401/403/explicit retry and failure ACK race still required. |
| Stale response after newer edit; delayed response preserves new edit and pending outbox | pendingEchoKeepsQueueAndStaleDualAckRollsBack, exact Room dual-CAS rollback; actual delayed REST A-response barrier required. |
| Last-write-wins, missing/invalid timestamps, equal timestamp tombstone precedence; soft delete; different operation pending protected; concurrent push/pull serialization | pageRollbackRetainsLastCommittedCursorAndPendingLocalVersion; invalidRemoteFinancialFieldsAndForeignParentNeverCreateLedgerRows; pendingEchoKeepsQueueAndStaleDualAckRollsBack. Actual concurrent REST/pull with reordered response still required. |
| Existing remote echo preserves internal transfer flags/group | OwnedSharedLedger keeps existing transfer relation, current test exact two-leg shared fixture must assert echo/group and financial totals. |
| Delete reconciled income blocked; delete generates op and atomically enqueues; monotonic delete timestamp; viewer denied; personal returns false | exactCoordinatorDeleteAndRetryProtectIdentityAndViewer covers monotonic/delete/identity/permission; historical 5 retained, actual coordinator needs remaining reconciled-income, derived op, personal no-op with actor and zero outbox controls. |
| Retry normalizes missing op and zero timestamp, enqueue normalizes legacy row | v15 quarantine explicitly forbids attaching unproven legacy row; confirmed account rows may normalize exact op/version in current coordinator; test zero/blank owned positive and quarantine negative. Old globally normalized unknown cache expectation is obsolete. |
| Account switch demotes removed wallet and incoming row isolation | queueAtomicDedupAndOwnerCollision; personalOfflineAndWithheldMembershipPreserveRowsAndHideAccount. Revocation now withholds membership, preserves ACCOUNT scope and bytes, never promotes to LOCAL. Real A/B authenticated source and RLS controls mandatory. |
| Unknown entity type skipped and invalid remote amount/type normalized | invalidRemoteFinancialFieldsAndForeignParentNeverCreateLedgerRows; malformed financial fields now rejected, not silently coerced to an apparently valid amount. Unsupported queue type must remain unresolved and produce no ACK. |
| Paged pulls advance cursor; later-page failure unchanged cursor | pageRollbackRetainsLastCommittedCursorAndPendingLocalVersion. Cursor is an owner/wallet checkpoint committed with each accepted page, and is not an authoritative timestamp high-water filter. Full ID-order pager rescan remains safe after an earlier committed page; no claim of lossless incremental sync. Actual paginated local server test required. |
| Removed/exhausted memberships demoted and cursor cleanup | personalOfflineAndWithheldMembershipPreserveRowsAndHideAccount; no demotion, scoped cursor clear, preserve bytes/queue. Actual pinned Realtime cancellation and same remote wallet cached independently by two users required. |

Additional outstanding acceptance: actor consent boundaries for AI prompts; all UI
ViewModels/launcher render stamps; authentic RLS and Realtime subscriptions; read/write
lock ordering and provider token refresh under account switch; legacy backup vault
provenance/retention/export; no production source of unscoped DAO access besides
audited restore preflight/copy and integrity blockers. Test actual Full/Play emulator,
fresh callback, v1-v15 migration and supported old-schema matrices, genuine device
restore, local Supabase Auth plus RLS and transport. No production hosted data/secrets.

## Origin boundary and review gate (joint draft)

Production financial UI/deferred actions retain a **displayed/selected origin**
(`LedgerUiOrigin` or an explicit exact `LedgerAuthority.Permit`) until the
mutation transaction or actor dispatch. The authority checks that origin
against the current permit before admission, and checks the durable epoch and
IDLE marker inside Room. Numeric IDs, user-entered fields, picker URI callbacks,
retry and Undo must not silently recapture a later permit. Background actor
work obtains its own verified immutable permit, not an ambient user callback.
Recovery of a durable pending restore is a separate explicit authority path:
it must not require the original pre-restore user permit. Portable export is
read-only and explicitly all-LOCAL; report export uses a single stamped Room
snapshot and a one-shot chooser request.

Shared paired transfers are intentionally refused *before* either write or
outbox enqueue. The current server does not persist a transfer-group identity
and cannot atomically accept both legs. Earlier success/partial-write tests
were adapted to local success (existing controls) and explicit shared/mixed
refusal (zero callback/rows/outbox); viewer permission tests remain. Shared
wallet removal is not a local-cache delete. The local repository rejects it for
all roles, preserving rows; server-authorized removal needs a separate contract.

The subscription renewal path now checks the original subscription snapshot
and inserts the local expense and advances due date in one authority Room
transaction; a later duplicate or stale callback must fail without another
expense. Test source includes a real Room SQL trigger that refuses the due
update, one successful renewal and same-due duplicate refusal. It has not run.

`scripts/check_ledger_origin_inventory.py` pins review-sensitive UI/OS/worker
sources across main, full and play variants, detects newly introduced files,
and rejects direct Room/DAO references from feature sources. It is deliberately
conservative and **not** a data-flow/security proof. It detects changes to
existing audited sources (including callbacks) rather than attempting to infer
arbitrary Kotlin aliasing or coroutine context. Every change needs review of
the actual action initiation, origin lifetime, transaction/dispatch, retry,
same-ID/epoch boundary controls, postcommit publication and the corresponding
manifest update. Never regenerate the manifest merely to pass CI. It includes
restore-sensitive device preferences, but their legacy delayed UI paths still
need a complete restore-exclusion review; their presence in the inventory is
not an assertion of completed migration. Existing unit-test-only nullable
authority fixture constructors are not production fallback bindings.

**Unverified:** Full/Play Gradle/KSP and actual Room migration from v1–14;
generated v15 schema, Hilt graph, all unit/static/lint/build checks, real
Supabase local Auth/RLS/Realtime/concurrent multi-device integration, physical
Android widget/notification/SAF/chooser/restore recovery and upgrade. These
remain release blockers. The no-secret v15 draft schema workflow runs
independent uncached Full/Play compiler jobs, compares exact generated JSON,
retains original schema1–14 bytes, uploads raw output, and never relaxes the
existing Android CI schema drift gate. Do not commit fabricated schema output.

## Diagnostic CI evidence and actual-failure follow-up (draft #165)

Exact draft head `76cc429e770c73025c9f106b2717592a0f62cc53`:
independent Full/Play KSP compiler run 52939723226 produced identical raw
38,607-byte schema version 15, SHA-256
`dbde5826d86e064a88d6fb9c40f74bd58e7c97999f8ea85afa6cc981d8340a66`.
Both raw ZIP digests, CRCs, exact head and historical schema1–14 manifests
were independently checked against the tracked blobs. Native SQLite 3.55
executed the v14 schema and exact migration DDL; all ten table column/default,
primary-key, foreign-key and index layouts match the actual generated v15
schema. This is a complementary SQLite control, not a substitute for Room.

Exact follow-up head `cb88cbcee5680d5877a9ad0b144239b21a87a286` tracks that
unaltered compiler JSON. Both KSP jobs and comparison 52941254188 passed
again. Ordinary Android CI 52941254117 passed schema drift, then failed Detekt
(33 actual findings). Coverage 52941254119 executed 868 Full JVM tests with
40 failures, zero skips/errors; the Play JVM test task did not execute after
Full failed. Actual Room/Robolectric migration suite LedgerScopeV15MigrationTest
passed all 5 cases, including v14 graph preservation, scoped indices, DDL
rollback and reopen. LedgerDeferredUiOriginRoomTest passed atomic subscription
renewal rollback/retry, old Home undo and queued member A/B controls; Natural
Entry timed out. On the earlier exact 76cc429 head, Full and Play API34
instrumentation each ran 60 standard + 1 viewport320 + 1 viewport840 cases,
124 total, all passed. Emulator tests are not physical-device or hosted
provider evidence.

The current follow-up addresses the logged Detekt findings by named predicates,
smaller components and DAO query facets (same 68 annotated method blocks).
No Detekt policy, thresholds, exclusions, baseline, or workflow gate is
relaxed. Actual compiled Kotlin source-slice/stub controls and inherited
annotations show identical 56 SQL Query strings; only genuine KSP/Room can
accept interface inheritance. The bounded 30-second authority drain/reopen
uses the injected storage IO dispatcher to avoid racing real Room against
a caller virtual test scheduler; no longer timeout, no fallback open on
unknown/non-IDLE state. The five failed safe-refusal/restore reopen cases
and other stale-origin tests retain strict positive new-permit checks.

Failing synthetic fixtures explicitly identify verified LOCAL or verified
synthetic account owner, not the default QUARANTINE. The shared debt tests
use the production scoped coordinator and Room queue, recording only worker
scheduling rather than performing a hosted request. Old mixed account/local
debt graphs and account/legacy split reconciliation success are no longer
valid contracts: new controls exercise zero side effects on mixed writes,
independent local/account success, preservation on downgraded membership,
hidden/quarantined rows unchanged and local manual matching. Existing
reconciliation economic mutation/deletion protections remain. Same visible
capture receipt replay to another wallet is explicitly rejected before
writes; hidden other-account operation IDs remain independent. Actor retry,
scope and stale callback controls are not skipped.

Main QA #166 (29d275ea) is normally merged: no lost literal TTL, parser,
memo, variant, sanitizer or corrected dispatcher/positive-negative controls.
The duplicate small BackupExportImport version/negative-amount test is removed
as on main; BackupResilience preserves the exact future version and both
legacy/v4 negative amount payloads and checks complete live financial snapshot,
preferences and categories after each refusal. Review-sensitive origin
inventory now reflects only reviewed startup, capture/notification and VM
extractions (including StatsAdvisorController and AutoCaptureFinancialActions)
and their original authority contracts.

**Release remains NO-GO:** the follow-up is unbuilt when this note is written.
Re-run exact new Full/Play KSP/schema, Detekt/lint, both JVM suites, actual
Room migration matrix and emulator gates; verify true tests, not previous
green colors. Remaining restore-sensitive preference writers, non-destructive
quarantine recovery, hosted/provider/physical-device and release acceptance
remain outstanding. No production migration or merge is authorized by this
diagnostic evidence.

### Provider-global operation identity: observed remaining failure

Exact draft head `b68629aa9169ff2ab8ad5ae660b4b7f38f625b4d`: diagnostic
KSP52943274813 Full/Play and comparison succeeded, including genuine
tracked schema15 after inherited DAO query extraction. Actual Detekt
reported only one remaining object method-count finding (33 → 1), fixed
by grouping the same three legacy cursor predicates without changing a
single SQL string. Coverage52943274692 actually executed 870 Full JVM tests:
869 passed, one failed, zero skipped/errors. All 40 earlier failing cases
were repaired and actually passed. The sole new failure was the cross-actor
same-operation test: SQLite `UNIQUE constraint failed: sync_outbox.operation_id`.
The JUnit artifact SHA-256
`933eedc54ae159ab592cfdd4f9c8579f2c59de290dcdc642e3bb428540ee53b6`
and CRC were independently verified.

The server migration `20261122050231_shared_wallets.sql:68` defines a
**global** UNIQUE UUID `operation_id`; OwnedOutboxCommit uses that exact
`ON CONFLICT(operation_id)` protocol. Creating two different remote
transactions with the same raw UUID is **not** a valid independence
contract. Do not change it to a local-only composite key or silently mint
another UUID for a retry. Distinct new actions are independent: a pending
notification receives a fresh UUID at creation and reuses its own ID on
retry, ordinary shared writes generate a random UUID, and Natural Entry
uses a deterministic draft ID under a fresh random submission nonce
preserved in its original epoch/account. None derives a globally reused
raw ID merely from event text or amount.

The current correction adds only boolean global operation/outbox
reservation checks inside the exact scoped Room transaction (no other
owner metadata returned), throws a generic `Operation identifier unavailable`
typed error on collision, and leaves both old row and old outbox unchanged.
No new row or queue entry and no silent new UUID on retry. All actual
receipt lookups remain scoped and inaccessible to another actor. Test
sources verify A's persisted row/outbox exact equality, stale A refusal,
B same raw UUID refusal including local receipt, fresh distinct valid B
UUID success and exact retry, A/B read isolation, pulled provider row and
orphaned quarantine reserve, and B's attempted update of a legitimately
cached same provider row rolls back if A's outbox already reserves it.
Native SQLite3.55 controls executed against the authentic v15 schema
confirmed collision refusal/no writes, distinct B success, and rollback
of an existing-row update on reserved queue. Actual new Room/KSP/CI
acceptance remains pending.

**Separate provider review required before production:** current SQL RLS
checks old/new wallet roles but does not itself express immutable
`operation_id`, `wallet_id`, or creator identity on updates. Review a
separate staged immutability migration with real local Supabase Auth/RLS
owner-of-two-wallets, editor, viewer, stale actor and idempotent replay
controls; preserve all existing remote identities and do not deploy from
this diagnostic PR. No confirmed production exploit or hosted access is
claimed. Separately, enforce linked debt payment amount/type/wallet and
currency equality in the same owner/epoch transaction; current same-scope
guard alone does not prove economic linkage. Those are open production
acceptance prerequisites, not resolved by this local UUID guard.
