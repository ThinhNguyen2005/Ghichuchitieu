#!/usr/bin/env python3
"""Compile small synthetic unsigned APKs to exercise the actual SDK XML decoder.

No app code, real data, keystore, artifact upload, installation or release operation.
"""
import argparse
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

import test_verify_release_security as fixtures
import verify_compiled_release as gate


def write_resource(root, name, content):
    path = root / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("aapt", "aapt2", "apkanalyzer", "android-jar"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    base = fixtures.CompiledManifestPolicyTest.fixture(True)
    base = base.replace("@ref/0x7f150002", "@xml/backup_rules").replace("@0x7f150001", "@xml/file_paths")
    cases = (
        ("positive", base, None),
        ("backup-enabled", base.replace('android:allowBackup="false"', 'android:allowBackup="true"'),
         "compiled allowBackup must explicitly be false"),
        ("unexpected-export", base.replace("</application>",
            '<service android:name="androidx.work.SyntheticUnexpectedExport" android:exported="true" '
            'android:permission="android.permission.DUMP"/></application>'),
         "compiled exported component set differs from reviewed variant policy"),
        ("file-provider-grant", base.replace('android:grantUriPermissions="true"', 'android:grantUriPermissions="false"'),
         "compiled provider URI grant policy differs from reviewed policy"),
    )
    with tempfile.TemporaryDirectory(prefix="notepay-manifest-controls-") as temp:
        root = Path(temp)
        res = root / "res"
        write_resource(res, "xml/file_paths.xml", '<paths><cache-path name="fixture" path="fixture/"/></paths>')
        write_resource(res, "xml/backup_rules.xml", '<full-backup-content><exclude domain="database" path="."/></full-backup-content>')
        write_resource(res, "xml/data_extraction_rules.xml", "<data-extraction-rules><cloud-backup/><device-transfer/></data-extraction-rules>")
        write_resource(res, "values/bools.xml", '<resources><bool name="enable_system_job_service_default">true</bool></resources>')
        resources = root / "resources.zip"
        gate.successful(str(args.aapt2), "compile", "--dir", str(res), "-o", str(resources))
        for index, (label, xml, expected) in enumerate(cases):
            manifest = root / f"manifest-{index}.xml"
            apk = root / f"fixture-{index}.apk"
            manifest.write_text(xml, encoding="utf-8")
            gate.successful(str(args.aapt2), "link", "-I", str(args.android_jar),
                            "--manifest", str(manifest), "-o", str(apk), str(resources))
            # Decoding and resource resolution are entirely official tool output.
            decoded = ET.fromstring(gate.successful(str(args.apkanalyzer), "manifest", "print", str(apk)))
            ids = gate.apk_resource_ids(gate.successful(str(args.aapt), "dump", "resources", str(apk)),
                                        "com.notepay")
            try:
                result = gate.check_manifest_security(decoded, "com.notepay", True, ids)
            except gate.VerificationError as error:
                gate.require(expected is not None and str(error) == expected,
                             "synthetic compiled manifest rejected for an unexpected reason")
            else:
                gate.require(expected is None and result == (10, 4),
                             "synthetic compiled manifest accepted an unsafe control")
            print(f"PASS: official SDK decoder synthetic compiled manifest {label}")


if __name__ == "__main__":
    try:
        main()
    except (gate.VerificationError, ET.ParseError, OSError, ValueError, subprocess.SubprocessError) as error:
        # The inputs are synthetic, but don't echo tool diagnostics or XML.
        print(f"FAIL: {error}" if isinstance(error, gate.VerificationError)
              else "FAIL: synthetic compiled manifest tools unavailable or malformed")
        raise SystemExit(1)
