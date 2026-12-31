"""Check the actual unsigned compiled artifacts, never echo tool diagnostics."""
import argparse
import hashlib
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

NS = "{http://schemas.android.com/apk/res/android}"


class VerificationError(Exception):
    """A failed artifact gate. Messages are fixed (no input data)."""


def require(condition, message):
    if not condition:
        raise VerificationError(message)


def invoke(*args):
    return subprocess.run(
        args, capture_output=True, text=True, errors="replace",
        env={**os.environ, "LC_ALL": "C"}, timeout=120,
    )


def successful(*args):
    result = invoke(*args)
    require(result.returncode == 0, "artifact inspection command failed")
    return result.stdout


def check_zip(path, is_apk):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)) and archive.testzip() is None,
                "duplicate or invalid archive entries")
        require(not any(re.match(r"^META-INF/(?:[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)$", n, re.I)
                        for n in names), "JAR signature metadata present")
        require(("AndroidManifest.xml" if is_apk else "base/manifest/AndroidManifest.xml") in names,
                "compiled manifest missing")
        # APK v2/v3 signing block footer is immediately before the central directory.
        if is_apk:
            require(archive.start_dir >= 24, "invalid APK central directory")
            with path.open("rb") as fh:
                fh.seek(archive.start_dir - 24)
                footer = fh.read(24)
            require(footer[8:] != b"APK Sig Block 42", "APK signing block present")


def check_apk(path, package, name, code, play, aapt, apksigner):
    check_zip(path, True)
    result = invoke(apksigner, "verify", str(path))
    # apksigner's unsigned diagnostic must be explicit; other verification errors
    # are not evidence of an unsigned artifact.
    require(result.returncode != 0 and re.search(
        r"ERROR: Missing META-INF/MANIFEST\.MF", result.stderr + result.stdout
    ) is not None, "APK signed or unsigned state unverified")
    manifest = successful(aapt, "dump", "xmltree", str(path), "AndroidManifest.xml")
    badging = successful(aapt, "dump", "badging", str(path))
    require(f"package: name='{package}' versionCode='{code}' versionName='{name}'" in badging,
            "APK package or version mismatch")
    require("application-debuggable" not in badging and not re.search(
        r"android:debuggable\([^)]*\)=\(type 0x12\)0xffffffff", manifest),
        "APK debuggable")
    if play:
        require("NotePayNotificationListenerService" not in manifest
                and "BIND_NOTIFICATION_LISTENER_SERVICE" not in manifest, "Play APK listener leak")


def check_aab(path, package, name, code, bundletool):
    check_zip(path, False)
    result = invoke("jarsigner", "-verify", str(path))
    require("jar is unsigned." in (result.stdout + result.stderr).lower(),
            "AAB signed or unsigned state unverified")
    successful("java", "-jar", bundletool, "validate", f"--bundle={path}")
    manifest = ET.fromstring(successful(
        "java", "-jar", bundletool, "dump", "manifest",
        f"--bundle={path}", "--module=base",
    ))
    require(manifest.tag == "manifest" and manifest.get("package") == package
            and manifest.get(NS + "versionCode") == code and manifest.get(NS + "versionName") == name,
            "AAB package or version mismatch")
    app = manifest.find("application")
    require(app is not None and app.get(NS + "debuggable", "false") == "false", "AAB debuggable")
    require(not any("NotePayNotificationListenerService" in value or "BIND_NOTIFICATION_LISTENER_SERVICE" in value
                    for node in manifest.iter() for value in node.attrib.values()), "Play AAB listener leak")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("kind", choices=("apk", "aab"))
    p.add_argument("path", type=Path)
    p.add_argument("--package", required=True)
    p.add_argument("--name", required=True)
    p.add_argument("--code", required=True)
    p.add_argument("--play", action="store_true")
    p.add_argument("--aapt")
    p.add_argument("--apksigner")
    p.add_argument("--bundletool")
    args = p.parse_args()
    try:
        if args.kind == "apk":
            require(args.aapt and args.apksigner, "Android build tools required")
            check_apk(args.path, args.package, args.name, args.code, args.play, args.aapt, args.apksigner)
        else:
            require(args.bundletool, "bundletool required")
            check_aab(args.path, args.package, args.name, args.code, args.bundletool)
        with args.path.open("rb") as fh:
            digest = hashlib.file_digest(fh, "sha256").hexdigest()
        print(f"PASS: {args.kind} unsigned, identity and manifest checked; SHA-256={digest}")
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    except (OSError, ValueError, zipfile.BadZipFile, ET.ParseError, subprocess.SubprocessError):
        print("FAIL: unable to inspect compiled artifact", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
