"""Verify executed variant coverage and report only checked-in domain/data sources."""

import argparse
from collections import Counter
from pathlib import Path
import re
from xml.etree import ElementTree as ET

LAYERS = ("domain", "data")
METRICS = ("LINE", "BRANCH", "INSTRUCTION")
ROOM_TEST_CLASS = "com.notepay.data.local.DatabaseMigrationTest"


def verify_junit(directory):
    totals = Counter()
    room_tests = 0
    for path in sorted(directory.glob("TEST-*.xml")):
        suite = ET.parse(path).getroot()
        cases = suite.findall("testcase")
        if suite.tag != "testsuite" or len(cases) != int(suite.attrib["tests"]):
            raise ValueError(f"Incomplete JUnit suite: {path}")
        for case in cases:
            totals["total"] += 1
            if case.find("failure") is not None or case.find("error") is not None:
                totals["failed"] += 1
            elif case.find("skipped") is not None:
                totals["skipped"] += 1
            else:
                totals["passed"] += 1
                if case.get("classname") == ROOM_TEST_CLASS:
                    room_tests += 1
        if any(int(suite.get(state, "0")) for state in ("failures", "errors")):
            raise ValueError(f"JUnit suite failed: {path}")
    if not totals["passed"] or totals["failed"]:
        raise ValueError(f"Expected a successful, executed JUnit suite in {directory}: {dict(totals)}")
    if not room_tests:
        raise ValueError(f"No passing API 34 Robolectric Room migration tests in {directory}")
    return totals, room_tests


def owned_sources(source_root, flavor):
    sources = {layer: set() for layer in LAYERS}
    for source_set in ("main", flavor, "debug", f"{flavor}Debug"):
        for language in ("java", "kotlin"):
            language_root = source_root / source_set / language
            for layer in LAYERS:
                package_root = language_root / "com" / "notepay" / layer
                for source in package_root.rglob("*"):
                    if source.is_file() and source.suffix in (".kt", ".java"):
                        relative = source.relative_to(language_root)
                        sources[layer].add((relative.parent.as_posix(), source.name))
    return sources


def summarize_coverage(report, variant, sources):
    root = ET.parse(report).getroot()
    if root.tag != "report" or root.get("name") != variant or root.find("sessioninfo") is None:
        raise ValueError(f"Missing JaCoCo execution session for {variant}: {report}")

    metrics = {layer: Counter() for layer in LAYERS}
    migration_covered = False
    for package in root.findall("package"):
        package_name = package.attrib["name"]
        for layer in LAYERS:
            for source in package.findall("sourcefile"):
                identity = (package_name, source.attrib["name"])
                if identity not in sources[layer]:
                    continue
                for counter in source.findall("counter"):
                    metric = counter.attrib["type"]
                    if metric not in METRICS:
                        continue
                    covered = int(counter.attrib["covered"])
                    missed = int(counter.attrib["missed"])
                    metrics[layer][f"{metric}_covered"] += covered
                    metrics[layer][f"{metric}_missed"] += missed
                    if identity == ("com/notepay/data/local", "NotePayDatabase.kt") and metric == "LINE":
                        migration_covered = covered > 0
            for klass in package.findall("class"):
                if (package_name, klass.get("sourcefilename")) not in sources[layer]:
                    continue
                counter = klass.find("counter[@type='CLASS']")
                if counter is not None:
                    metrics[layer]["CLASS_covered"] += int(counter.attrib["covered"])
                    metrics[layer]["CLASS_missed"] += int(counter.attrib["missed"])

    for layer, counts in metrics.items():
        if not all(counts[f"{metric}_covered"] > 0 for metric in ("LINE", "CLASS")):
            raise ValueError(f"Missing measured {layer} code execution for {variant}: {report}")
    if not migration_covered:
        raise ValueError(f"No covered lines in the Room migration source for {variant}: {report}")
    return metrics


def display(counts, metric):
    covered = counts[f"{metric}_covered"]
    total = covered + counts[f"{metric}_missed"]
    return f"{covered}/{total} ({covered / total:.1%})" if total else "N/A (0/0)"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("flavor", choices=("full", "play"))
    parser.add_argument("sha", help="Exact Git SHA tested")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-f0-9]{40}", args.sha):
        parser.error("sha must be a full Git commit SHA")

    app = Path(__file__).resolve().parents[1] / "app"
    variant = f"{args.flavor}Debug"
    capitalized = f"{args.flavor.title()}Debug"
    test_task = f"test{capitalized}UnitTest"
    report_task = f"create{capitalized}UnitTestCoverageReport"
    try:
        junit, room = verify_junit(app / "build" / "test-results" / test_task)
        report = app / "build" / "reports" / "coverage" / "test" / args.flavor / "debug" / "report.xml"
        counts = summarize_coverage(report, variant, owned_sources(app / "src", args.flavor))
    except (OSError, ET.ParseError, KeyError, ValueError) as err:
        parser.exit(1, f"Coverage evidence rejected: {err}\n")

    print(f"### `{variant}` domain/data JVM coverage\n")
    print(f"- Git SHA: `{args.sha}`")
    print(f"- Command: `bash gradlew -Pnotepay.enableUnitTestCoverage=true --no-build-cache :app:{report_task}`")
    print(f"- JUnit: {junit['passed']} passed, {junit['failed']} failed, {junit['skipped']} skipped "
          f"({room} passing Robolectric API 34 Room migration tests).\n")
    print("| Layer | Lines | Branches | Instructions | Classes |")
    print("| --- | ---: | ---: | ---: | ---: |")
    for layer in LAYERS:
        cells = " | ".join(display(counts[layer], metric) for metric in (*METRICS, "CLASS"))
        print(f"| {layer} | {cells} |")
    print("\nJaCoCo JVM baseline, with fixture data. Not device, network-provider or production coverage.\n")


if __name__ == "__main__":
    main()
