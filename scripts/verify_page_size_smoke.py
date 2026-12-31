#!/usr/bin/env python3
"""Require every expected page-size smoke case to actually pass on a connected emulator."""
import argparse
import xml.etree.ElementTree as ET
from pathlib import Path

CLASS = "com.notepay.PageSizeSmokeTest"
EXPECTED = {
    "appLaunchesOnExpectedPageSize",
    "roomPersistsAndReadsSyntheticWallet",
    "mlKitTextRecognitionClientInitializes",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("junit_directory", type=Path)
    args = parser.parse_args()
    passed = set()
    for path in args.junit_directory.rglob("*.xml"):
        for case in ET.parse(path).iter("testcase"):
            if case.get("classname") != CLASS:
                continue
            name = case.get("name")
            if name in passed or any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                raise SystemExit(f"Failing, skipped or duplicate 16 KiB smoke case: {name}")
            passed.add(name)
    if passed != EXPECTED:
        raise SystemExit(f"Expected exactly {sorted(EXPECTED)}; passed {sorted(passed)}")
    print(f"Executed and passed all {len(passed)} expected Android smoke cases.")


if __name__ == "__main__":
    main()
