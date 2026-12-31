# Staged v15 owner integration: HOLD

This local-only worktree is based on ce6712a. Do not register v15, package,
push, approve or merge this tree. The single v15 migration preserves unknown
legacy rows in quarantine and rotates the durable restore epoch. Wallet and
transaction repositories now route through scoped access adapters. Until
the complete actor lifecycle exists, shared writes are deliberately rejected
by these adapters; the new pinned transport and dual-ACK implementation are
not yet bound to the legacy remote sync entry points.

Required next integration steps:
* Complete auth startup/sign-in/logout/refresh lifecycle: encrypted verified
  Firebase/Supabase pair; exact bearer verification, membership confirmation;
  LedgerAuthority is the single fence. Never use Firebase UID fallback.
* Rework SharedWalletRepositoryImpl (all management RPCs, metadata,
  remote upsert, membership revoke, cursor, active actor pull), SyncOutboxProcessor,
  SharedWalletSyncCoordinator and SharedWalletRealtimeManager; use
  LedgerActorTransport and OwnedOutboxCommit, no network inside Room txn or
  nested non-reentrant authority mutex. Old direct legacy methods remain
  dangerous and must be removed or adapter-private; no compatibility fallback.
* Complete BillSplitRepositoryImpl / DebtRepositoryImpl explicit scope writes,
  relationships and draft epoch; DataImporter/DataExporter must use same
  restore-exclusive gate and separate verified local portable path.
* Guard all UI publication by stamped generation/epoch; current scoped flows
  emit no data while closed, existing downstream StateFlow replay and widget/
  advisor/export rendering still require explicit invalidation. Do not
  interpret an unavailable ledger as an empty ledger. Device-only wrappers
  do not authorize remote data sharing.
* Startup readiness and Room callback registration must be coordinated only
  after all old paths are retired and exact KSP schema generated.
* Preserve current local behavior, except temporarily refuse ambiguous
  shared/mixed mutations or destructive wallet/transaction deletion until safe
  product semantics; tests must cover/archive existing local financial history.
* Excluded tests: real Room/KSP/android device/provider/CI not performed. Stub
  compile and native SQLite controls are feasibility only.

## Combined staged progress

Local merge includes restore recovery, epoch-first BillSplit drafts, scoped
Debt/BillSplit adapters, actual pinned actor sync/coordinator and process-wide
auth lifecycle. The isolated builder registers v15 and explicit LOCAL fresh
wallet seed; generated Room 15.json is deliberately absent because actual
Gradle/KSP compilation is blocked. **Do not run against any user ledger or
publish an APK** before generated schema and real acceptance on a clean checkout.
Wallet selection/archive remain local metadata for the active account or LOCAL;
an unverified remote wallet deletion must not masquerade as a local successful
delete. The former global outbox and mutable client helpers are test-only
historical fixtures, not a fallback.

Current exact remaining edges:
- Full Android/Room/KSP and actual local GoTrue/RLS/Auth/Realt​ime test gate.
- Owner role/current membership probes on paginated races and true remote hard
  deletion reconciliation (soft-delete is currently handled; no destructive
  inference from missing row).
- Auth listener token refresh/logout and UI/navigation/launcher race acceptance,
  worker notifications/capture and all pending UI source results after account
  switch; Stats advisor refuses cloud when account aggregate is known.
- Real signed release and device acceptance are outside this staged branch.
