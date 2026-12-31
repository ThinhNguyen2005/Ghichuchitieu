import importlib.util
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile, ZipInfo

spec = importlib.util.spec_from_file_location("pilot", Path(__file__).with_name("notepay-gradle-cache.py"))
pilot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pilot)


class HarnessControls(unittest.TestCase):
    def test_normalizes_archive_order_compression_timestamp_and_signature_metadata(self):
        with tempfile.TemporaryDirectory() as root:
            old, new = Path(root) / "old.apk", Path(root) / "new.apk"
            for path, rows in [
                (old, [("AndroidManifest.xml", "manifest"), ("classes.dex", "classes"), ("META-INF/A.RSA", "sig-a")]),
                (new, [("META-INF/B.SF", "sig-b"), ("classes.dex", "classes"), ("AndroidManifest.xml", "manifest")]),
            ]:
                with ZipFile(path, "w") as output:
                    for name, data in rows:
                        output.writestr(name, data)
            self.assertEqual(pilot.payload_digest(old), pilot.payload_digest(new))
            with ZipFile(new, "a") as output:
                output.writestr("assets/changed.txt", "a real payload change")
            self.assertNotEqual(pilot.payload_digest(old), pilot.payload_digest(new))

    def test_retains_non_signing_meta_inf(self):
        with tempfile.TemporaryDirectory() as root:
            paths = [Path(root) / f"{i}.apk" for i in range(2)]
            for i, path in enumerate(paths):
                with ZipFile(path, "w") as output:
                    output.writestr("META-INF/runtime.properties", str(i))
            self.assertNotEqual(pilot.payload_digest(paths[0]), pilot.payload_digest(paths[1]))

    def test_entry_diagnostics_separate_packaging_from_real_content(self):
        with tempfile.TemporaryDirectory() as root:
            first, second = Path(root) / "one.apk", Path(root) / "two.apk"
            for path, year, data in [(first, 2020, "old"), (second, 2021, "new")]:
                with ZipFile(path, "w") as archive:
                    archive.writestr(ZipInfo("resources.arsc", (year, 1, 1, 0, 0, 0)), "same")
                    archive.writestr("classes.dex", data)
                    archive.writestr("META-INF/CERT.RSA", str(year))
            a, old = pilot.apk_inventory(first)
            b, new = pilot.apk_inventory(second)
            difference = pilot.entry_difference(old, new)
            self.assertNotEqual(a, b)
            self.assertEqual(difference["changed_content_count"], 1)
            self.assertEqual(difference["packaging_only_count"], 1)
            self.assertEqual(difference["content_differences"][0]["entry"], "classes.dex")
            self.assertNotIn("META-INF/CERT.RSA", old)
            self.assertEqual(difference["content_differences"][0]["expected"]["size"], 3)

    def test_javap_diagnostic_keeps_symbolic_operands_and_omits_filesystem_headers(self):
        before = "Classfile /tmp/first/My.class\n  Last modified yesterday\n  SHA-256 checksum abc\n  3: ldc #23 // int 12\n  5: ireturn\n"
        same = before.replace("/tmp/first", "/tmp/second").replace("#23", "#481")
        changed = same.replace("// int 12", "// int 13")
        a = pilot.canonical_javap(before, instructions=True)
        b = pilot.canonical_javap(same, instructions=True)
        c = pilot.canonical_javap(changed, instructions=True)
        self.assertEqual(a, b)
        self.assertNotEqual(a, c)
        self.assertNotEqual(pilot.canonical_javap(before), pilot.canonical_javap(same))
        delta = pilot.javap_delta(a, c)
        self.assertFalse(delta["equal"])
        self.assertEqual(delta["changed_opcode_lines"], {"ldc": 2})
        self.assertNotIn("int 13", str(delta))
        self.assertNotIn("/tmp/", str(delta))

    def test_javap_metadata_difference_is_not_instruction_equivalence_proof(self):
        instructions = "Compiled from \"Test.kt\"\n  0: return\n"
        verbose = instructions + "LineNumberTable:\n  line 10: 0\n"
        other = verbose.replace("line 10", "line 11")
        self.assertTrue(pilot.javap_delta(instructions, instructions)["equal"])
        self.assertFalse(pilot.javap_delta(verbose, other)["equal"])

    def test_collects_task_outcomes_only_when_tasks_report_them(self):
        log = "> Task :app:compileFullDebugKotlin\n> Task :app:kspFullDebugKotlin FROM-CACHE\n> Task :app:test UP-TO-DATE\n"
        self.assertEqual(pilot.outputs(log), {
            ":app:compileFullDebugKotlin": "EXECUTED",
            ":app:kspFullDebugKotlin": "FROM-CACHE",
            ":app:test": "UP-TO-DATE",
        })

    def test_profile_is_strict_about_evidence(self):
        html = '<td>Configuring Projects</td>\n<td class="numeric">1m3.250s</td>'
        self.assertEqual(pilot.phase_seconds(html, "Configuring Projects"), 63.25)
        self.assertEqual(pilot.phase_seconds(html.replace("1m3.250s", "0s"), "Configuring Projects"), 0)
        with self.assertRaises(ValueError):
            pilot.phase_seconds("Build succeeded, but there is no profile", "Configuring Projects")

    def test_temporary_edit_restores_on_error(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "example"
            path.write_text("old")
            with self.assertRaises(RuntimeError), pilot.temporary_change(path, "old", "new"):
                self.assertEqual(path.read_text(), "new")
                raise RuntimeError("failed Gradle invocation")
            self.assertEqual(path.read_text(), "old")
            with self.assertRaises(ValueError):
                pilot.change_once("old old", "old", "new")


if __name__ == "__main__":
    unittest.main()
