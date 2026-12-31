import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

import inventory_release_provenance as inventory


def metadata(data):
    return {"sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)}


BANKS = b"synthetic bank metadata"
LOGO = b"synthetic logo PNG bytes"
INTER = b"synthetic inter font content"
FRAUNCES = b"synthetic fraunces font data differs"
VECTOR = b"synthetic compiled vector"
NOTICE = b"SYNTHETIC_PRIVATE_CONTENT_MARKER notice fixture"
DOC = b"synthetic combined attribution document"
SOURCES = {
    "bank_assets": {
        "assets/vietqr/banks.json": metadata(BANKS),
        "assets/vietqr/logos/TEST.png": metadata(LOGO),
    },
    "fonts": {"inter_variable.ttf": metadata(INTER), "fraunces_variable.ttf": metadata(FRAUNCES)},
    "notice_documents": {
        "docs/THIRD_PARTY_NOTICES.md": metadata(DOC),
        "docs/licenses/Inter-v4.1-OFL.txt": metadata(NOTICE),
    },
}


def archive(entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as z:
        for name, content in entries:
            z.writestr(name, content)
    data.seek(0)
    return zipfile.ZipFile(data)


def apk_entries():
    return [
        ("AndroidManifest.xml", b"compiled manifest fixture"),
        ("assets/vietqr/banks.json", BANKS),
        ("assets/vietqr/logos/TEST.png", LOGO),
        ("res/font/inter_variable.ttf", INTER),
        ("res/renamed.ttf", FRAUNCES),
        ("res/drawable/ic_google_logo.xml", VECTOR),
        ("META-INF/NOTICE.txt", b"synthetic other notice"),
        ("assets/ack.txt", NOTICE),
        ("okhttp3/internal/publicsuffix/NOTICE", b"synthetic public suffix notice"),
        ("classes.dex", b"synthetic code"),
    ]


class ArchiveInventoryTest(unittest.TestCase):
    def test_apk_exact_assets_renamed_font_and_alternate_notice_hash(self):
        with archive(apk_entries()) as z:
            result = inventory.archive_inventory(z, "apk", SOURCES, "declared")
        self.assertTrue(all(row["exact_source_match"] for row in result["bank_assets"]))
        self.assertEqual(result["unexpected_bank_assets"], [])
        self.assertEqual(result["fonts"]["inter_variable.ttf"]["exact_content_matches"][0]["sha256"],
                         metadata(INTER)["sha256"])
        renamed = result["fonts"]["fraunces_variable.ttf"]
        self.assertIsNone(renamed["named_entry"])
        self.assertEqual(renamed["exact_content_matches"], [{"entry": "res/renamed.ttf", **metadata(FRAUNCES)}])
        self.assertEqual(result["google_vector"]["named_package_entry"]["sha256"], metadata(VECTOR)["sha256"])
        self.assertEqual(result["exact_notice_document_matches"]["docs/licenses/Inter-v4.1-OFL.txt"],
                         [{"entry": "assets/ack.txt", **metadata(NOTICE)}])
        self.assertEqual(result["exact_notice_document_matches"]["docs/THIRD_PARTY_NOTICES.md"], [])
        self.assertEqual({row["entry"] for row in result["notice_candidates"]},
                         {"META-INF/NOTICE.txt", "assets/ack.txt", "okhttp3/internal/publicsuffix/NOTICE"})
        self.assertNotIn("SYNTHETIC_PRIVATE_CONTENT_MARKER", json.dumps(result))

    def test_bundle_paths_are_actual_nested_names_and_notice_root_normalizes(self):
        entries = [("base/manifest/AndroidManifest.xml", b"compiled manifest fixture")]
        for name, data in apk_entries()[1:]:
            prefix = "base/root/" if name.startswith(("META-INF/", "okhttp3/")) else "base/"
            entries.append((prefix + name, data))
        with archive(entries) as z:
            result = inventory.archive_inventory(z, "aab", SOURCES, "declared")
        self.assertTrue(all(row["exact_source_match"] for row in result["bank_assets"]))
        self.assertEqual(result["bank_assets"][0]["package"]["entry"], "base/assets/vietqr/banks.json")
        self.assertIn("base/root/META-INF/NOTICE.txt", {row["entry"] for row in result["notice_candidates"]})
        self.assertEqual(result["exact_notice_document_matches"]["docs/licenses/Inter-v4.1-OFL.txt"],
                         [{"entry": "base/assets/ack.txt", **metadata(NOTICE)}])

    def test_missing_wrong_and_extra_assets_remain_explicit_not_cleared(self):
        entries = [
            ("AndroidManifest.xml", b"fixture"),
            ("assets/vietqr/banks.json", BANKS),
            ("assets/vietqr/logos/OTHER.png", b"other logo"),
            ("res/font/inter_variable.ttf", b"x" * len(INTER)),
        ]
        with archive(entries) as z:
            result = inventory.archive_inventory(z, "apk", SOURCES, "not_found_in_recognized_resource_table")
        rows = {row["entry"]: row for row in result["bank_assets"]}
        self.assertIsNone(rows["assets/vietqr/logos/TEST.png"]["package"])
        self.assertFalse(rows["assets/vietqr/logos/TEST.png"]["exact_source_match"])
        self.assertEqual(result["unexpected_bank_assets"][0]["entry"], "assets/vietqr/logos/OTHER.png")
        self.assertEqual(result["fonts"]["inter_variable.ttf"]["exact_content_matches"], [])
        self.assertEqual(result["notice_candidates"], [])
        self.assertIsNone(result["google_vector"]["named_package_entry"])

    def test_duplicate_and_unsafe_paths_fail_closed(self):
        for entries, kind in (
            ([("AndroidManifest.xml", b"x"), ("../unsafe.txt", b"x")], "apk"),
            ([("AndroidManifest.xml", b"x"), ("/unsafe.txt", b"x")], "apk"),
            ([("AndroidManifest.xml", b"x"), ("bad\\path", b"x")], "apk"),
            ([("base/manifest/AndroidManifest.xml", b"x"), ("base/assets/test", b"1"),
              ("base/root/assets/test", b"2")], "aab"),
            ([("AndroidManifest.xml", b"x"), ("same", b"1"), ("same", b"2")], "apk"),
            ([("classes.dex", b"x")], "apk"),
        ):
            with self.subTest(kind=kind, entries=len(entries)), warnings.catch_warnings():
                warnings.simplefilter("ignore", UserWarning)
                with archive(entries) as z, self.assertRaises(inventory.InventoryError):
                    inventory.archive_inventory(z, kind, SOURCES, "declared")

    def test_member_bounds_and_notice_names(self):
        self.assertTrue(inventory.notice_candidate("META-INF/AL2.0"))
        self.assertTrue(inventory.notice_candidate("META-INF/DEPENDENCIES"))
        self.assertTrue(inventory.notice_candidate("res/raw/third_party_license_metadata"))
        self.assertTrue(inventory.notice_candidate("okhttp3/internal/publicsuffix/NOTICE"))
        self.assertFalse(inventory.notice_candidate("classes.dex"))
        with archive(apk_entries()) as z, patch.object(inventory, "MAX_MEMBER", 5):
            with self.assertRaises(inventory.InventoryError):
                inventory.archive_inventory(z, "apk", SOURCES, "declared")


class CompiledBindingTest(unittest.TestCase):
    def test_three_exact_package_hashes_bound_in_order(self):
        packages = [{"sha256": str(i) * 64} for i in (1, 2, 3)]
        report = "\n".join(
            f"PASS: {kind} unsigned, identity and merged manifest security checked; "
            f"exported={exports}, providers=4; SHA-256={p['sha256']}"
            for (kind, exports, _), p in zip(inventory.EXPECTED_COMPILED, packages)
        )
        inventory.verify_compiled_report(report, packages)
        with self.assertRaises(inventory.InventoryError):
            inventory.verify_compiled_report(report, packages[::-1])
        with self.assertRaises(inventory.InventoryError):
            inventory.verify_compiled_report(report.splitlines()[0], packages)

    def test_apk_probe_recognized_resource_table_and_exact_drawable(self):
        baseline = "spec resource 0x7f120001 com.notepay:xml/file_paths: flags=0"
        vector = "spec resource 0x7f080001 com.notepay:drawable/ic_google_logo: flags=0"
        with patch.object(inventory.subprocess, "run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = baseline + "\n" + vector
            self.assertEqual(inventory.probe_google("aapt", "bundletool", "apk", "apk", "com.notepay"), "declared")
            run.return_value.stdout = baseline
            self.assertEqual(inventory.probe_google("aapt", "bundletool", "apk", "apk", "com.notepay"),
                             "not_found_in_recognized_resource_table")
            run.return_value.stdout = vector
            with self.assertRaises(inventory.InventoryError):
                inventory.probe_google("aapt", "bundletool", "apk", "apk", "com.notepay")

    def test_bundle_probe_fails_on_unrecognized_output(self):
        with patch.object(inventory.subprocess, "run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = "Package 'com.notepay':\n  0x7f080001 - drawable/ic_google_logo\n"
            self.assertEqual(inventory.probe_google("aapt", "bundletool", "aab", "aab", "com.notepay"), "declared")
            run.return_value.stdout = "Package 'unreviewed':\n  0x7f080001 - drawable/ic_google_logo\n"
            with self.assertRaises(inventory.InventoryError):
                inventory.probe_google("aapt", "bundletool", "aab", "aab", "com.notepay")


class GraphFixtureTest(unittest.TestCase):
    def test_existing_graph_validator_and_exact_sanitized_graph(self):
        root = Path(__file__).resolve().parents[1]
        graph = {"components": ["example:fixture:1"], "edges": [
            {"from": ":app", "to": "example:fixture:1", "constraint": False}
        ]}
        data = {"repositories": {"plugins": [], "dependencies": ["https://repo.maven.apache.org/maven2"],
                                  "buildscript": ["UNREVIEWED_NON_MAVEN"], "project": []},
                "graphs": {name: graph for name in inventory.FLAVORS}}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "graph.json"
            path.write_text(json.dumps(data), encoding="utf-8")
            report = inventory.sanitized_graph(root, path)
            self.assertEqual(report["graphs"], data["graphs"])
            self.assertEqual(report["repositories"], data["repositories"])
            self.assertEqual(report["input_sha256"], metadata(path.read_bytes())["sha256"])
            data["repositories"]["project"] = ["https://fixture.invalid/private-token"]
            path.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaises(inventory.InventoryError):
                inventory.sanitized_graph(root, path)


if __name__ == "__main__":
    unittest.main()
