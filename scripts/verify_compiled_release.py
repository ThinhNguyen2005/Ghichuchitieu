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
        if not is_apk:
            modules = [n for n in names if n.endswith("/manifest/AndroidManifest.xml")]
            require(modules == ["base/manifest/AndroidManifest.xml"], "compiled AAB module layout unreviewed")
        # APK v2/v3 signing block footer is immediately before the central directory.
        if is_apk:
            require(archive.start_dir >= 24, "invalid APK central directory")
            with path.open("rb") as fh:
                fh.seek(archive.start_dir - 24)
                footer = fh.read(24)
            require(footer[8:] != b"APK Sig Block 42", "APK signing block present")



# Reviewed app-owned source manifests and the exact selected library AAR manifests:
# androidx.work:work-runtime:2.12.0, androidx.profileinstaller:profileinstaller:1.4.1,
# com.google.android.gms:play-services-auth:21.1.1, com.google.firebase:firebase-auth:23.2.0.
# Do not permit a package prefix or automatically regenerate this policy from build output.
LISTENER = "com.notepay.service.NotePayNotificationListenerService"
NOTIFICATION_ACTION = "com.notepay.service.NotificationActionReceiver"
BIND_LISTENER = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"
LISTENER_ACTION = "android.service.notification.NotificationListenerService"
FILE_PROVIDER = "androidx.core.content.FileProvider"
COMPONENT_KINDS = {"activity", "activity-alias", "service", "receiver", "provider"}
RESOURCE_NAMES = ("file_paths", "backup_rules", "data_extraction_rules")


def filter_spec(action, categories=(), data=None):
    parts = [("action", (("name", action),))]
    parts.extend(("category", (("name", category),)) for category in categories)
    if data is not None:
        parts.append(("data", tuple(sorted(data.items()))))
    return tuple(sorted(parts))


def exported_policy(play):
    policy = {
        ("activity", "com.notepay.MainActivity"): (
            None, (filter_spec("android.intent.action.MAIN", ("android.intent.category.LAUNCHER",)),),
        ),
        ("service", "androidx.work.impl.background.systemjob.SystemJobService"): (
            "android.permission.BIND_JOB_SERVICE", (),
        ),
        ("receiver", "androidx.work.impl.diagnostics.DiagnosticsReceiver"): (
            "android.permission.DUMP", (filter_spec("androidx.work.diagnostics.REQUEST_DIAGNOSTICS"),),
        ),
        ("receiver", "androidx.profileinstaller.ProfileInstallReceiver"): (
            "android.permission.DUMP",
            tuple(filter_spec("androidx.profileinstaller.action." + action) for action in (
                "INSTALL_PROFILE", "SKIP_FILE", "SAVE_PROFILE", "BENCHMARK_OPERATION",
            )),
        ),
        ("service", "com.google.android.gms.auth.api.signin.RevocationBoundService"): (
            "com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION", (),
        ),
    }
    for name in ("QuickActionWidgetReceiver", "SpentGlanceWidgetReceiver", "DailyPulseWidgetReceiver"):
        policy[("receiver", "com.notepay.core.platform.widget." + name)] = (
            None, (filter_spec("android.appwidget.action.APPWIDGET_UPDATE"),),
        )
    for name, scheme in (("GenericIdpActivity", "genericidp"), ("RecaptchaActivity", "recaptcha")):
        policy[("activity", "com.google.firebase.auth.internal." + name)] = (
            None,
            (filter_spec(
                "android.intent.action.VIEW",
                ("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                {"scheme": scheme, "host": "firebase.auth", "path": "/"},
            ),),
        )
    if not play:
        policy[("service", LISTENER)] = (BIND_LISTENER, (filter_spec(LISTENER_ACTION),))
    return policy


def canonical_component_name(name, package):
    require(bool(name) and re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_.$]*|[.][A-Za-z_$][A-Za-z0-9_.$]*", name),
            "compiled component name missing or unresolved")
    if name.startswith("."):
        return package + name
    if "." not in name:
        return package + "." + name
    return name


def android_attribute(element, name):
    return element.get(NS + name)


def literal_bool(element, name, default=None):
    value = android_attribute(element, name)
    if value is None:
        return default
    require(value in {"true", "false"}, "compiled boolean attribute unresolved")
    return value == "true"


def decoded_filters(element):
    filters = []
    for intent in element.findall("intent-filter"):
        require(not intent.attrib and not (intent.text or "").strip(),
                "exported intent filter attributes differ from reviewed policy")
        children = []
        for part in intent:
            require(part.tag in {"action", "category", "data"} and not len(part)
                    and not (part.text or "").strip() and not (part.tail or "").strip(),
                    "exported intent filter structure differs from reviewed policy")
            require(all(key.startswith(NS) for key in part.attrib),
                    "exported intent filter attribute namespace invalid")
            attrs = tuple(sorted((key.removeprefix(NS), value) for key, value in part.attrib.items()))
            children.append((part.tag, attrs))
        require(children and len(children) == len(set(children)), "empty or duplicate exported intent filter element")
        filters.append(tuple(sorted(children)))
    require(len(filters) == len(set(filters)), "duplicate exported intent filter")
    return tuple(sorted(filters))


def apk_resource_ids(output, package):
    """Parse exact compiled aapt resource names, never print dump values."""
    ids = {name: set() for name in RESOURCE_NAMES}
    # AAPT prints 'spec resource 0x... package:xml/name:' and/or 'resource ...'.
    for match in re.finditer(
        r"^\s*(?:spec )?resource (0x[0-9a-fA-F]{8}) ([A-Za-z0-9_.]+):xml/([A-Za-z0-9_]+)(?=[:\s]|$)",
        output, re.M,
    ):
        raw_id, resource_package, name = match.groups()
        if name in ids and resource_package in {package, "com.notepay"}:
            ids[name].add(int(raw_id, 16))
    require(all(len(values) == 1 for values in ids.values()), "compiled XML resource table missing or ambiguous")
    resolved = {name: next(iter(values)) for name, values in ids.items()}
    require(all(value >> 24 == 0x7F for value in resolved.values()), "compiled XML resource IDs outside app package")
    require(len(set(resolved.values())) == len(RESOURCE_NAMES), "compiled XML resource IDs collide")
    return resolved


def bundle_resource_id(output, package, name):
    """Bundletool 1.18.2 'dump resources --resource=xml/name' exact header and entry."""
    packages = set(re.findall(r"^Package '([^']+)':\s*$", output, re.M))
    require(len(packages) == 1 and packages <= {package, "com.notepay"},
            "compiled bundle XML resource package missing or ambiguous")
    ids = re.findall(r"^\s*(0x[0-9a-fA-F]{8}) - xml/" + re.escape(name) + r"\s*$", output, re.M)
    require(len(ids) == 1, "compiled bundle XML resource table missing or ambiguous")
    resource_id = int(ids[0], 16)
    require(resource_id >> 24 == 0x7F, "compiled XML resource IDs outside app package")
    return resource_id


def expected_resource_ref(ref, name, package, ids):
    if not ref or name not in ids:
        return False
    if ref in {f"@xml/{name}", f"@{package}:xml/{name}", f"@com.notepay:xml/{name}"}:
        return True
    match = re.fullmatch(r"@(?:ref/)?(?:0x)?([0-9a-fA-F]{8})", ref)
    if match:
        return int(match[1], 16) == ids[name]
    match = re.fullmatch(r"@(?:ref/)?([0-9]{9,10})", ref)
    return bool(match and int(match[1]) == ids[name])


def check_manifest_security(manifest, package, play, ids):
    """Same fail-closed policy for decoded APK and AAB base manifests."""
    require(manifest.tag == "manifest" and manifest.get("package") == package,
            "compiled manifest package mismatch")
    require(package == ("com.notepay" if play else "com.notepay.full"),
            "compiled manifest variant package unreviewed")
    sdks = manifest.findall("uses-sdk")
    require(len(sdks) == 1, "compiled SDK policy missing")
    target = android_attribute(sdks[0], "targetSdkVersion")
    minimum = android_attribute(sdks[0], "minSdkVersion")
    require(target and target.isdecimal() and int(target) >= 31
            and minimum and minimum.isdecimal() and int(minimum) >= 17,
            "compiled SDK policy unresolved or below reviewed floor")
    apps = manifest.findall("application")
    require(len(apps) == 1, "compiled application missing or ambiguous")
    app = apps[0]
    require(literal_bool(app, "allowBackup") is False, "compiled allowBackup must explicitly be false")
    require(literal_bool(app, "usesCleartextTraffic") is False, "compiled cleartext must explicitly be false")
    require(literal_bool(app, "debuggable", False) is False, "compiled application debuggable")
    require(literal_bool(app, "testOnly", False) is False, "compiled application testOnly")
    require(android_attribute(app, "networkSecurityConfig") is None, "compiled network security override unreviewed")
    require(android_attribute(app, "backupAgent") is None, "compiled backup agent unreviewed")
    require(android_attribute(app, "permission") is None, "compiled application permission unreviewed")
    require(expected_resource_ref(android_attribute(app, "fullBackupContent"), "backup_rules", package, ids)
            and expected_resource_ref(android_attribute(app, "dataExtractionRules"), "data_extraction_rules", package, ids),
            "compiled backup policy resource missing or mismatched")

    if play:
        forbidden = ("NotePayNotificationListenerService", "NotificationActionReceiver", BIND_LISTENER, LISTENER_ACTION)
        require(not any(marker in value for node in manifest.iter()
                        for value in node.attrib.values() for marker in forbidden),
                "Play notification listener or action receiver present")

    exports = {}
    providers = {}
    components = {}
    for component in app:
        if component.tag not in COMPONENT_KINDS:
            continue
        name = canonical_component_name(android_attribute(component, "name"), package)
        key = (component.tag, name)
        require(key not in components, "duplicate compiled component")
        components[key] = component
        exported = literal_bool(component, "exported")
        if exported is None:
            # With target >=31, filtered activities/services/receivers must be explicit.
            # Providers have default false at target >=17; other filterless components default false.
            require(not component.findall("intent-filter"), "filtered compiled component lacks explicit exported flag")
            exported = False
        if exported:
            require(component.tag != "provider", "compiled provider exported")
            exports[key] = component
        if component.tag == "provider":
            providers[name] = component

    expected = exported_policy(play)
    require(set(exports) == set(expected), "compiled exported component set differs from reviewed variant policy")
    for key, (permission, filters) in expected.items():
        component = exports[key]
        require(android_attribute(component, "permission") == permission,
                "compiled exported component permission differs from reviewed policy")
        require(decoded_filters(component) == tuple(sorted(filters)),
                "compiled exported component intent filters differ from reviewed policy")
        instant = key == ("service", "com.google.android.gms.auth.api.signin.RevocationBoundService")
        require(literal_bool(component, "visibleToInstantApps", False) is instant,
                "compiled exported component instant-app visibility differs from reviewed policy")

    if not play:
        action = components.get(("receiver", NOTIFICATION_ACTION))
        require(action is not None and literal_bool(action, "exported") is False
                and not action.findall("intent-filter"), "Full notification action receiver must be private")

    expected_providers = {
        FILE_PROVIDER: package + ".fileprovider",
        "androidx.startup.InitializationProvider": package + ".androidx-startup",
        "com.google.firebase.provider.FirebaseInitProvider": package + ".firebaseinitprovider",
        "com.google.mlkit.common.internal.MlKitInitProvider": package + ".mlkitinitprovider",
    }
    require(set(providers) == set(expected_providers), "compiled provider set differs from reviewed policy")
    for name, authority in expected_providers.items():
        provider = providers[name]
        require(android_attribute(provider, "authorities") == authority
                and literal_bool(provider, "exported") is False,
                "compiled provider authority or private export flag differs from reviewed policy")
        require(literal_bool(provider, "grantUriPermissions", False) is (name == FILE_PROVIDER)
                and not provider.findall("grant-uri-permission") and not provider.findall("path-permission"),
                "compiled provider URI grant policy differs from reviewed policy")
    provider = providers[FILE_PROVIDER]
    require(all(android_attribute(provider, key) is None for key in ("permission", "readPermission", "writePermission")),
            "compiled FileProvider permission override unreviewed")
    metadata = provider.findall("meta-data")
    require(len(metadata) == 1
            and android_attribute(metadata[0], "name") == "android.support.FILE_PROVIDER_PATHS"
            and android_attribute(metadata[0], "value") is None
            and expected_resource_ref(android_attribute(metadata[0], "resource"), "file_paths", package, ids),
            "compiled FileProvider path metadata missing or mismatched")
    return len(exports), len(providers)


def check_apk(path, package, name, code, play, aapt, apksigner, apkanalyzer):
    check_zip(path, True)
    result = invoke(apksigner, "verify", str(path))
    # apksigner's unsigned diagnostic must be explicit; other verification errors
    # are not evidence of an unsigned artifact.
    require(result.returncode != 0 and re.search(
        r"ERROR: Missing META-INF/MANIFEST\.MF", result.stderr + result.stdout
    ) is not None, "APK signed or unsigned state unverified")
    badging = successful(aapt, "dump", "badging", str(path))
    require(f"package: name='{package}' versionCode='{code}' versionName='{name}'" in badging,
            "APK package or version mismatch")
    require("application-debuggable" not in badging, "APK debuggable")
    manifest = ET.fromstring(successful(apkanalyzer, "manifest", "print", str(path)))
    require(manifest.tag == "manifest" and manifest.get("package") == package
            and manifest.get(NS + "versionCode") == code and manifest.get(NS + "versionName") == name,
            "APK decoded manifest identity mismatch")
    ids = apk_resource_ids(successful(aapt, "dump", "resources", str(path)), package)
    return check_manifest_security(manifest, package, play, ids)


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
    ids = {
        resource: bundle_resource_id(successful(
            "java", "-jar", bundletool, "dump", "resources", f"--bundle={path}",
            f"--resource=xml/{resource}",
        ), package, resource)
        for resource in RESOURCE_NAMES
    }
    require(len(set(ids.values())) == len(RESOURCE_NAMES), "compiled XML resource IDs collide")
    return check_manifest_security(manifest, package, True, ids)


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
    p.add_argument("--apkanalyzer")
    p.add_argument("--bundletool")
    args = p.parse_args()
    try:
        if args.kind == "apk":
            require(args.aapt and args.apksigner and args.apkanalyzer, "Android build and XML decoder tools required")
            exported_count, provider_count = check_apk(
                args.path, args.package, args.name, args.code, args.play, args.aapt, args.apksigner, args.apkanalyzer,
            )
        else:
            require(args.bundletool, "bundletool required")
            exported_count, provider_count = check_aab(args.path, args.package, args.name, args.code, args.bundletool)
        with args.path.open("rb") as fh:
            digest = hashlib.file_digest(fh, "sha256").hexdigest()
        print(f"PASS: {args.kind} unsigned, identity and merged manifest security checked; "
              f"exported={exported_count}, providers={provider_count}; SHA-256={digest}")
    except VerificationError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    except (OSError, ValueError, zipfile.BadZipFile, ET.ParseError, subprocess.SubprocessError):
        print("FAIL: unable to inspect compiled artifact", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
