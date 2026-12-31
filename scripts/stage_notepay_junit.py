#!/usr/bin/env python3
"""Stage only exact, validated connected-test JUnit XML for CI artifact upload."""
import argparse
from collections import Counter
import os
from pathlib import Path
import re
import sys
import tempfile
import xml.etree.ElementTree as ET


PROFILES = {"standard", "viewport-320", "viewport-840"}
MAX_XML_BYTES = 4 * 1024 * 1024
MAX_TOTAL_BYTES = 24 * 1024 * 1024
MAX_REPORT_FILES = 64
JUNIT_ELEMENTS = {"testsuites", "testsuite", "properties", "property", "testcase",
                  "failure", "error", "skipped", "system-out", "system-err"}
# Accept the normal AGP UTF-8 declaration (single/double quotes, optional standalone).
# No alternate declared encoding or unexamined declaration fields are allowed.
XML_DECLARATION = re.compile(
    r"""\A<\?xml\s+version\s*=\s*(?:"1\.0"|'1\.0')"""
    r"""(?:\s+encoding\s*=\s*(?:"(?i:UTF-8)"|'(?i:UTF-8)'))?"""
    r"""(?:\s+standalone\s*=\s*(?:"(?:yes|no)"|'(?:yes|no)'))?\s*\?>"""
)
NEGATIVE_MARKERS = ("NOTEPAY_REDUCER_FIXTURE_SUFFIX", "NotePayFixture")
RAW_LOGCAT_LINE = re.compile(
    r"(?:^|\n)\s*(?:[VDIWEFA]/[^\r\n]+\(\s*\d+\):|"
    r"\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+[VDIWEFA]\s+[^\r\n]+:)"
)


class StageError(Exception):
    """Fixed diagnostics only. Never echo source XML, paths or parser exceptions."""


def require(condition, message):
    if not condition:
        raise StageError(message)


def check_diagnostic_text(value):
    require(not any(marker in value for marker in NEGATIVE_MARKERS),
            "JUnit contains diagnostic negative-control marker")
    require(RAW_LOGCAT_LINE.search(value) is None, "JUnit contains raw logcat-shaped text")


def validate_report(data):
    require(len(data) <= MAX_XML_BYTES, "JUnit XML exceeds per-file size limit")
    try:
        text = data.decode("utf-8-sig", errors="strict")
    except UnicodeDecodeError:
        raise StageError("JUnit XML must be UTF-8") from None
    require("\x00" not in text, "JUnit XML must be UTF-8")
    declaration = XML_DECLARATION.match(text)
    body = text[declaration.end():] if declaration else text
    # ElementTree's default parser drops comments and PIs. Because we stage the
    # original bytes, reject these hidden channels before parsing, including an
    # unapproved XML declaration/encoding. Do not silently discard their text.
    require("<!--" not in body, "JUnit XML comments are not allowed")
    require("<?" not in body, "JUnit XML processing instruction or declaration is not allowed")
    require("<!DOCTYPE" not in body.upper(), "JUnit document type is not allowed")
    check_diagnostic_text(text)
    try:
        root = ET.fromstring(text)
    except (ET.ParseError, ValueError):
        raise StageError("Malformed JUnit XML") from None
    require(root.tag in {"testsuites", "testsuite"}, "Unexpected JUnit root")
    suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
    counts = Counter(tests=0, failures=0, errors=0, skipped=0)
    for suite in suites:
        cases = suite.findall("testcase")
        actual = {
            "tests": len(cases),
            "failures": sum(case.find("failure") is not None for case in cases),
            "errors": sum(case.find("error") is not None for case in cases),
            "skipped": sum(case.find("skipped") is not None for case in cases),
        }
        try:
            declared = {key: int(suite.get(key, "0")) for key in actual}
        except ValueError:
            raise StageError("Invalid JUnit testcase count") from None
        require(declared == actual, "JUnit testcase status/count mismatch")
        counts.update(actual)
    require(counts["tests"] == len(list(root.iter("testcase"))), "Unexpected nested JUnit testcase")
    for node in root.iter():
        require(node.tag in JUNIT_ELEMENTS, "Unexpected JUnit XML element")
        if node.tag in {"system-out", "system-err"}:
            require(not any(text.strip() for text in node.itertext()), "JUnit contains embedded output stream")
        for value in [node.text or "", node.tail or "", *node.attrib.values()]:
            check_diagnostic_text(value)
    return counts


def stage_reports(source, output, require_complete=False):
    """Validate before staging; preserve bytes and names, including failed test XML."""
    require(not output.exists() and not output.is_symlink(), "JUnit staging output already exists")
    require(not source.is_symlink(), "JUnit source directory is a symlink")
    for profile in PROFILES:
        require(not (source / profile).is_symlink(), "JUnit profile directory is a symlink")

    reports = {}
    counts = {}
    total_bytes = 0
    candidates = []
    for path in source.rglob("*.xml"):
        require(len(candidates) < MAX_REPORT_FILES, "JUnit report file count exceeds limit")
        candidates.append(path)
    for path in sorted(candidates):
        relative = path.relative_to(source)
        require(len(relative.parts) == 2 and relative.parts[0] in PROFILES
                and path.name.startswith("TEST-") and path.is_file() and not path.is_symlink(),
                "Unexpected JUnit report path or file type")
        limit = min(MAX_XML_BYTES, MAX_TOTAL_BYTES - total_bytes)
        # Read at most the allowed bytes plus one, even if the file grows after stat.
        require(path.stat().st_size <= limit, "JUnit XML exceeds staging size limits")
        with path.open("rb") as report_file:
            data = report_file.read(limit + 1)
        require(len(data) <= limit, "JUnit XML exceeds staging size limits")
        total_bytes += len(data)
        count = validate_report(data)
        reports[relative] = data
        counts.setdefault(relative.parts[0], Counter()).update(count)

    if require_complete:
        require(set(counts) == PROFILES and all(count["tests"] > 0 for count in counts.values()),
                "Successful instrumentation requires all three nonempty JUnit profiles")
    if not reports:
        print("No JUnit XML available; original instrumentation result remains authoritative.")
        return 0, 0

    require(not output.parent.is_symlink(), "JUnit staging parent is a symlink")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="notepay-junit-", dir=output.parent) as temp:
        staging = Path(temp) / "reports"
        staging.mkdir()
        for relative, data in reports.items():
            destination = staging / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(data)
        files = {path.relative_to(staging): path for path in staging.rglob("*") if path.is_file()}
        require(set(files) == set(reports) and all(not path.is_symlink() for path in files.values()),
                "JUnit staging contains unexpected files")
        require(all(path.read_bytes() == reports[relative] for relative, path in files.items()),
                "Staged JUnit bytes differ from source")
        os.rename(staging, output)
    total = sum(count["tests"] for count in counts.values())
    for profile, count in sorted(counts.items()):
        print(f"JUnit staged {profile}: tests={count['tests']}, failures={count['failures']}, "
              f"errors={count['errors']}, skipped={count['skipped']}")
    print(f"PASS: staged XML-only JUnit reports: {len(reports)} files; {total} testcases.")
    return len(reports), total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--require-complete", action="store_true")
    args = parser.parse_args()
    try:
        stage_reports(args.source, args.output, args.require_complete)
    except StageError as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    except (OSError, ValueError):
        print("FAIL: JUnit report staging failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
