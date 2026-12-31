# Third-party assets and trademarks

## Distribution review

The audited `main` snapshot (`5d628a9`) has no root `LICENSE` file. The project owner has not confirmed a license in this audit. Third-party marks, fonts and notices must be evaluated independently; see [the provenance inventory](THIRD_PARTY_NOTICES.md).

The repository currently bundles bank logos and VietQR bank metadata in `app/src/main/assets/vietqr/` (`banks.json` plus `logos/*.png`), synced by `scripts/sync-vietqr-banks.ps1`. The standalone NAPAS and VietQR wordmarks that used to sit in `app/src/main/res/drawable/` (`logo_napas.png`, `logo_vietqr.png`) are no longer referenced by any screen and were removed. The remaining bank-logo assets have a manifest-level source and timestamp, but no recorded individual logo source URL, license, permission record, or attribution. The later [exact asset inventory](PROVENANCE_FOLLOWUP_97.md) records all 42 hashes.

Do not assume that finding a logo online grants redistribution rights. Bank names, NAPAS, VietQR, and their logos may be protected trademarks. This is not legal advice; obtain written permission or a confirmed license from each rights holder before shipping or publishing those image files.

## Recommended safe path

1. Before the next distribution, document permission for retained third-party logo PNGs or replace them in the shipped sources and artifacts. Decide separately whether any action on existing distributions or history is necessary.
2. Replace them in the open-source default build with generic Material icons and plain bank names. Keep any optional proprietary branding in a separate, untracked distribution overlay only after permission.
3. Add a `NOTICE` or attribution record for every retained third-party asset: filename, source URL, copyright owner, license/permission, version/date, and required attribution.
4. Do not imply endorsement, partnership, certification, or affiliation with banks, NAPAS, or VietQR.

## Other retained brand depictions

Removing standalone NAPAS/VietQR PNGs did **not** remove their visual marks: `VietQrCardRenderer.kt` draws a VietQR wordmark, center emblem and NAPAS 247 trust bar into both the displayed card and its externally shareable bitmap. Its bank-logo input also uses local bundled assets. This generated artwork and its branding implications need separate source/permission review; no claim of endorsement or certification. The custom `ic_google_logo.xml` vector is referenced in four account/sign-in locations. [Google Identity branding guidance](https://developers.google.com/identity/branding-guidelines) describes official assets and permitted sign-in presentation; review the exact resource and each context, rather than treat an app-drawn vector as project-original. No verified source/permission record for this vector was found. See the [follow-up inventory](PROVENANCE_FOLLOWUP_97.md).

## QR implementation

`VietQrGenerator.kt` creates an EMV-style payload locally; it does not call a VietQR service and does not use a third-party SDK. That code can remain open source, but the product must not claim official VietQR compatibility or certification unless that status is verified with the relevant operator. The generated QR should be presented as a payment request and users must verify bank, account, amount, and memo in their banking app.

## App icon

The launcher vectors in `res/drawable/` are project assets. Keep them original; this file does not declare a project license.

## Actual unsigned package inventory

[The current provenance follow-up](PROVENANCE_FOLLOWUP_97.md#current-main-and-actual-package-inventory-plan-distribution-hold) records exact source hashes and an audit-only inventory of the same unsigned Full/Play APK and Play AAB checked by the R8 gate. The inventory distinguishes bank files, generated QR marks, Google vector resources and source fonts; missing or present file/notice hashes do not establish permission or release clearance.
