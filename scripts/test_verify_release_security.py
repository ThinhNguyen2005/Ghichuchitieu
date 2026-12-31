#!/usr/bin/env python3
"""Unit tests for scripts/verify_release_security.py (stdlib unittest)."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import verify_release_security as vrs  # noqa: E402


MINIMAL_CLEAN_MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application
        android:allowBackup="false"
        android:usesCleartextTraffic="false">
        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
        <receiver
            android:name=".widget.DailyWidget"
            android:exported="true">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
        </receiver>
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="com.notepay.fileprovider"
            android:exported="false" />
    </application>
</manifest>
"""

MINIMAL_CLEAN_GRADLE = """
android {
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                abiFilters += setOf("arm64-v8a", "armeabi-v7a")
            }
            if (signingConfigs.findByName("release")?.storeFile?.exists() == true) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    defaultConfig {
        buildConfigField("String", "WEB_CLIENT_ID", "\\"\\"")
    }
}
"""

MINIMAL_CLEAN_PROGUARD = """
-keep class dagger.hilt.** { *; }
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keep class * extends androidx.lifecycle.ViewModel { <init>(...); }
-keep class * extends android.service.notification.NotificationListenerService { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-keep class * implements com.google.firebase.components.ComponentRegistrar { public *; }
-if @kotlinx.serialization.Serializable class **
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
"""

BACKUP_RULES = """<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
    <exclude domain="database" path="." />
    <exclude domain="sharedpref" path="." />
    <exclude domain="file" path="datastore/" />
</full-backup-content>
"""

DATA_EXTRACTION_RULES = """<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="file" path="datastore/" />
    </cloud-backup>
</data-extraction-rules>
"""

FILE_PATHS = """<?xml version="1.0" encoding="utf-8"?>
<paths>
    <cache-path name="shared_images" path="shared_images/" />
</paths>
"""


def _write(base: Path, rel: str, text: str) -> Path:
    path = base / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


def _make_clean_repo(base: Path) -> None:
    _write(base, "LICENSE", "MIT License\n")
    _write(base, "app/src/main/AndroidManifest.xml", MINIMAL_CLEAN_MANIFEST)
    _write(base, "app/src/main/res/xml/backup_rules.xml", BACKUP_RULES)
    _write(base, "app/src/main/res/xml/data_extraction_rules.xml", DATA_EXTRACTION_RULES)
    _write(base, "app/src/main/res/xml/file_paths.xml", FILE_PATHS)
    _write(base, "app/build.gradle.kts", MINIMAL_CLEAN_GRADLE)
    _write(base, "app/proguard-rules.pro", MINIMAL_CLEAN_PROGUARD)
    _write(
        base,
        "app/src/main/java/com/notepay/core/common/AppLogger.kt",
        """package com.notepay.core.common
import android.util.Log
object AppLogger {
    fun i(tag: String, message: String) { if (BuildConfig.DEBUG) Log.i(tag, message) }
    fun e(tag: String, message: String, t: Throwable? = null) {
        if (!BuildConfig.DEBUG || t == null) Log.e(tag, message)
        else Log.e(tag, "$message (${t::class.java.simpleName})")
    }
}
""",
    )


class VerifyReleaseSecurityTest(unittest.TestCase):
    def test_clean_repo_has_no_blockers_or_warnings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            findings = vrs.run_audit(root)
            counts = vrs.summarize(findings)
            self.assertEqual(counts[vrs.SEV_BLOCKER], 0, findings)
            self.assertEqual(counts[vrs.SEV_WARNING], 0, findings)

    def test_detects_tracked_sensitive_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            _write(root, "app/release.keystore", "dummy")
            _write(root, "app/signing.properties", "storePassword=abc")
            _write(root, "app/google-services.json", "{}")
            findings = vrs.check_tracked_sensitive_files(root)
            locs = {f.location for f in findings if f.severity == vrs.SEV_BLOCKER}
            self.assertIn("app/release.keystore", locs)
            self.assertIn("app/signing.properties", locs)
            self.assertIn("app/google-services.json", locs)

    def test_detects_hardcoded_secrets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            # Construct fake secret tokens dynamically so scanners never confuse tests with real keys.
            fake_gkey = "AIza" + "Sy" + "1234567890abcdef"
            fake_aws = "AKIA" + "0123456789ABCDEF"
            fake_pem = "-----BEGIN " + "PRIVATE KEY-----"
            _write(
                root,
                "app/src/main/java/com/notepay/Leak.kt",
                f'const val K = "{fake_gkey}"\nconst val A = "{fake_aws}"\nconst val P = "{fake_pem}"\n',
            )
            _write(
                root,
                "app/build.gradle.kts",
                MINIMAL_CLEAN_GRADLE + '\nstorePassword = "hardcoded_pw"\n',
            )
            findings = vrs.check_hardcoded_secrets(root)
            rules = {f.rule for f in findings if f.severity == vrs.SEV_BLOCKER}
            self.assertIn("google_api_key", rules)
            self.assertIn("aws_access_key", rules)
            self.assertIn("private_key_pem", rules)
            self.assertIn("gradle_password_literal", rules)

    def test_detects_sensitive_logging_and_ignores_safe_class_only_logs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            _write(
                root,
                "app/src/main/java/com/notepay/UnsafeLog.kt",
                """package com.notepay
import android.util.Log
class UnsafeLog {
    fun bad(amount: Long, token: String, err: Throwable) {
        Log.e("Tag", "tx amount=$amount")
        println("tok=${token}")
        AppLogger.w("Tag", "safe=${err::class.simpleName}")
        Log.w("Tag", "unguarded static")
    }
}
""",
            )
            findings = vrs.check_logging(root)
            blockers = [f for f in findings if f.severity == vrs.SEV_BLOCKER]
            warnings = [f for f in findings if f.severity == vrs.SEV_WARNING]
            self.assertEqual(len(blockers), 2, blockers)
            self.assertEqual(len(warnings), 1, warnings)
            self.assertEqual(warnings[0].rule, "unguarded_android_log")

    def test_detects_insecure_manifest_and_play_leak(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            bad_manifest = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:allowBackup="true" android:debuggable="true" android:usesCleartextTraffic="true">
        <service android:name=".OpenService" android:exported="true" />
        <provider android:name=".OpenProvider" android:exported="true" />
    </application>
</manifest>
"""
            _write(root, "app/src/main/AndroidManifest.xml", bad_manifest)
            _write(root, "app/src/play/java/com/notepay/BadPlay.kt", "val x = NotePayNotificationListenerService::class")
            findings = vrs.check_manifests(root)
            rules = {f.rule for f in findings if f.severity == vrs.SEV_BLOCKER}
            self.assertTrue(
                {
                    "allow_backup_enabled",
                    "debuggable_enabled",
                    "cleartext_enabled",
                    "exported_service_unprotected",
                    "exported_provider_unprotected",
                    "play_notification_listener_leak",
                }.issubset(rules),
                rules,
            )

    def test_detects_gradle_and_packaging_risks(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            bad_gradle = """
android {
    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging {
        resources.excludes += setOf("/META-INF/LICENSE*", "/META-INF/NOTICE*")
    }
}
"""
            _write(root, "app/build.gradle.kts", bad_gradle)
            (root / "LICENSE").unlink()
            findings = vrs.check_gradle_release_config(root)
            blockers = {f.rule for f in findings if f.severity == vrs.SEV_BLOCKER}
            warnings = {f.rule for f in findings if f.severity == vrs.SEV_WARNING}
            self.assertIn("r8_minify_disabled", blockers)
            self.assertIn("release_debug_signing_fallback", blockers)
            self.assertIn("meta_inf_license_strip", warnings)
            self.assertIn("missing_root_license", warnings)

    def test_detects_proguard_dangerous_flags_and_missing_rules(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            _write(
                root,
                "app/proguard-rules.pro",
                "-dontobfuscate\n-ignorewarnings\n-keep class com.notepay.does.not.Exist { *; }\n",
            )
            findings = vrs.check_proguard_rules(root)
            blockers = [f for f in findings if f.severity == vrs.SEV_BLOCKER]
            warnings = {f.rule for f in findings if f.severity == vrs.SEV_WARNING}
            self.assertGreaterEqual(len(blockers), 2)
            self.assertIn("missing_keep_rule", warnings)
            self.assertIn("stale_keep_reference", warnings)

    def test_verify_built_artifacts_clean_and_dirty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            for key in ("full_mapping", "play_mapping"):
                _write(root, vrs.ARTIFACT_PATHS[key], "com.notepay.A -> a.a:\n")
            for key in ("full_apk", "play_apk", "play_aab"):
                target = root / vrs.ARTIFACT_PATHS[key]
                target.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(target, "w") as zf:
                    zf.writestr("classes.dex", b"dex")
                    zf.writestr("lib/arm64-v8a/libok.so", b"so")
            clean_findings = vrs.check_built_artifacts(root, expect_unsigned=True)
            self.assertEqual(vrs.summarize(clean_findings)[vrs.SEV_BLOCKER], 0, clean_findings)
            self.assertEqual(vrs.summarize(clean_findings)[vrs.SEV_WARNING], 0, clean_findings)

            # Inject leaked config, emulator lib, and unexpected signature.
            dirty_apk = root / vrs.ARTIFACT_PATHS["play_apk"]
            with zipfile.ZipFile(dirty_apk, "a") as zf:
                zf.writestr("assets/google-services.json", b"{}")
                zf.writestr("lib/x86_64/libemu.so", b"emu")
                zf.writestr("META-INF/CERT.RSA", b"sig")
            dirty_findings = vrs.check_built_artifacts(root, expect_unsigned=True)
            blocker_rules = {f.rule for f in dirty_findings if f.severity == vrs.SEV_BLOCKER}
            warn_rules = {f.rule for f in dirty_findings if f.severity == vrs.SEV_WARNING}
            self.assertIn("secret_in_artifact", blocker_rules)
            self.assertIn("emulator_abi_in_artifact", warn_rules)
            self.assertIn("unexpected_signature", blocker_rules)

    def test_output_redacts_sensitive_source_values(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            sentinel = "sensitive-fixture-value"
            _write(root, "app/src/main/java/com/notepay/Unsafe.kt",
                   f'val url = "http://example.test/{sentinel}"')
            findings = vrs.check_hardcoded_secrets(root)
            self.assertTrue(any(f.rule == "cleartext_http_url" for f in findings))
            self.assertNotIn(sentinel, vrs.render_markdown(findings))
            self.assertNotIn(sentinel, json.dumps([vrs.asdict(f) for f in findings]))

    def test_cli_json_and_fail_on_warning(self) -> None:
        import contextlib
        import io

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _make_clean_repo(root)
            (root / "LICENSE").unlink()  # triggers WARNING only
            md_out = root / "report.md"
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc_default = vrs.main(["--repo-root", str(root), "--markdown-out", str(md_out), "--json"])
            self.assertEqual(rc_default, 0)
            payload = json.loads(buf.getvalue())
            self.assertEqual(payload["summary"][vrs.SEV_BLOCKER], 0)
            self.assertEqual(payload["summary"][vrs.SEV_WARNING], 1)
            self.assertTrue(md_out.is_file())
            with contextlib.redirect_stdout(io.StringIO()):
                rc_strict = vrs.main(["--repo-root", str(root), "--fail-on-warning"])
            self.assertEqual(rc_strict, 1)


if __name__ == "__main__":
    unittest.main()
