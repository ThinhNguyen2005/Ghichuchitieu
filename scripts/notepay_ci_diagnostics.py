"""Reduce emulator logcat to counts of approved NotePay diagnostic codes."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import sys


LOGGER = Path(__file__).resolve().parents[1] / (
    "app/src/main/java/com/notepay/core/common/AppLogger.kt"
)
ENUM = re.compile(
    r"^internal enum class DiagnosticEvent\([^\n]+\) \{\n(?P<body>.*?)^\}", re.M | re.S
)
ENTRY = re.compile(r"\s*([A-Z][A-Z0-9_]*)(?:\(releaseError = true\))?,")
EVENT_LINE = re.compile(
    r"(?:[IE]/NotePayDiagnostic\s*\(\s*\d+\): |"
    r"\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+[IE]\s+NotePayDiagnostic\s*: )"
    r"([A-Z][A-Z0-9_]*)"
)


def read_allowlist(source):
    enum = ENUM.search(source)
    if not enum:
        raise ValueError("DiagnosticEvent declaration not found")
    codes = set()
    for line in enum["body"].splitlines():
        match = ENTRY.fullmatch(line)
        if not match or match[1] in codes:
            raise ValueError("Unexpected or duplicate DiagnosticEvent entry")
        codes.add(match[1])
    if not codes:
        raise ValueError("DiagnosticEvent declaration is empty")
    return codes


def summarize(lines, allowlist):
    counts = Counter()
    omitted = 0
    for line in lines:
        match = EVENT_LINE.fullmatch(line.rstrip("\r\n"))
        if match and match[1] in allowlist:
            counts[match[1]] += 1
        else:
            omitted += 1
    return {"event_counts": dict(sorted(counts.items())), "omitted_lines": omitted}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    codes = read_allowlist(LOGGER.read_text(encoding="utf-8"))
    result = summarize(sys.stdin, codes)
    args.output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
