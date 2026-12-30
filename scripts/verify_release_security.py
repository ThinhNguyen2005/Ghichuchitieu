#!/usr/bin/env python3
"""Read-only release & security auditor for NotePay (stdlib Python 3 only).

Scans tracked files, source code, Android manifests, XML backup/FileProvider
configs, Gradle release settings, ProGuard/R8 rules, and (optionally) built
unsigned release artifacts. Emits structured findings categorized as BLOCKER,
WARNING, INFO, or PASS and exits non-zero only on BLOCKER (or WARNING when
--fail-on-warning is passed).
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
SEV_BLOCKER = "BLOCKER"
SEV_WARNING = "WARNING"
SEV_INFO = "INFO"
SEV_PASS = "PASS"

SOURCE_ROOTS = ("app/src/main", "app/src/full", "app/src/play")
CODE_EXTS = {".kt", ".java"}
MANIFEST_PATHS = (
    "app/src/main/AndroidManifest.xml",
    "app/src/full/AndroidManifest.xml",
    "app/src/play/AndroidManifest.xml",
)

IGNORED_DIRS = {
    ".git",
    ".gradle",
    "build",
    "captures",
    ".idea",
    "__pycache__",
}

SENSITIVE_FILE_PATTERNS = (
    (re.compile(r"\.(keystore|jks|p12|pfx)$", re.IGNORECASE), "Keystore/certificate archive tracked in repository"),
    (re.compile(r"(^|/)signing\.properties$", re.IGNORECASE), "signing.properties tracked in repository"),
    (re.compile(r"(^|/)google-services\.json$", re.IGNORECASE), "google-services.json tracked in repository"),
    (re.compile(r"(^|/)\.env(\..+)?$", re.IGNORECASE), "Environment secret file tracked in repository"),
    (re.compile(r"(^|/)local\.properties$", re.IGNORECASE), "local.properties tracked in repository"),
    (re.compile(r"\.(pem|key)$", re.IGNORECASE), "Private key/PEM file tracked in repository"),
)

SECRET_PATTERNS = (
    ("google_api_key", re.compile(r"AIzaSy[A-Za-z0-9_-]{8,}"), "Hardcoded Google API key prefix (AIzaSy...)"),
    ("private_key_pem", re.compile(r"-----BEGIN (?:RSA |EC |DSA |OPENSSH )?PRIVATE KEY-----"), "Embedded private key material"),
    ("aws_access_key", re.compile(r"\bAKIA[0-9A-Z]{16}\b"), "Hardcoded AWS access key ID"),
    ("jwt_token", re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b"), "Hardcoded JWT token"),
    ("supabase_service_role", re.compile(r"""(?i)\bservice_role\b\s*[:=]\s*["'][^"'\s]{16,}["']"""), "Hardcoded Supabase service_role credential"),
    ("supabase_anon_literal", re.compile(r"""(?i)\bSUPABASE_ANON_KEY\s*[:=]\s*["']?([A-Za-z0-9._-]{20,})"""), "Hardcoded SUPABASE_ANON_KEY value"),
    ("supabase_url_literal", re.compile(r"""(?i)\bSUPABASE_URL\s*[:=]\s*["']?(https?://[^\s"']+)"""), "Hardcoded SUPABASE_URL value"),
    ("gradle_password_literal", re.compile(r"""\b(storePassword|keyPassword)\s*=\s*"([^"]+)" """.strip()), "Hardcoded signing password literal"),
)

ALLOWED_HTTP_PREFIXES = (
    "http://schemas.android.com/",
    "http://schemas.openxmlformats.org/",
    "http://www.w3.org/",
)

CLEARTEXT_HTTP_RE = re.compile(r"http://[A-Za-z0-9._:-]+(?:/[^\s\"'<>)]*)?")

DIRECT_LOG_RE = re.compile(r"\b(?:android\.util\.)?Log\.(v|d|i|w|e|wtf)\s*\(")
PRINT_CALL_RE = re.compile(r"\b(?:println|printStackTrace)\s*\(|System\.out\.print(?:ln)?\s*\(")
APPLOGGER_CALL_RE = re.compile(r"\b(?:AppLogger\.(?:i|w|e)|debugLog)\s*\(")

SENSITIVE_IDENT_RE = re.compile(
    r"""(?ix)
    (?:\$\{?\s*|\+\s*|\b)
    (
        amount|balance|totalbalance|spent|income|expense|
        password|passwd|storepassword|keypassword|
        token|idtoken|accesstoken|refreshtoken|fcmtoken|
        secret|apikey|api_key|anonkey|supabasekey|service_role|
        rawtext|notificationtext|notiftext|smsbody|bankmessage|
        cardnumber|accountnumber|otp|pin|cvv|
        sessionjson|sessiondata|jwt|email|authorization|bearer
    )\b
    """
)

SAFE_CLASS_ONLY_RE = re.compile(r"""\$\{?\s*[A-Za-z_][A-Za-z0-9_]*::class(?:\.java)?\.simpleName\s*\}?""")
STRING_INTERP_RE = re.compile(r"""\$\{([^}]+)\}|\$([A-Za-z_][A-Za-z0-9_]*)""")
CONCAT_EXPR_RE = re.compile(r"""["']\s*\+\s*([A-Za-z_][A-Za-z0-9_.]*)""")

REQUIRED_PROGUARD_RULES = (
    ("Hilt", re.compile(r"-keep\s+class\s+dagger\.hilt\.\*\*")),
    ("Room database", re.compile(r"-keep\s+class\s+\*\s+extends\s+androidx\.room\.RoomDatabase")),
    ("Room entities", re.compile(r"-keep\s+@androidx\.room\.Entity\s+class\s+\*")),
    ("Coroutines MainDispatcherFactory", re.compile(r"kotlinx\.coroutines\.internal\.MainDispatcherFactory")),
    ("ViewModel constructors", re.compile(r"-keep\s+class\s+\*\s+extends\s+androidx\.lifecycle\.ViewModel")),
    ("NotificationListenerService", re.compile(r"android\.service\.notification\.NotificationListenerService")),
    ("BroadcastReceiver", re.compile(r"-keep\s+class\s+\*\s+extends\s+android\.content\.BroadcastReceiver")),
    ("Firebase ComponentRegistrar", re.compile(r"com\.google\.firebase\.components\.ComponentRegistrar")),
    ("kotlinx.serialization", re.compile(r"@kotlinx\.serialization\.Serializable")),
)

DANGEROUS_PROGUARD_FLAGS = (
    ("-dontobfuscate", "Disables R8 obfuscation"),
    ("-dontshrink", "Disables R8 shrinking"),
    ("-dontoptimize", "Disables R8 optimization"),
    ("-ignorewarnings", "Silences all R8 missing-class/configuration warnings"),
)

ARTIFACT_PATHS = {
    "full_apk": "app/build/outputs/apk/full/release/app-full-release-unsigned.apk",
    "play_apk": "app/build/outputs/apk/play/release/app-play-release-unsigned.apk",
    "play_aab": "app/build/outputs/bundle/playRelease/app-play-release.aab",
    "full_mapping": "app/build/outputs/mapping/fullRelease/mapping.txt",
    "play_mapping": "app/build/outputs/mapping/playRelease/mapping.txt",
}

FORBIDDEN_IN_ARCHIVE_RE = re.compile(
    r"(^|/)(signing\.properties|local\.properties|google-services\.json|.*\.(keystore|jks|p12|pfx|pem))$",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class Finding:
    severity: str
    category: str
    rule: str
    message: str
    location: str = ""


def _rel(root: Path, path: Path) -> str:
    try:
        return path.relative_to(root).as_posix()
    except ValueError:
        return path.as_posix()


def _list_repo_files(root: Path) -> list[str]:
    git_dir = root / ".git"
    if git_dir.exists():
        try:
            proc = subprocess.run(
                ["git", "-C", str(root), "ls-files"],
                capture_output=True,
                text=True,
                check=True,
                timeout=15,
            )
            return [line.strip() for line in proc.stdout.splitlines() if line.strip()]
        except (OSError, subprocess.SubprocessError):
            pass

    files: list[str] = []
    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        parts = set(path.relative_to(root).parts)
        if parts & IGNORED_DIRS:
            continue
        files.append(_rel(root, path))
    return files


def _strip_kotlin_comment(line: str) -> str:
    stripped = line.lstrip()
    if stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("/*"):
        return ""
    return line


def _iter_source_files(root: Path, subroots: tuple[str, ...] = SOURCE_ROOTS) -> list[Path]:
    result: list[Path] = []
    for sub in subroots:
        base = root / sub
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if path.is_file() and path.suffix in CODE_EXTS:
                result.append(path)
    return result


def check_tracked_sensitive_files(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    matched = 0
    for rel in _list_repo_files(root):
        for pattern, desc in SENSITIVE_FILE_PATTERNS:
            if pattern.search(rel):
                findings.append(Finding(SEV_BLOCKER, "secrets", "tracked_sensitive_file", desc, rel))
                matched += 1
                break
    if matched == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "secrets",
                "tracked_sensitive_file",
                "No keystore, signing.properties, google-services.json, .env, local.properties, or PEM/key files tracked.",
            )
        )
    return findings


def check_hardcoded_secrets(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    targets: list[Path] = list(_iter_source_files(root))
    for extra in ("gradle.properties", "app/build.gradle.kts", "app/proguard-rules.pro"):
        p = root / extra
        if p.is_file():
            targets.append(p)

    # Also check XML resources under app/src/{main,full,play}/res for hardcoded keys.
    for sub in SOURCE_ROOTS:
        res_dir = root / sub / "res"
        if res_dir.is_dir():
            for xml_file in sorted(res_dir.rglob("*.xml")):
                targets.append(xml_file)

    secret_hits = 0
    cleartext_hits = 0
    for path in targets:
        rel = _rel(root, path)
        try:
            content = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        for lineno, raw_line in enumerate(content.splitlines(), start=1):
            line = _strip_kotlin_comment(raw_line) if path.suffix in CODE_EXTS else raw_line
            if not line or line.lstrip().startswith("#"):
                continue
            for rule_id, regex, desc in SECRET_PATTERNS:
                if rule_id == "gradle_password_literal" and path.name != "build.gradle.kts":
                    continue
                if regex.search(line):
                    findings.append(Finding(SEV_BLOCKER, "secrets", rule_id, desc, f"{rel}:{lineno}"))
                    secret_hits += 1
            for match in CLEARTEXT_HTTP_RE.finditer(line):
                url = match.group(0)
                if not url.startswith(ALLOWED_HTTP_PREFIXES):
                    findings.append(
                        Finding(
                            SEV_WARNING,
                            "network",
                            "cleartext_http_url",
                            f"Cleartext http:// URL found: {url}",
                            f"{rel}:{lineno}",
                        )
                    )
                    cleartext_hits += 1

    if secret_hits == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "secrets",
                "hardcoded_secrets",
                "No hardcoded API keys, private keys, JWTs, service_role credentials, or signing passwords found.",
            )
        )
    if cleartext_hits == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "network",
                "cleartext_http_url",
                "No non-namespace cleartext http:// URLs found in production sources or configs.",
            )
        )
    return findings


def _extract_call_text(lines: list[str], start_idx: int) -> str:
    """Gather up to 5 lines or until parentheses balance for a single log call."""
    buf = lines[start_idx]
    depth = buf.count("(") - buf.count(")")
    idx = start_idx + 1
    while depth > 0 and idx < len(lines) and idx < start_idx + 5:
        buf += " " + lines[idx].strip()
        depth += lines[idx].count("(") - lines[idx].count(")")
        idx += 1
    return buf


def _find_sensitive_expressions(call_text: str) -> list[str]:
    sanitized = SAFE_CLASS_ONLY_RE.sub("", call_text)
    hits: list[str] = []
    for match in STRING_INTERP_RE.finditer(sanitized):
        expr = (match.group(1) or match.group(2) or "").strip()
        if expr and SENSITIVE_IDENT_RE.search(expr):
            hits.append(expr)
    for match in CONCAT_EXPR_RE.finditer(sanitized):
        expr = match.group(1).strip()
        if expr and SENSITIVE_IDENT_RE.search(expr):
            hits.append(expr)
    return hits


def _has_debug_guard(lines: list[str], idx: int) -> bool:
    window_start = max(0, idx - 3)
    window = "\n".join(lines[window_start : idx + 1])
    if "BuildConfig.DEBUG" not in window:
        return False
    return "!BuildConfig.DEBUG" not in window


def check_logging(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    blockers = 0
    warnings = 0

    for path in _iter_source_files(root):
        rel = _rel(root, path)
        try:
            lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        is_app_logger = rel.endswith("core/common/AppLogger.kt")
        for idx, raw_line in enumerate(lines):
            line = _strip_kotlin_comment(raw_line)
            if not line or line.lstrip().startswith("fun ") or line.lstrip().startswith("private fun "):
                continue
            lineno = idx + 1
            loc = f"{rel}:{lineno}"

            direct_log = DIRECT_LOG_RE.search(line)
            print_call = PRINT_CALL_RE.search(line)
            app_log = APPLOGGER_CALL_RE.search(line)

            if not (direct_log or print_call or app_log):
                continue

            call_text = _extract_call_text(lines, idx)
            sensitive = _find_sensitive_expressions(call_text)
            if sensitive:
                findings.append(
                    Finding(
                        SEV_BLOCKER,
                        "logging",
                        "sensitive_log_interpolation",
                        f"Log call interpolates potentially sensitive field(s): {', '.join(sensitive)}",
                        loc,
                    )
                )
                blockers += 1
                continue

            if print_call:
                findings.append(
                    Finding(
                        SEV_WARNING,
                        "logging",
                        "raw_stdout_print",
                        "Direct println/printStackTrace/System.out call in production source.",
                        loc,
                    )
                )
                warnings += 1
            elif direct_log and not is_app_logger:
                level = direct_log.group(1)
                if not _has_debug_guard(lines, idx):
                    findings.append(
                        Finding(
                            SEV_WARNING,
                            "logging",
                            "unguarded_android_log",
                            f"Direct Log.{level}() without BuildConfig.DEBUG guard (prefer AppLogger).",
                            loc,
                        )
                    )
                    warnings += 1
            elif direct_log and is_app_logger:
                level = direct_log.group(1)
                if level in {"w", "e", "wtf"} and not _has_debug_guard(lines, idx):
                    findings.append(
                        Finding(
                            SEV_INFO,
                            "logging",
                            "release_error_log_retained",
                            f"AppLogger calls Log.{level}() in release builds (fixed non-sensitive messages only; ensure callers never pass PII/amounts).",
                            loc,
                        )
                    )

    if blockers == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "logging",
                "sensitive_log_interpolation",
                "No log calls interpolating sensitive financial, token, password, or notification-body fields found.",
            )
        )
    if warnings == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "logging",
                "unguarded_android_log",
                "No unguarded direct Log.*() or stdout print calls found outside AppLogger.",
            )
        )
    return findings


def _has_intent_action(elem: ET.Element, action_name: str) -> bool:
    for intent in elem.findall("intent-filter"):
        for action in intent.findall("action"):
            if action.attrib.get(f"{ANDROID_NS}name") == action_name:
                return True
    return False


def _has_intent_category(elem: ET.Element, category_name: str) -> bool:
    for intent in elem.findall("intent-filter"):
        for cat in intent.findall("category"):
            if cat.attrib.get(f"{ANDROID_NS}name") == category_name:
                return True
    return False


def check_manifests(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    manifest_issues = 0

    for rel in MANIFEST_PATHS:
        path = root / rel
        if not path.is_file():
            continue
        try:
            tree = ET.parse(path)
        except ET.ParseError as exc:
            findings.append(Finding(SEV_BLOCKER, "manifest", "manifest_parse_error", f"XML parse error: {exc}", rel))
            manifest_issues += 1
            continue

        manifest = tree.getroot()
        app = manifest.find("application")
        if app is None:
            continue

        debuggable = app.attrib.get(f"{ANDROID_NS}debuggable")
        if debuggable == "true":
            findings.append(Finding(SEV_BLOCKER, "manifest", "debuggable_enabled", "android:debuggable=\"true\" in manifest.", rel))
            manifest_issues += 1

        cleartext = app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic")
        if cleartext == "true":
            findings.append(Finding(SEV_BLOCKER, "manifest", "cleartext_enabled", "android:usesCleartextTraffic=\"true\" in manifest.", rel))
            manifest_issues += 1
        elif rel == "app/src/main/AndroidManifest.xml" and cleartext != "false":
            findings.append(Finding(SEV_WARNING, "manifest", "cleartext_unspecified", "android:usesCleartextTraffic is not explicitly set to \"false\".", rel))
            manifest_issues += 1

        allow_backup = app.attrib.get(f"{ANDROID_NS}allowBackup")
        if allow_backup == "true":
            findings.append(Finding(SEV_BLOCKER, "manifest", "allow_backup_enabled", "android:allowBackup=\"true\" exposes local financial data to backup.", rel))
            manifest_issues += 1
        elif rel == "app/src/main/AndroidManifest.xml" and allow_backup != "false":
            findings.append(Finding(SEV_WARNING, "manifest", "allow_backup_unspecified", "android:allowBackup is not explicitly set to \"false\".", rel))
            manifest_issues += 1

        for comp_tag in ("activity", "activity-alias", "service", "receiver", "provider"):
            for elem in app.findall(comp_tag):
                name = elem.attrib.get(f"{ANDROID_NS}name", "<unnamed>")
                exported = elem.attrib.get(f"{ANDROID_NS}exported")
                permission = elem.attrib.get(f"{ANDROID_NS}permission")
                if exported != "true":
                    continue
                if comp_tag == "provider" and not permission:
                    findings.append(Finding(SEV_BLOCKER, "manifest", "exported_provider_unprotected", f"Exported <provider> {name} lacks android:permission.", rel))
                    manifest_issues += 1
                elif comp_tag == "service" and not permission:
                    findings.append(Finding(SEV_BLOCKER, "manifest", "exported_service_unprotected", f"Exported <service> {name} lacks android:permission.", rel))
                    manifest_issues += 1
                elif comp_tag == "activity" and _has_intent_action(elem, "android.intent.action.MAIN") and _has_intent_category(elem, "android.intent.category.LAUNCHER"):
                    findings.append(Finding(SEV_INFO, "manifest", "exported_launcher", f"Launcher activity {name} is exported (expected).", rel))
                elif comp_tag == "receiver" and _has_intent_action(elem, "android.appwidget.action.APPWIDGET_UPDATE"):
                    findings.append(
                        Finding(
                            SEV_INFO,
                            "manifest",
                            "exported_widget_receiver",
                            f"Widget receiver {name} is exported for APPWIDGET_UPDATE (expected; verify no sensitive intent extras/logs).",
                            rel,
                        )
                    )
                elif not permission:
                    findings.append(
                        Finding(
                            SEV_WARNING,
                            "manifest",
                            "exported_component_unprotected",
                            f"Exported <{comp_tag}> {name} lacks android:permission.",
                            rel,
                        )
                    )
                    manifest_issues += 1

    # Play flavor must never declare or reference the NotificationListenerService.
    play_root = root / "app/src/play"
    if play_root.is_dir():
        for path in sorted(play_root.rglob("*")):
            if not path.is_file():
                continue
            text = path.read_text(encoding="utf-8", errors="replace")
            if "NotePayNotificationListenerService" in text or "BIND_NOTIFICATION_LISTENER_SERVICE" in text:
                findings.append(
                    Finding(
                        SEV_BLOCKER,
                        "flavor",
                        "play_notification_listener_leak",
                        "Play flavor unexpectedly references NotePayNotificationListenerService or BIND_NOTIFICATION_LISTENER_SERVICE.",
                        _rel(root, path),
                    )
                )
                manifest_issues += 1

    # Backup exclusion rules check.
    for backup_rel in ("app/src/main/res/xml/backup_rules.xml", "app/src/main/res/xml/data_extraction_rules.xml"):
        bpath = root / backup_rel
        if not bpath.is_file():
            findings.append(Finding(SEV_WARNING, "backup", "missing_backup_rules", f"Missing {backup_rel}.", backup_rel))
            manifest_issues += 1
            continue
        text = bpath.read_text(encoding="utf-8", errors="replace")
        for required_domain in ('domain="database"', 'domain="sharedpref"', 'path="datastore/"'):
            if required_domain not in text:
                findings.append(
                    Finding(
                        SEV_WARNING,
                        "backup",
                        "incomplete_backup_exclusions",
                        f"{backup_rel} does not exclude {required_domain}.",
                        backup_rel,
                    )
                )
                manifest_issues += 1

    # FileProvider paths check.
    fp_rel = "app/src/main/res/xml/file_paths.xml"
    fp_path = root / fp_rel
    if fp_path.is_file():
        fp_root = ET.parse(fp_path).getroot()
        for child in fp_root:
            if child.tag == "root-path":
                findings.append(Finding(SEV_BLOCKER, "manifest", "fileprovider_root_path", "FileProvider exposes <root-path>.", fp_rel))
                manifest_issues += 1
            elif child.attrib.get("path", "").strip() in {"", ".", "/"}:
                findings.append(Finding(SEV_WARNING, "manifest", "fileprovider_broad_path", f"FileProvider exposes broad <{child.tag} path=\"{child.attrib.get('path', '')}\">.", fp_rel))
                manifest_issues += 1

    if manifest_issues == 0:
        findings.append(
            Finding(
                SEV_PASS,
                "manifest",
                "manifest_security",
                "Manifest security flags (allowBackup=false, usesCleartextTraffic=false, no debuggable, protected service/provider, scoped FileProvider, Play isolation) passed.",
            )
        )
    return findings


def check_gradle_release_config(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    gradle_rel = "app/build.gradle.kts"
    gradle_path = root / gradle_rel
    if not gradle_path.is_file():
        return [Finding(SEV_BLOCKER, "gradle", "missing_build_gradle", "app/build.gradle.kts not found.", gradle_rel)]

    content = gradle_path.read_text(encoding="utf-8", errors="replace")

    # Release buildType checks.
    release_match = re.search(r"\brelease\s*\{", content)
    if not release_match:
        findings.append(Finding(SEV_BLOCKER, "gradle", "missing_release_buildtype", "No release {} buildType block found.", gradle_rel))
        return findings

    # Slice the release block using brace depth.
    start = release_match.start()
    depth = 0
    end = start
    for idx in range(start, len(content)):
        if content[idx] == "{":
            depth += 1
        elif content[idx] == "}":
            depth -= 1
            if depth == 0:
                end = idx + 1
                break
    release_block = content[start:end]

    if not re.search(r"\bisMinifyEnabled\s*=\s*true\b", release_block):
        findings.append(Finding(SEV_BLOCKER, "gradle", "r8_minify_disabled", "Release buildType does not set isMinifyEnabled = true.", gradle_rel))
    else:
        findings.append(Finding(SEV_PASS, "gradle", "r8_minify_enabled", "Release buildType enables R8 minification (isMinifyEnabled = true).", gradle_rel))

    if not re.search(r"\bisShrinkResources\s*=\s*true\b", release_block):
        findings.append(Finding(SEV_WARNING, "gradle", "resource_shrinking_disabled", "Release buildType does not set isShrinkResources = true.", gradle_rel))
    else:
        findings.append(Finding(SEV_PASS, "gradle", "resource_shrinking_enabled", "Release buildType enables resource shrinking (isShrinkResources = true).", gradle_rel))

    if re.search(r'signingConfig\s*=\s*signingConfigs\.getByName\(\s*"debug"\s*\)', release_block):
        findings.append(Finding(SEV_BLOCKER, "gradle", "release_debug_signing_fallback", "Release buildType falls back to debug signingConfig.", gradle_rel))
    else:
        findings.append(Finding(SEV_PASS, "gradle", "release_signing_no_debug_fallback", "Release buildType never falls back to the debug keystore.", gradle_rel))

    if "abiFilters" not in release_block:
        findings.append(Finding(SEV_WARNING, "gradle", "missing_abi_filters", "Release buildType does not configure ndk.abiFilters.", gradle_rel))
    elif "x86" in release_block.split("abiFilters", 1)[1].split(")", 1)[0]:
        findings.append(Finding(SEV_WARNING, "gradle", "emulator_abi_in_release", "Release abiFilters appears to include emulator ABIs (x86/x86_64).", gradle_rel))
    else:
        findings.append(Finding(SEV_PASS, "gradle", "release_abi_filters", "Release buildType restricts native ABIs away from emulator x86/x86_64.", gradle_rel))

    # META-INF/LICENSE* and NOTICE* stripping risk (cross-referenced with #97).
    if re.search(r"/META-INF/LICENSE\*|/META-INF/NOTICE\*|META-INF/\{AL2\.0,LGPL2\.1\}", content):
        findings.append(
            Finding(
                SEV_WARNING,
                "packaging",
                "meta_inf_license_strip",
                "packaging.resources.excludes strips META-INF license/notice files; verify Apache-2.0 / GPL-3.0 attribution obligations (see #97 / THIRD_PARTY_NOTICES.md).",
                gradle_rel,
            )
        )

    # Root LICENSE file check (cross-referenced with #97).
    if not (root / "LICENSE").is_file() and not (root / "LICENSE.md").is_file():
        findings.append(
            Finding(
                SEV_WARNING,
                "packaging",
                "missing_root_license",
                "No root LICENSE file found in repository (cross-referenced with #97).",
            )
        )

    # BuildConfig exposure info.
    for field_match in re.finditer(r'buildConfigField\(\s*"[^"]+"\s*,\s*"([^"]+)"', content):
        field_name = field_match.group(1)
        findings.append(
            Finding(
                SEV_INFO,
                "buildconfig",
                "buildconfig_field_exposed",
                f"BuildConfig.{field_name} is compiled into the APK/AAB bytecode; ensure it holds only public client config (never private secrets or service_role keys).",
                gradle_rel,
            )
        )

    # gradle.properties committed OAuth client ID check (public identifier, not secret).
    gp_path = root / "gradle.properties"
    if gp_path.is_file():
        for lineno, line in enumerate(gp_path.read_text(encoding="utf-8", errors="replace").splitlines(), start=1):
            stripped = line.strip()
            if stripped.startswith("notepay.webClientId=") and stripped.split("=", 1)[1].strip():
                findings.append(
                    Finding(
                        SEV_INFO,
                        "buildconfig",
                        "committed_web_client_id",
                        "notepay.webClientId is committed in gradle.properties (public OAuth Web Client ID, not a secret; verify intended project).",
                        f"gradle.properties:{lineno}",
                    )
                )

    if 'System.getenv("CI") == "true"' in content:
        findings.append(
            Finding(
                SEV_INFO,
                "gradle",
                "ci_signing_guard",
                "app/build.gradle.kts enforces a release keystore whenever CI=true or NOTEPAY_REQUIRE_RELEASE_SIGNING=true; unsigned CI verification must opt out explicitly.",
                gradle_rel,
            )
        )

    return findings


def _package_exists_in_sources(root: Path, fq_ref: str) -> bool:
    """Check whether a com.notepay.* ProGuard package/class reference exists in main/full/play."""
    cleaned = fq_ref.rstrip(".*").strip()
    if not cleaned.startswith("com.notepay."):
        return True
    rel_path = cleaned.replace(".", "/")
    for sub in SOURCE_ROOTS:
        candidate_dir = root / sub / "java" / rel_path
        candidate_kt = root / sub / "java" / f"{rel_path}.kt"
        candidate_java = root / sub / "java" / f"{rel_path}.java"
        if candidate_dir.is_dir() or candidate_kt.is_file() or candidate_java.is_file():
            return True
    return False


def _package_only_in_full(root: Path, fq_ref: str) -> bool:
    cleaned = fq_ref.rstrip(".*").strip()
    if not cleaned.startswith("com.notepay."):
        return False
    rel_path = cleaned.replace(".", "/")
    in_full = (
        (root / "app/src/full/java" / rel_path).is_dir()
        or (root / "app/src/full/java" / f"{rel_path}.kt").is_file()
        or (root / "app/src/full/java" / f"{rel_path}.java").is_file()
    )
    in_main_or_play = any(
        (root / sub / "java" / rel_path).is_dir()
        or (root / sub / "java" / f"{rel_path}.kt").is_file()
        or (root / sub / "java" / f"{rel_path}.java").is_file()
        for sub in ("app/src/main", "app/src/play")
    )
    return in_full and not in_main_or_play


def check_proguard_rules(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    pg_rel = "app/proguard-rules.pro"
    pg_path = root / pg_rel
    if not pg_path.is_file():
        return [Finding(SEV_BLOCKER, "r8", "missing_proguard_rules", "app/proguard-rules.pro not found.", pg_rel)]

    content = pg_path.read_text(encoding="utf-8", errors="replace")
    lines = content.splitlines()

    for flag, desc in DANGEROUS_PROGUARD_FLAGS:
        if re.search(rf"^\s*{re.escape(flag)}\b", content, re.MULTILINE):
            findings.append(Finding(SEV_BLOCKER, "r8", "dangerous_r8_flag", f"{flag}: {desc}", pg_rel))

    for label, regex in REQUIRED_PROGUARD_RULES:
        if not regex.search(content):
            findings.append(Finding(SEV_WARNING, "r8", "missing_keep_rule", f"Missing recommended R8 keep rule for {label}.", pg_rel))

    # Log stripping check.
    if "-assumenosideeffects class android.util.Log" in content:
        if all(re.search(rf"public\s+static\s+int\s+{lvl}\(", content) for lvl in ("v", "d", "i")):
            findings.append(
                Finding(
                    SEV_PASS,
                    "r8",
                    "log_stripping_vdi",
                    "R8 strips android.util.Log v/d/i calls via -assumenosideeffects.",
                    pg_rel,
                )
            )
        if not re.search(r"public\s+static\s+int\s+[we]\(", content):
            findings.append(
                Finding(
                    SEV_INFO,
                    "r8",
                    "log_stripping_we_retained",
                    "R8 keeps android.util.Log w/e calls (only v/d/i are stripped); callers must keep release messages free of PII/amounts.",
                    pg_rel,
                )
            )
    else:
        findings.append(
            Finding(
                SEV_WARNING,
                "r8",
                "missing_log_stripping",
                "No -assumenosideeffects rule stripping android.util.Log v/d/i in release builds.",
                pg_rel,
            )
        )

    # Referenced com.notepay.* packages + duplicated -keepattributes + broad -dontwarn.
    seen_attrs: set[str] = set()
    for lineno, raw_line in enumerate(lines, start=1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        loc = f"{pg_rel}:{lineno}"

        if stripped.startswith("-keepattributes"):
            attrs_part = stripped.split(None, 1)[1] if len(stripped.split(None, 1)) > 1 else ""
            for attr in (a.strip() for a in attrs_part.split(",") if a.strip()):
                if attr in seen_attrs:
                    findings.append(
                        Finding(
                            SEV_INFO,
                            "r8",
                            "duplicate_keepattribute",
                            f"Duplicate -keepattributes token '{attr}' (harmless, can be consolidated).",
                            loc,
                        )
                    )
                seen_attrs.add(attr)

        if stripped.startswith("-dontwarn"):
            findings.append(
                Finding(
                    SEV_INFO,
                    "r8",
                    "dontwarn_suppression",
                    f"Warning suppression present: {stripped}",
                    loc,
                )
            )

        for ref_match in re.finditer(r"\b(com\.notepay\.[A-Za-z0-9_.*]+)", stripped):
            ref = ref_match.group(1)
            if not _package_exists_in_sources(root, ref):
                findings.append(
                    Finding(
                        SEV_WARNING,
                        "r8",
                        "stale_keep_reference",
                        f"ProGuard rule references missing package/class '{ref}'.",
                        loc,
                    )
                )
            elif _package_only_in_full(root, ref):
                findings.append(
                    Finding(
                        SEV_INFO,
                        "r8",
                        "flavor_specific_keep_rule",
                        f"Keep rule references full-flavor-only class '{ref}' (already covered by NotificationListenerService rule; inert on play flavor).",
                        loc,
                    )
                )

    return findings


def _format_size(num_bytes: int) -> str:
    return f"{num_bytes / (1024 * 1024):.2f} MiB ({num_bytes:,} bytes)"


def check_built_artifacts(root: Path, expect_unsigned: bool = True) -> list[Finding]:
    findings: list[Finding] = []

    for label in ("full_mapping", "play_mapping"):
        mpath = root / ARTIFACT_PATHS[label]
        rel = ARTIFACT_PATHS[label]
        if not mpath.is_file() or mpath.stat().st_size == 0:
            findings.append(Finding(SEV_BLOCKER, "artifacts", "missing_r8_mapping", f"Missing or empty R8 mapping file for {label}.", rel))
        else:
            size = mpath.stat().st_size
            with mpath.open("r", encoding="utf-8", errors="replace") as fh:
                line_count = sum(1 for _ in fh)
            findings.append(
                Finding(
                    SEV_PASS,
                    "artifacts",
                    "r8_mapping_present",
                    f"{label} verified: {_format_size(size)}, {line_count:,} lines (raw mapping not uploaded).",
                    rel,
                )
            )

    for label in ("full_apk", "play_apk", "play_aab"):
        apath = root / ARTIFACT_PATHS[label]
        rel = ARTIFACT_PATHS[label]
        if not apath.is_file() or apath.stat().st_size == 0:
            findings.append(Finding(SEV_BLOCKER, "artifacts", "missing_release_artifact", f"Missing or empty release artifact for {label}.", rel))
            continue

        size = apath.stat().st_size
        findings.append(Finding(SEV_INFO, "artifacts", "artifact_size", f"{label}: {_format_size(size)}.", rel))

        try:
            with zipfile.ZipFile(apath, "r") as zf:
                names = zf.namelist()
        except zipfile.BadZipFile as exc:
            findings.append(Finding(SEV_BLOCKER, "artifacts", "corrupt_artifact", f"Invalid zip archive: {exc}", rel))
            continue

        for name in names:
            if FORBIDDEN_IN_ARCHIVE_RE.search(name):
                findings.append(Finding(SEV_BLOCKER, "artifacts", "secret_in_artifact", f"Forbidden secret/config file bundled inside archive: {name}", rel))

        emu_libs = [n for n in names if "/lib/x86/" in f"/{n}" or "/lib/x86_64/" in f"/{n}"]
        if emu_libs:
            findings.append(
                Finding(
                    SEV_WARNING,
                    "artifacts",
                    "emulator_abi_in_artifact",
                    f"Emulator native libraries found in release artifact ({len(emu_libs)} file(s), e.g. {emu_libs[0]}).",
                    rel,
                )
            )

        sig_files = [n for n in names if re.match(r"^META-INF/.*\.(RSA|DSA|EC)$", n, re.IGNORECASE)]
        if expect_unsigned and sig_files:
            findings.append(
                Finding(
                    SEV_WARNING,
                    "artifacts",
                    "unexpected_signature",
                    f"Expected unsigned verification artifact, found signature entries: {', '.join(sig_files)}",
                    rel,
                )
            )
        elif expect_unsigned:
            findings.append(Finding(SEV_PASS, "artifacts", "artifact_unsigned", f"{label} confirmed unsigned (no META-INF signature block).", rel))

        license_files = [n for n in names if re.match(r"^META-INF/(LICENSE|NOTICE)", n, re.IGNORECASE)]
        if not license_files:
            findings.append(
                Finding(
                    SEV_INFO,
                    "packaging",
                    "no_meta_inf_licenses_in_artifact",
                    f"{label} contains 0 META-INF/LICENSE* or NOTICE* entries (confirms packaging.resources.excludes stripping; see #97).",
                    rel,
                )
            )

    return findings


def run_audit(root: Path, verify_artifacts: bool = False, expect_unsigned: bool = True) -> list[Finding]:
    findings: list[Finding] = []
    findings.extend(check_tracked_sensitive_files(root))
    findings.extend(check_hardcoded_secrets(root))
    findings.extend(check_logging(root))
    findings.extend(check_manifests(root))
    findings.extend(check_gradle_release_config(root))
    findings.extend(check_proguard_rules(root))
    if verify_artifacts:
        findings.extend(check_built_artifacts(root, expect_unsigned=expect_unsigned))
    return findings


def summarize(findings: list[Finding]) -> dict[str, int]:
    counts = {SEV_BLOCKER: 0, SEV_WARNING: 0, SEV_INFO: 0, SEV_PASS: 0}
    for f in findings:
        counts[f.severity] = counts.get(f.severity, 0) + 1
    return counts


def render_markdown(findings: list[Finding], title: str = "NotePay Release & Security Audit") -> str:
    counts = summarize(findings)
    lines = [
        f"## {title}",
        "",
        "| Severity | Count |",
        "|---|---:|",
        f"| `{SEV_BLOCKER}` | {counts[SEV_BLOCKER]} |",
        f"| `{SEV_WARNING}` | {counts[SEV_WARNING]} |",
        f"| `{SEV_INFO}` | {counts[SEV_INFO]} |",
        f"| `{SEV_PASS}` | {counts[SEV_PASS]} |",
        "",
    ]
    for sev in (SEV_BLOCKER, SEV_WARNING, SEV_INFO, SEV_PASS):
        group = [f for f in findings if f.severity == sev]
        if not group:
            continue
        lines.append(f"### {sev} ({len(group)})")
        lines.append("")
        for f in group:
            loc = f" (`{f.location}`)" if f.location else ""
            lines.append(f"- **[{f.category}/{f.rule}]** {f.message}{loc}")
        lines.append("")
    return "\n".join(lines).rstrip() + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NotePay release & security auditor (stdlib only).")
    parser.add_argument("--repo-root", default=".", help="Repository root path (default: .)")
    parser.add_argument("--verify-artifacts", action="store_true", help="Also verify built unsigned release APKs/AAB and R8 mappings.")
    parser.add_argument("--expect-unsigned", action="store_true", help="Warn if APKs/AAB contain META-INF signature files.")
    parser.add_argument("--fail-on-warning", action="store_true", help="Exit 1 on WARNING findings in addition to BLOCKER.")
    parser.add_argument("--json", action="store_true", help="Print JSON output to stdout.")
    parser.add_argument("--markdown-out", default="", help="Optional path to write Markdown report.")
    args = parser.parse_args(argv)

    root = Path(args.repo_root).resolve()
    findings = run_audit(root, verify_artifacts=args.verify_artifacts, expect_unsigned=args.expect_unsigned)
    counts = summarize(findings)

    md = render_markdown(findings)
    if args.markdown_out:
        out_path = Path(args.markdown_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(md, encoding="utf-8")

    if args.json:
        payload = {"summary": counts, "findings": [asdict(f) for f in findings]}
        print(json.dumps(payload, indent=2, ensure_ascii=False))
    else:
        print(md)

    if counts[SEV_BLOCKER] > 0:
        return 1
    if args.fail_on_warning and counts[SEV_WARNING] > 0:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
