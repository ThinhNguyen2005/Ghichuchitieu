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
import verify_compiled_release as vcr  # noqa: E402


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



class CompiledManifestPolicyTest(unittest.TestCase):
    """Synthetic decoded XML controls, separate from actual official parser CI."""

    IDS = {"file_paths": 0x7F150001, "backup_rules": 0x7F150002, "data_extraction_rules": 0x7F150003}

    @staticmethod
    def fixture(play=True):
        package = "com.notepay" if play else "com.notepay.full"
        # Literal independent positive fixture: don't generate it from production policy.
        full = "" if play else """
          <service android:name="com.notepay.service.NotePayNotificationListenerService" android:exported="true"
                   android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
            <intent-filter><action android:name="android.service.notification.NotificationListenerService"/></intent-filter>
          </service>
          <receiver android:name="com.notepay.service.NotificationActionReceiver" android:exported="false"/>
        """
        return f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{package}">
          <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
          <application android:allowBackup="false" android:usesCleartextTraffic="false"
                       android:fullBackupContent="@ref/0x7f150002" android:dataExtractionRules="@xml/data_extraction_rules">
            <activity android:name="com.notepay.MainActivity" android:exported="true">
              <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
            </activity>
            <receiver android:name="com.notepay.core.platform.widget.QuickActionWidgetReceiver" android:exported="true">
              <intent-filter><action android:name="android.appwidget.action.APPWIDGET_UPDATE"/></intent-filter>
            </receiver>
            <receiver android:name="com.notepay.core.platform.widget.SpentGlanceWidgetReceiver" android:exported="true">
              <intent-filter><action android:name="android.appwidget.action.APPWIDGET_UPDATE"/></intent-filter>
            </receiver>
            <receiver android:name="com.notepay.core.platform.widget.DailyPulseWidgetReceiver" android:exported="true">
              <intent-filter><action android:name="android.appwidget.action.APPWIDGET_UPDATE"/></intent-filter>
            </receiver>
            <service android:name="androidx.work.impl.background.systemjob.SystemJobService" android:exported="true"
                     android:enabled="@bool/enable_system_job_service_default" android:permission="android.permission.BIND_JOB_SERVICE"/>
            <receiver android:name="androidx.work.impl.diagnostics.DiagnosticsReceiver" android:exported="true"
                      android:permission="android.permission.DUMP">
              <intent-filter><action android:name="androidx.work.diagnostics.REQUEST_DIAGNOSTICS"/></intent-filter>
            </receiver>
            <receiver android:name="androidx.profileinstaller.ProfileInstallReceiver" android:exported="true"
                      android:permission="android.permission.DUMP">
              <intent-filter><action android:name="androidx.profileinstaller.action.INSTALL_PROFILE"/></intent-filter>
              <intent-filter><action android:name="androidx.profileinstaller.action.SKIP_FILE"/></intent-filter>
              <intent-filter><action android:name="androidx.profileinstaller.action.SAVE_PROFILE"/></intent-filter>
              <intent-filter><action android:name="androidx.profileinstaller.action.BENCHMARK_OPERATION"/></intent-filter>
            </receiver>
            <service android:name="com.google.android.gms.auth.api.signin.RevocationBoundService" android:exported="true"
                     android:permission="com.google.android.gms.auth.api.signin.permission.REVOCATION_NOTIFICATION"
                     android:visibleToInstantApps="true"/>
            <activity android:name="com.google.firebase.auth.internal.GenericIdpActivity" android:exported="true">
              <intent-filter><action android:name="android.intent.action.VIEW"/>
                <category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.BROWSABLE"/>
                <data android:host="firebase.auth" android:path="/" android:scheme="genericidp"/>
              </intent-filter>
            </activity>
            <activity android:name="com.google.firebase.auth.internal.RecaptchaActivity" android:exported="true">
              <intent-filter><action android:name="android.intent.action.VIEW"/>
                <category android:name="android.intent.category.DEFAULT"/><category android:name="android.intent.category.BROWSABLE"/>
                <data android:host="firebase.auth" android:path="/" android:scheme="recaptcha"/>
              </intent-filter>
            </activity>
            <provider android:name="androidx.core.content.FileProvider" android:authorities="{package}.fileprovider"
                      android:exported="false" android:grantUriPermissions="true">
              <meta-data android:name="android.support.FILE_PROVIDER_PATHS" android:resource="@0x7f150001"/>
            </provider>
            <provider android:name="androidx.startup.InitializationProvider" android:authorities="{package}.androidx-startup" android:exported="false"/>
            <provider android:name="com.google.firebase.provider.FirebaseInitProvider" android:authorities="{package}.firebaseinitprovider" android:exported="false"/>
            <provider android:name="com.google.mlkit.common.internal.MlKitInitProvider" android:authorities="{package}.mlkitinitprovider" android:exported="false"/>
            <service android:name="com.notepay.PrivateFixture"/>
            {full}
          </application>
        </manifest>'''

    def verify(self, xml, play=True, ids=None):
        package = "com.notepay" if play else "com.notepay.full"
        return vcr.check_manifest_security(vcr.ET.fromstring(xml), package, play, self.IDS if ids is None else ids)

    def reject(self, xml, reason, *, play=True, ids=None):
        with self.assertRaises(vcr.VerificationError) as caught:
            self.verify(xml, play, ids)
        self.assertEqual(str(caught.exception), reason)

    def test_literal_positive_manifest_both_variants(self):
        self.assertEqual(self.verify(self.fixture(True)), (10, 4))
        self.assertEqual(self.verify(self.fixture(False), False), (11, 4))

    def test_core_flags_require_explicit_safe_values(self):
        cases = (
            ('android:allowBackup="false"', 'android:allowBackup="true"', "compiled allowBackup must explicitly be false"),
            ('android:allowBackup="false"', '', "compiled allowBackup must explicitly be false"),
            ('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="true"', "compiled cleartext must explicitly be false"),
            ('android:usesCleartextTraffic="false"', '', "compiled cleartext must explicitly be false"),
            ('android:usesCleartextTraffic="false"', 'android:usesCleartextTraffic="@bool/unknown"', "compiled boolean attribute unresolved"),
            ('<application ', '<application android:debuggable="true" ', "compiled application debuggable"),
            ('<application ', '<application android:testOnly="true" ', "compiled application testOnly"),
            ('<application ', '<application android:networkSecurityConfig="@xml/unknown" ', "compiled network security override unreviewed"),
            ('<application ', '<application android:backupAgent=".Unknown" ', "compiled backup agent unreviewed"),
            ('<application ', '<application android:permission="fixture.permission" ', "compiled application permission unreviewed"),
            ('android:targetSdkVersion="36"', 'android:targetSdkVersion="16"', "compiled SDK policy unresolved or below reviewed floor"),
        )
        for before, after, reason in cases:
            with self.subTest(reason=reason, after=after):
                self.reject(self.fixture().replace(before, after, 1), reason)

    def test_backup_resource_metadata_is_exact(self):
        self.reject(self.fixture().replace('android:dataExtractionRules="@xml/data_extraction_rules"', ""),
                    "compiled backup policy resource missing or mismatched")
        self.reject(self.fixture().replace("@ref/0x7f150002", "@ref/0x7f150001"),
                    "compiled backup policy resource missing or mismatched")
        self.reject(self.fixture().replace("@xml/data_extraction_rules", "@xml/other"),
                    "compiled backup policy resource missing or mismatched")

    def test_exported_set_is_exact_not_prefix_or_permission_allowlist(self):
        mutants = (
            '<service android:name="androidx.work.UnknownExport" android:exported="true" android:permission="android.permission.DUMP"/>',
            '<activity-alias android:name="com.notepay.UnknownAlias" android:targetActivity="com.notepay.MainActivity" android:exported="true"/>',
            '<service android:name="com.notepay.DisabledUnknown" android:exported="true" android:enabled="false"/>',
        )
        for snippet in mutants:
            with self.subTest(snippet=snippet):
                self.reject(self.fixture().replace("</application>", snippet + "</application>"),
                            "compiled exported component set differs from reviewed variant policy")
        self.reject(self.fixture().replace('android:name="com.notepay.MainActivity" android:exported="true"',
                                           'android:name="com.notepay.MainActivity" android:exported="false"'),
                    "compiled exported component set differs from reviewed variant policy")

    def test_implicit_or_ambiguous_export_flags_fail(self):
        self.reject(self.fixture().replace('android:name="com.notepay.MainActivity" android:exported="true"',
                                           'android:name="com.notepay.MainActivity"'),
                    "filtered compiled component lacks explicit exported flag")
        self.reject(self.fixture().replace('android:name="com.notepay.PrivateFixture"',
                                           'android:name="com.notepay.PrivateFixture" android:exported="@bool/unknown"'),
                    "compiled boolean attribute unresolved")
        self.reject(self.fixture().replace("</application>",
                    '<service android:name="com.notepay.PrivateFixture"/></application>'), "duplicate compiled component")

    def test_reviewed_permissions_and_intent_filters_cannot_expand(self):
        self.reject(self.fixture().replace('android:permission="android.permission.BIND_JOB_SERVICE"', ""),
                    "compiled exported component permission differs from reviewed policy")
        self.reject(self.fixture().replace("android.permission.DUMP", "fixture.permission", 1),
                    "compiled exported component permission differs from reviewed policy")
        self.reject(self.fixture().replace('android:host="firebase.auth"', 'android:host="fixture.invalid"', 1),
                    "compiled exported component intent filters differ from reviewed policy")
        self.reject(self.fixture().replace('android:path="/"', 'android:pathPrefix="/"', 1),
                    "compiled exported component intent filters differ from reviewed policy")
        self.reject(self.fixture().replace('android:scheme="recaptcha"', 'android:scheme="genericidp"', 1),
                    "compiled exported component intent filters differ from reviewed policy")
        self.reject(self.fixture().replace('android:name="android.appwidget.action.APPWIDGET_UPDATE"/>',
                  'android:name="android.appwidget.action.APPWIDGET_UPDATE"/><action android:name="fixture.EXTRA"/>', 1),
                    "compiled exported component intent filters differ from reviewed policy")
        self.reject(self.fixture().replace("<intent-filter>", '<intent-filter android:priority="999">', 1),
                    "exported intent filter attributes differ from reviewed policy")
        self.reject(self.fixture().replace('android:visibleToInstantApps="true"', 'android:visibleToInstantApps="false"'),
                    "compiled exported component instant-app visibility differs from reviewed policy")

    def test_provider_authority_export_grants_and_metadata(self):
        cases = (
            ("com.notepay.fileprovider", "com.notepay.fileprovider;fixture.additional", "compiled provider authority or private export flag differs from reviewed policy"),
            ('android:exported="false" android:grantUriPermissions="true"', 'android:exported="true" android:grantUriPermissions="true"', "compiled provider exported"),
            ('android:grantUriPermissions="true"', 'android:grantUriPermissions="false"', "compiled provider URI grant policy differs from reviewed policy"),
            ('android:grantUriPermissions="true"', 'android:grantUriPermissions="true" android:readPermission="fixture.READ"', "compiled FileProvider permission override unreviewed"),
            ('@0x7f150001', '@0x7f150002', "compiled FileProvider path metadata missing or mismatched"),
            ('android:name="android.support.FILE_PROVIDER_PATHS"', 'android:name="fixture.unknown"', "compiled FileProvider path metadata missing or mismatched"),
            ('<provider android:name="androidx.startup.InitializationProvider"', '<provider android:grantUriPermissions="true" android:name="androidx.startup.InitializationProvider"', "compiled provider URI grant policy differs from reviewed policy"),
            ('</application>', '<provider android:name="fixture.UnreviewedProvider" android:authorities="fixture.other" android:exported="false"/></application>', "compiled provider set differs from reviewed policy"),
        )
        for before, after, reason in cases:
            with self.subTest(reason=reason, after=after):
                self.reject(self.fixture().replace(before, after, 1), reason)
        self.reject(self.fixture().replace("</provider>",
                    '<grant-uri-permission android:pathPrefix="/"/></provider>', 1),
                    "compiled provider URI grant policy differs from reviewed policy")

    def test_listener_is_full_only_and_action_receiver_private(self):
        play = self.fixture().replace("</application>",
            '<service android:name="com.notepay.service.NotePayNotificationListenerService" android:exported="false"/></application>')
        self.reject(play, "Play notification listener or action receiver present")
        self.reject(self.fixture(False).replace('android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"', ""),
                    "compiled exported component permission differs from reviewed policy", play=False)
        self.reject(self.fixture(False).replace('android:name="com.notepay.service.NotificationActionReceiver" android:exported="false"',
                                                'android:name="com.notepay.service.NotificationActionReceiver" android:exported="true"'),
                    "compiled exported component set differs from reviewed variant policy", play=False)

    def test_resource_table_decoders_fail_on_absent_conflicting_or_wrong_mapping(self):
        apk = """
         spec resource 0x7f150001 com.notepay:xml/file_paths: flags=0x00000000
         resource 0x7f150001 com.notepay:xml/file_paths: t=0x03
         resource 0x7f150002 com.notepay:xml/backup_rules: t=0x03
         resource 0x7f150003 com.notepay:xml/data_extraction_rules: t=0x03
        """
        self.assertEqual(vcr.apk_resource_ids(apk, "com.notepay"), self.IDS)
        for bad in (apk.replace("xml/file_paths", "xml/unknown"),
                    apk + "\nresource 0x7f150004 com.notepay:xml/file_paths:",
                    apk.replace("0x7f150003", "0x7f150002"),
                    apk.replace("0x7f150001", "0x01150001")):
            with self.assertRaises(vcr.VerificationError):
                vcr.apk_resource_ids(bad, "com.notepay")
        bundle = "Package 'com.notepay':\n0x7f150001 - xml/file_paths\n\t(default)\n"
        self.assertEqual(vcr.bundle_resource_id(bundle, "com.notepay", "file_paths"), self.IDS["file_paths"])
        for bad in (bundle.replace("com.notepay", "fixture.pkg"),
                    bundle.replace("xml/file_paths", "xml/unknown"),
                    bundle + "\n0x7f150004 - xml/file_paths",
                    bundle.replace("0x7f150001", "0x01150001")):
            with self.assertRaises(vcr.VerificationError):
                vcr.bundle_resource_id(bad, "com.notepay", "file_paths")
        self.reject(self.fixture(), "compiled backup policy resource missing or mismatched",
                    ids={**self.IDS, "backup_rules": 0x7F150099})

    def test_extra_aab_module_and_sensitive_mismatch_rejected_without_echo(self):
        import io
        import contextlib
        from unittest.mock import patch

        sentinel = "SYNTHETIC_MARKER_NEVER_OUTPUT"
        apk = self.fixture().replace("</application>",
            f'<service android:name="fixture.{sentinel}" android:exported="true"/></application>')
        with self.assertRaises(vcr.VerificationError) as caught:
            self.verify(apk)
        self.assertNotIn(sentinel, str(caught.exception))
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as bundle:
            bundle.writestr("base/manifest/AndroidManifest.xml", b"fixture")
            bundle.writestr("extra/manifest/AndroidManifest.xml", b"fixture")
        data.seek(0)
        with self.assertRaisesRegex(vcr.VerificationError, "^compiled AAB module layout unreviewed$"):
            vcr.check_zip(data, False)
        # The CLI must fail without the official decoder; don't silently use source XML.
        stderr = io.StringIO()
        with patch.object(sys, "argv", ["gate", "apk", "unused.apk", "--package", "com.notepay",
                                       "--name", "1.0", "--code", "1", "--play", "--aapt", "aapt",
                                       "--apksigner", "apksigner"]), contextlib.redirect_stderr(stderr):
            self.assertEqual(vcr.main(), 1)
        self.assertEqual(stderr.getvalue().strip(), "FAIL: Android build and XML decoder tools required")


if __name__ == "__main__":
    unittest.main()
