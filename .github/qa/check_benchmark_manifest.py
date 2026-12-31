"""Verify merged/packaged manifests for an isolated benchmark and regular app."""
import argparse
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"


def check_lab(path, expected_package):
    root = ET.parse(path).getroot()
    assert root.attrib["package"] == expected_package
    assert expected_package in {"com.notepay.benchmark", "com.notepay.full.benchmark"}
    app = root.find("application")
    assert app is not None
    assert app.get(ANDROID + "debuggable", "false") == "false"
    assert app.get(ANDROID + "allowBackup") == "false"
    profile = app.find("profileable")
    assert profile is not None and profile.get(ANDROID + "shell") == "true"
    fixture = [
        item for item in app.findall("activity")
        if item.get(ANDROID + "name", "").endswith(".benchmark.BenchmarkFixtureActivity")
    ]
    assert len(fixture) == 1
    assert fixture[0].get(ANDROID + "exported") == "true"
    assert fixture[0].get(ANDROID + "permission") == "android.permission.DUMP"
    forbidden = {"android.permission.INTERNET", "android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS"}
    permissions = {
        el.get(ANDROID + "name")
        for el in root
        if el.tag in {"uses-permission", "uses-permission-sdk-23"}
    }
    assert not forbidden & permissions, forbidden & permissions
    print(f"PASS packaged benchmark manifest: {expected_package}, non-debug, shell profileable and DUMP-protected, offline")


def check_regular(path):
    root = ET.parse(path).getroot()
    assert not root.get("package", "").endswith(".benchmark")
    app = root.find("application")
    assert app is not None
    assert not any(
        item.get(ANDROID + "name", "").endswith(".benchmark.BenchmarkFixtureActivity")
        for item in app.findall("activity")
    )
    assert app.find("profileable") is None
    print("PASS ordinary merged manifest: fixture and profiling flag absent")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--lab", required=True, type=Path)
    parser.add_argument("--package", required=True)
    parser.add_argument("--regular", required=True, type=Path, nargs="+")
    args = parser.parse_args()
    check_lab(args.lab, args.package)
    for manifest in args.regular:
        check_regular(manifest)
