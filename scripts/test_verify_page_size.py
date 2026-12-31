"""Compile real ELF fixtures and test the gate with the real SDK zipalign."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

from verify_page_size import Gate


class NativeAlignmentTest(unittest.TestCase):
    def setUp(self):
        self.scratch = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.zipalign = os.environ.get("ZIPALIGN", "zipalign")
        self.gate = Gate(self.zipalign, "readelf", self.scratch, {})

    def fixture(self, align=16384, *, compression=ZIP_STORED, aligned=True, native=True):
        original = self.scratch / "unaligned.apk"
        with ZipFile(original, "w", compression=compression) as archive:
            archive.writestr("AndroidManifest.xml", "fixture")
            if native:
                binary = self.scratch / "fixture.so"
                subprocess.run(
                    ["gcc", "-x", "c", "-shared", "-nostdlib", f"-Wl,-z,max-page-size={align}",
                     "-o", str(binary), "-"],
                    input=b"int notepay_alignment_fixture(void) { return 1; }\n",
                    check=True,
                )
                archive.write(binary, "lib/x86_64/libfixture.so")
        if not aligned:
            return original
        output = self.scratch / "aligned.apk"
        subprocess.run(
            [self.zipalign, "-f", "-P", "16", "4", str(original), str(output)], check=True
        )
        return output

    def inspect(self, apk):
        return self.gate.inspect(apk, "Play APK fixture", "Play")

    def test_real_aligned_elf_and_apk_pass(self):
        self.assertEqual(len(self.inspect(self.fixture())), 1)
        self.assertFalse(self.gate.errors)
        self.assertIn("0x4000", "\n".join(self.gate.lines))

    def test_real_zip_unaligned_fails_without_elf_error(self):
        self.inspect(self.fixture(aligned=False))
        self.assertEqual(len(self.gate.errors), 1)
        self.assertIn("zipalign", self.gate.errors[0])

    def test_real_4k_elf_fails_even_with_aligned_zip(self):
        self.inspect(self.fixture(align=4096))
        self.assertTrue(self.gate.errors)
        self.assertTrue(all("ELF PT_LOAD" in error for error in self.gate.errors))

    def test_compressed_elf_is_still_checked(self):
        self.inspect(self.fixture(align=4096, compression=ZIP_DEFLATED))
        self.assertTrue(self.gate.errors)
        self.assertTrue(all("ELF PT_LOAD" in error for error in self.gate.errors))
        self.assertIn("native ZIP mapping N/A", "\n".join(self.gate.lines))

    def test_no_native_is_na_not_compatibility_claim(self):
        self.assertEqual(self.inspect(self.fixture(native=False)), [])
        self.assertFalse(self.gate.errors)
        self.assertIn("N/A: 0 .so entries", "\n".join(self.gate.lines))

    def test_malformed_or_missing_manifest_is_not_na(self):
        apk = self.scratch / "not-an-apk.zip"
        with ZipFile(apk, "w") as archive:
            archive.writestr("fake.txt", "fixture")
        self.inspect(apk)
        self.assertTrue(self.gate.errors)
        self.assertNotIn("N/A", "\n".join(self.gate.lines))

    def test_generated_apks_including_standalone_and_split_are_checked(self):
        apk = self.fixture()
        container = self.scratch / "generated.apks"
        with ZipFile(container, "w") as archive:
            archive.writestr("toc.pb", "fixture")
            archive.write(apk, "splits/base-x86_64.apk")
            archive.writestr("standalones/invalid.apk", "not an APK")
        entries = self.gate.inspect_split_archive(container)
        self.assertEqual(len(entries), 1)
        self.assertTrue(self.gate.errors)
        self.assertTrue(any("standalones/invalid.apk" in error for error in self.gate.errors))

    def test_apk_set_with_no_generated_apks_fails(self):
        container = self.scratch / "empty.apks"
        with ZipFile(container, "w") as archive:
            archive.writestr("toc.pb", "fixture")
        self.assertEqual(self.gate.inspect_split_archive(container), [])
        self.assertIn("no generated APK entries", self.gate.errors[-1])

    def test_aab_requires_matching_generated_native_splits_and_correct_config(self):
        library = self.inspect(self.fixture())[0]
        self.gate.verify_bundle_coverage([library], [], "PAGE_ALIGNMENT_16K")
        self.assertIn("missing x86_64/libfixture.so", self.gate.errors[-1])
        self.gate.verify_bundle_coverage([library], [library], "PAGE_ALIGNMENT_4K")
        self.assertIn("require PAGE_ALIGNMENT_16K", self.gate.errors[-1])
        self.gate.errors.clear()
        self.gate.verify_bundle_coverage([library], [library], "PAGE_ALIGNMENT_16K")
        self.assertFalse(self.gate.errors)


if __name__ == "__main__":
    unittest.main()
