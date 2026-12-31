# #149 / #139 restore rollback and receipt acceptance gate

Local integration only. The base checkpoint combines #149 `b283a51` with #139
schema v14 `0b433fa` and its local active-parent receipt guard `4420d3d`.
The schema v14 JSON is unchanged. Retarget/reconcile against the actual
accepted #103, #107, #142 and #139 parents before running exact Full/Play CI.

## What the Room test must prove

The rollback and cancellation tests create receipts and split children via
the real `BillSplitRepositoryImpl.createOnce` on Room, both before export
and after export. The live wallet/transaction differ from the backup, and
a confirmed synthetic outbox row is present. Both live and backup use the
same numeric transaction ID deliberately.

- Inject the exact named SQLite trigger failure at the first wallet INSERT
  after replacement DELETEs. Check its specific marker in the exception
  chain before accepting rollback evidence. Assert the live wallet,
  transaction, both original child rows, both receipts, and confirmed
  queue are intact.
- At cancellation, the actual Room query callback signals the INSERT
  attempt, blocks it, and the test requests cancellation before releasing
  the latch. Assert those same live state invariants after joining.
- Successful retry restores the original backup wallet, same-ID
  transaction and only the exported split child; both previous receipts
  and confirmed queue row must be gone. The receipt FK cascades when the
  old transaction is deleted, even when a new transaction later reuses
  its numeric ID.
- Execute both actual Robolectric/Room tests in Full and Play. A passing
  independent SQLite probe is not execution of either Kotlin test.

## Remaining integration risks (HOLD production)

The receipt invalidation assertion does **not** prove outstanding old UI
drafts cannot submit after a restore that reuses transaction IDs. A
matching receipt is gone after successful replacement; a stale
`requestId` with a numerically reused parent ID may be treated as a new
request. Require a separately reviewed restore/draft generation boundary
or equivalent stale-request rejection before claiming cross-restore
idempotency. Do not fabricate receipts or preserve old receipts across a
different financial snapshot.

#89 still requires persistent account/owner fencing and a barrier against
in-flight old-account operations across the restore commit. The local
SQL unresolved-status guard is not such a barrier. Preferences/categories
are separate stores; Room relational rollback alone cannot establish
cross-store all-or-nothing recovery. Preserve these unresolved gates and
do not add speculative production mutation behavior in this test change.

Independent offline SQLite 14-schema controls completed on synthetic data:
exact marker failure after DELETEs and rollback preserved five live table
snapshots; successful same-ID replacement removed both receipts and queue,
retained only exported child, and passed integrity/FK checks; explicit SQL
transaction rollback after the first restore write also preserved state and
retry succeeded. The last check is native SQLite transaction behavior, not
coroutine cancellation. No production data, service credentials, or
Android-device acceptance were used.
