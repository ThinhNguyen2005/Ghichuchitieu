import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from stage_notepay_junit import MAX_XML_BYTES, StageError, stage_reports, validate_report


def report(name="syntheticTest", detail=""):
    failure = 1 if "<failure" in detail else 0
    return (
        f'<testsuites><testsuite tests="1" failures="{failure}"><testcase classname="SyntheticFixture" '
        f'name="{name}">{detail}</testcase></testsuite></testsuites>'
    ).encode()


class JUnitValidationTest(unittest.TestCase):
    def test_count_and_failure_detail_preserved(self):
        counts = validate_report(report(detail='<failure message="synthetic expected failure"/>'))
        self.assertEqual(dict(counts), {"tests": 1, "failures": 1, "errors": 0, "skipped": 0})

    def test_utf8_bom_and_actual_agp_declaration_preserve_original_validation(self):
        data = b"<?xml version='1.0' encoding='UTF-8' ?>" + report()
        self.assertEqual(validate_report(data)["tests"], 1)
        self.assertEqual(validate_report(b"\xef\xbb\xbf" + data)["tests"], 1)

    def test_hidden_xml_channels_alternate_encoding_and_size_fail_closed(self):
        cases = (
            b"<!-- NOTEPAY_REDUCER_FIXTURE_SUFFIX -->" + report(),
            b"<?diagnostic raw-log-fixture?>" + report(),
            b"<?xml version='1.0' encoding='ISO-8859-1'?>" + report(),
            b"<?xml version='1.0' encoding='UTF-16'?>" + report(),
            (report().decode()).encode("utf-16"),
            (report().decode()).encode("utf-16-le"),
            b"<testsuites>\xff</testsuites>",
            b" " * (MAX_XML_BYTES + 1),
            report(detail="<failure>&#78;OTEPAY_REDUCER_FIXTURE_SUFFIX</failure>"),
        )
        for data in cases:
            with self.subTest(size=len(data)), self.assertRaises(StageError):
                validate_report(data)

    def test_raw_streams_markers_and_invalid_xml_fail_closed(self):
        for data in (
            b"<broken",
            b"<logcat/>",
            b"<!DOCTYPE testsuites><testsuites/>",
            b'<testsuite tests="2"><testcase/></testsuite>',
            report(detail="<system-out>raw output</system-out>"),
            report(detail="<system-err>raw output</system-err>"),
            report(detail='<x:system-out xmlns:x="urn:fixture">raw output</x:system-out>'),
            report(detail="<unexpected>raw output</unexpected>"),
            report(detail="<failure>NOTEPAY_REDUCER_FIXTURE_SUFFIX</failure>"),
            report(detail="<failure>NotePayFixture</failure>"),
            report(detail="<failure>\nI/SyntheticTag( 123): raw fixture\n</failure>"),
            report(detail="<failure>\n12-31 10:11:12.000  123  123 I SyntheticTag: raw fixture\n</failure>"),
        ):
            with self.subTest(data=data), self.assertRaises(StageError):
                validate_report(data)


class JUnitStagingTest(unittest.TestCase):
    def test_realistic_agp_extra_artifacts_ignored_exact_profile_xml_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "source"
            output = Path(tmp) / "staged"
            expected = {}
            for profile in ("standard", "viewport-320", "viewport-840"):
                directory = root / profile
                directory.mkdir(parents=True)
                name = "TEST-test(AVD) - 14-_app-full.xml"
                data = report(name=f"synthetic{profile}")
                (directory / name).write_bytes(data)
                expected[Path(profile) / name] = data
                for filename in ("logcat-synthetic.txt", "test-result.pb", "device-info.pb",
                                 "test-result.textproto", "test-result.log", "index.html", "failure.png"):
                    (directory / filename).write_text("NOTEPAY_REDUCER_FIXTURE_SUFFIX")
            self.assertEqual(stage_reports(root, output, require_complete=True), (3, 3))
            actual = {path.relative_to(output): path.read_bytes()
                      for path in output.rglob("*") if path.is_file()}
            self.assertEqual(actual, expected)

    def test_partial_failure_xml_preserved_and_success_requires_all_profiles(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "source"
            standard = root / "standard"
            standard.mkdir(parents=True)
            data = report(detail='<failure message="synthetic expected failure"/>')
            (standard / "TEST-synthetic.xml").write_bytes(data)
            output = Path(tmp) / "staged"
            with self.assertRaises(StageError):
                stage_reports(root, output, require_complete=True)
            self.assertFalse(output.exists())
            self.assertEqual(stage_reports(root, output), (1, 1))
            self.assertEqual((output / "standard/TEST-synthetic.xml").read_bytes(), data)

    def test_bad_report_prevents_partial_output_and_empty_is_explicit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, output = Path(tmp) / "source", Path(tmp) / "staged"
            self.assertEqual(stage_reports(root, output), (0, 0))
            self.assertFalse(output.exists())
            directory = root / "standard"
            directory.mkdir(parents=True)
            (directory / "TEST-valid.xml").write_bytes(report())
            (directory / "TEST-invalid.xml").write_bytes(report(detail="<system-out>raw</system-out>"))
            with self.assertRaises(StageError):
                stage_reports(root, output)
            self.assertFalse(output.exists())

    def test_report_size_and_count_limits_fail_before_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, output = Path(tmp) / "source", Path(tmp) / "staged"
            directory = root / "standard"
            directory.mkdir(parents=True)
            (directory / "TEST-a.xml").write_bytes(report("a"))
            (directory / "TEST-b.xml").write_bytes(report("b"))
            for limits in ({"MAX_XML_BYTES": 16}, {"MAX_TOTAL_BYTES": len(report("a")) + 1},
                           {"MAX_REPORT_FILES": 1}):
                with self.subTest(limits=limits), patch.multiple("stage_notepay_junit", **limits):
                    with self.assertRaises(StageError):
                        stage_reports(root, output)
                    self.assertFalse(output.exists())

    def test_unexpected_xml_and_symlink_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            root, output = Path(tmp) / "source", Path(tmp) / "staged"
            directory = root / "standard"
            directory.mkdir(parents=True)
            wrong = root / "TEST-unexpected.xml"
            wrong.write_bytes(report())
            with self.assertRaises(StageError):
                stage_reports(root, output)
            wrong.unlink()
            external = Path(tmp) / "external.xml"
            external.write_bytes(report())
            (directory / "TEST-symlink.xml").symlink_to(external)
            with self.assertRaises(StageError):
                stage_reports(root, output)
            self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
