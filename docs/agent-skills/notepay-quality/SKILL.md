---
name: notepay-quality
description: Use for NotePay code changes to audit the main diff, choose an approach for complex work, and challenge the finished patch.
---

# NotePay quality loop

1. **Trace.** Read the task, `AGENTS.md`, and relevant code. Compare the working diff with `main` using `scripts/dslop.ps1`. For each changed behavior, inspect its callers and tests; corroborate comments, catches, and nesting against executable code. Before behavioral cleanup, run focused tests and preserve the failing or passing evidence.
2. **Choose.** For complex or architectural changes, write down 2–3 viable approaches, compare their costs and failure modes, and cross-critique the leading option before editing. For small fixes, use the smallest root-cause change.
3. **Implement and attack.** Make the minimal complete patch. Then review the entire diff against `main` for edge cases, failure modes, excess length or complexity, and claims supported only by assumptions. Resolve findings or state why they do not apply. Run focused tests after behavioral changes and the appropriate `scripts/verify.ps1` mode; report skipped checks and report paths.
4. **Reset after two misses.** If two fixes fail under the same assumption, stop patching. List the assumption and both attempts, then test or question the assumption at its source before resuming.

Use PowerShell commands such as `./scripts/verify.ps1 -Mode Test -Flavor Full -TestFilter com.notepay.domain.model.MoneyTest`, `./scripts/verify.ps1 -Mode Check -Flavor Full`, and `./scripts/verify.ps1 -Mode Smoke -Flavor Full -DeviceId emulator-5554`. Run `./scripts/verify.ps1 -Mode Rls` only when local Supabase is available; it runs the repository's transactional RLS SQL against `127.0.0.1`. `dslop` compares final working-tree content with the base, including untracked files; staged content superseded by later edits is reviewed in its final form. Treat its candidates as heuristics and verify each finding in source. Follow the repository's Detekt guidance and fix real findings rather than suppressing them.
