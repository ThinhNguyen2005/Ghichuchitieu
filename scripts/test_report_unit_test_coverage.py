"""Parser regressions only; coverage evidence is produced by the real Gradle tests."""

from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from report_unit_test_coverage import owned_sources, summarize_coverage, verify_junit

JUNIT = """<testsuite tests="1" failures="0" errors="0">
  <testcase classname="com.notepay.data.local.DatabaseMigrationTest" name="fixture">%s</testcase>
</testsuite>"""


def source(package, filename, covered, missed):
    return f"""
    <package name="{package}">
      <class name="{package}/{filename.removesuffix('.kt')}" sourcefilename="{filename}">
        <counter type="CLASS" covered="{int(covered > 0)}" missed="{int(covered == 0)}"/>
      </class>
      <sourcefile name="{filename}">
        <counter type="LINE" covered="{covered}" missed="{missed}"/>
      </sourcefile>
    </package>"""


class CoverageEvidenceTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.junit = self.root / "TEST-fixture.xml"
        self.report = self.root / "report.xml"
        for name in (
            "main/java/com/notepay/data/local/NotePayDatabase.kt",
            "full/kotlin/com/notepay/domain/FullOnly.kt",
            "play/kotlin/com/notepay/domain/PlayOnly.kt",
        ):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()

    def write_report(self, variant="fullDebug", session=True, room_covered=2):
        self.report.write_text(
            f'<report name="{variant}">'
            + ('<sessioninfo id="fixture" start="0" dump="1"/>' if session else "")
            + source("com/notepay/domain", "FullOnly.kt", 3, 1)
            + source("com/notepay/domain", "PlayOnly.kt", 90, 10)
            + source("com/notepay/data/local", "NotePayDatabase.kt", room_covered, 3)
            + source("com/notepay/data/local", "NotePayDatabase_Impl.kt", 200, 0)
            + "</report>",
            encoding="utf-8",
        )

    def test_genuine_junit_results_are_counted(self):
        self.junit.write_text(JUNIT % "", encoding="utf-8")
        totals, room = verify_junit(self.root)
        self.assertEqual((1, 1, 0, 0, 1), (totals["total"], totals["passed"],
                         totals["failed"], totals["skipped"], room))

    def test_empty_all_skipped_and_failed_suites_are_rejected(self):
        with self.assertRaises(ValueError):
            verify_junit(self.root)
        for result in ("<skipped />", "<failure />", "<error />"):
            with self.subTest(result=result), self.assertRaises(ValueError):
                self.junit.write_text(JUNIT % result, encoding="utf-8")
                verify_junit(self.root)

    def test_other_passing_tests_cannot_substitute_for_room_suite(self):
        self.junit.write_text(
            (JUNIT % "").replace("com.notepay.data.local.DatabaseMigrationTest", "OtherTest"),
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "No passing API 34"):
            verify_junit(self.root)

    def test_only_checked_in_sources_for_the_requested_variant_are_counted(self):
        self.write_report()
        counts = summarize_coverage(self.report, "fullDebug", owned_sources(self.root, "full"))
        self.assertEqual(3, counts["domain"]["LINE_covered"])
        self.assertEqual(2, counts["data"]["LINE_covered"])
        self.assertEqual(1, counts["data"]["CLASS_covered"])

        self.write_report(variant="playDebug")
        counts = summarize_coverage(self.report, "playDebug", owned_sources(self.root, "play"))
        self.assertEqual(90, counts["domain"]["LINE_covered"])

    def test_mismatched_variant_missing_session_and_zero_data_coverage_are_rejected(self):
        self.write_report(variant="playDebug")
        with self.assertRaisesRegex(ValueError, "Missing JaCoCo execution session"):
            summarize_coverage(self.report, "fullDebug", owned_sources(self.root, "full"))
        self.write_report(session=False)
        with self.assertRaisesRegex(ValueError, "Missing JaCoCo execution session"):
            summarize_coverage(self.report, "fullDebug", owned_sources(self.root, "full"))
        self.write_report(room_covered=0)
        with self.assertRaisesRegex(ValueError, "Missing measured data code execution"):
            summarize_coverage(self.report, "fullDebug", owned_sources(self.root, "full"))


if __name__ == "__main__":
    unittest.main()
