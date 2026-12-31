"""Review gate for owner/epoch-sensitive UI and background financial entrypoints.

This conservative source inventory is *not* a Kotlin data-flow proof. It makes
new/moved financial entrypoints and any edit to a listed file require explicit
review. Never regenerate the manifest merely to turn CI green.
"""
from __future__ import annotations

import hashlib
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
SRC = ROOT / "app/src/main/java/com/notepay"
MANIFEST = ROOT / "docs/sync/v15-origin-inventory.json"

REPOSITORIES = (
    "WalletRepository", "TransactionRepository", "DebtRepository", "BillSplitRepository",
    "SubscriptionRepository", "CategoryRepository", "SharedWalletRepository",
)
USE_CASES = (
    "AddTransactionUseCase", "DeleteTransactionUseCase", "CreateDebtUseCase",
    "RecordDebtPaymentUseCase", "DeleteDebtUseCase", "SettleBillSplitsUseCase",
    "TransferBetweenWalletsUseCase",
)
FINANCIAL_TYPES = re.compile(r"\b(?:" + "|".join(REPOSITORIES + USE_CASES) + r")\b")
# Detect direct access violations regardless of receiver aliases.
RAW = re.compile(r"\b(?:NotePayDatabase|\w+Dao|Scoped(?:Wallet|Transaction|Debt|BillSplit)Access)\b")
ORIGIN = re.compile(r"\b(?:LedgerUiOrigin|LedgerAuthority|ScopedReportLedger|RestoreCoordinator)\b")
RESTORE_SETTINGS = re.compile(r"\b(?:AppSettingsDataStore|AiSettingsDataStore|AutoCaptureSettingsDataStore)\b")


def inventory() -> tuple[dict[str, dict], list[str]]:
    output = {}
    violations = []
    # User-triggered surfaces + worker and OS ingress (trusted background actor
    # paths are reviewed separately; no broad exception for worker code).
    roots = [SRC / name for name in ("feature", "core", "worker", "notification")]
    roots += [ROOT / f"app/src/{flavor}/java/com/notepay" for flavor in ("full", "play")]
    files = sorted({SRC / "MainActivity.kt"} | {path for base in roots if base.exists() for path in base.rglob("*.kt")})
    for path in files:
        body = path.read_text(encoding="utf-8")
        rel = path.relative_to(ROOT).as_posix()
        feature = "/feature/" in path.as_posix()
        reasons = []
        if FINANCIAL_TYPES.search(body):
            reasons.append("financial port")
        if ORIGIN.search(body):
            reasons.append("authority/restore/export")
        if feature and ("hiltViewModel" in body or re.search(r"\b(?:onDelete|onUndo|onSave|onConfirm|onSubmit|onTransfer|onRenew|onImport|onExport)\b", body)):
            reasons.append("user callback/sheet/navigation ownership")
        if path.name in ("MainActivity.kt", "NotePayNavHost.kt") or "/service/" in rel:
            reasons.append("UI/OS ingress")
        if RESTORE_SETTINGS.search(body):
            reasons.append("restore-sensitive device settings")
        if not feature and RAW.search(body):
            reasons.append("internal worker/OS ledger access")
        if feature and RAW.search(body):
            # The source tree has no licensed direct feature-layer Room port.
            # If a specific safe exception is needed, review and document it.
            violations.append(rel + ": direct database/DAO access in feature layer")
        if reasons:
            output[rel] = {
                "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "reason": reasons,
            }
    return output, violations


def main() -> int:
    actual, violations = inventory()
    if len(sys.argv) > 1 and sys.argv[1] == "--inspect":
        print(json.dumps(actual, indent=2, sort_keys=True))
        for item in violations:
            print(item, file=sys.stderr)
        return bool(violations)
    expected = json.loads(MANIFEST.read_text(encoding="utf-8"))
    for name in sorted(set(actual) | set(expected)):
        if name not in expected:
            violations.append(f"NEW review-sensitive source: {name}")
        elif name not in actual:
            violations.append(f"REMOVED/MOVED review-sensitive source: {name}")
        elif actual[name] != expected[name]:
            violations.append(f"CHANGED review-sensitive source: {name}")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        print("Review original UI/OS trigger, exact permit at commit and deferred retry, then approve inventory diff.",
              file=sys.stderr)
        return 1
    print(f"Reviewed source inventory unchanged: {len(actual)} files (not runtime verification).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
