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
