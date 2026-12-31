#!/usr/bin/env python3
"""Strict proof that the opt-in lab class is defined only in the lab APK and one runner method passed."""
import argparse
import re
import struct
import zipfile
from pathlib import Path

DESCRIPTOR = b"Lcom/notepay/journey/ProductionLedgerJourneyTest;"

def require(ok, message):
    if not ok:
        raise ValueError(message)

def u32(data, offset):
    require(0 <= offset <= len(data) - 4, "DEX unsigned-int outside file")
    return struct.unpack_from("<I", data, offset)[0]

def table(data, count_offset, offset_offset, entry_size):
    count, offset = u32(data, count_offset), u32(data, offset_offset)
    require(count == 0 or (offset > 0 and offset + count * entry_size <= len(data)), "DEX table outside file")
    return count, offset

def descriptor(data, strings, string_index):
    count, offset = strings
    require(string_index < count, "DEX descriptor string index outside table")
    pos = u32(data, offset + 4 * string_index)
    # Skip the UTF-16 length encoded as ULEB128, then inspect exact descriptor bytes.
    for _ in range(5):
        require(pos < len(data), "DEX string_data outside file")
        octet = data[pos]
        pos += 1
        if octet < 0x80:
            break
    else:
        raise ValueError("Malformed DEX string_data length")
    end = data.find(b"\0", pos)
    require(end >= 0, "Unterminated DEX descriptor")
    return data[pos:end]

def count_definitions(data):
    require(len(data) >= 112 and re.fullmatch(rb"dex\n[0-9]{3}\0", data[:8]), "Not a standard DEX file")
    require(u32(data, 32) == len(data), "Unexpected DEX file length")
    require(u32(data, 36) >= 112 and u32(data, 40) == 0x12345678, "Unexpected DEX header")
    strings = table(data, 56, 60, 4)
    type_count, type_offset = table(data, 64, 68, 4)
    class_count, class_offset = table(data, 96, 100, 32)
    matches = 0
    for i in range(class_count):
        class_index = u32(data, class_offset + i * 32)
        require(class_index < type_count, "DEX class index outside type table")
        string_index = u32(data, type_offset + 4 * class_index)
        matches += descriptor(data, strings, string_index) == DESCRIPTOR
    return matches

def apk_definitions(path):
    with zipfile.ZipFile(path) as apk:
        entries = [n for n in apk.namelist() if re.fullmatch(r"classes(?:[2-9][0-9]*|1[0-9]+)?\.dex", n)]
        require(entries and len(entries) == len(set(entries)), "Missing or duplicate DEX entries")
        return sum(count_definitions(apk.read(name)) for name in entries)

def verify_runner(raw, expected):
    expected_class, expected_method = expected.split("#", 1)
    status = {}
    records = []
    terminations = []
    wanted_keys = {"class", "test", "numtests", "current"}
    for line in raw.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, separator, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            if separator and key in wanted_keys:
                require(key not in status, f"Duplicate runner status field: {key}")
                status[key] = value.strip()
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            records.append((int(line.split(":", 1)[1]), status))
            status = {}
        elif line.startswith("INSTRUMENTATION_CODE:"):
            terminations.append(int(line.split(":", 1)[1]))
    require(not status, "Unterminated instrumentation status")
    require([code for code, _ in records] == [1, 0], f"Expected exactly one start and one pass; observed {records}")
    for _, props in records:
        require(props == {"class": expected_class, "test": expected_method, "numtests": "1", "current": "1"}, f"Unexpected test status: {props}")
    require(terminations == [-1], f"Unexpected terminal instrumentation code: {terminations}")
    require(len(re.findall(r"^OK \(1 test\)\s*$", raw, re.MULTILINE)) == 1, "Missing/duplicate one-test success summary")
    require(not re.search(r"INSTRUMENTATION_FAILED|FAILURES!!!|INSTRUMENTATION_RESULT: shortMsg=", raw), "Runner reported failure")

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("dex", "result"))
    parser.add_argument("path", type=Path)
    parser.add_argument("expected")
    args = parser.parse_args()
    if args.mode == "dex":
        require(args.expected in {"absent", "present"}, "Unknown APK definition expectation")
        wanted = 1 if args.expected == "present" else 0
        observed = apk_definitions(args.path)
        require(observed == wanted, f"Expected {wanted} lab class definitions, got {observed}")
        print(f"Lab class definitions: {observed}")
    else:
        verify_runner(args.path.read_text(encoding="utf-8"), args.expected)
        print("Exactly one named method started and passed; no skipped/error status")

if __name__ == "__main__":
    main()
