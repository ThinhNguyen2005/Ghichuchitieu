from datetime import date
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from report_architecture import findings_for, read_exceptions, scan


class ArchitectureRulesTest(unittest.TestCase):
    def test_domain_explicit_import_and_fully_qualified_ui_type(self):
        source = """package com.notepay.domain.model
import android.view.View as Widget
val theme: com.notepay.core.designsystem.theme.AppShapes? = null
"""
        self.assertEqual(list(findings_for(source)), [
            ("DomainUiDependency", 2, "android.view.View"),
            ("DomainUiDependency", 3, "com.notepay.core.designsystem.theme.AppShapes"),
        ])

    def test_domain_pure_model_does_not_report_documentation_or_own_import(self):
        source = '''package com.notepay.domain.model
/* Scope starts
   /* Nested */
import android.view.View
*/
/** com.notepay.feature.home.Main */
import com.notepay.domain.money.Money
import androidx.annotation.VisibleForTesting
val sample = """
import android.view.View
"""
val interpolated = "show ${if (true) "android.view.View" else "android.content.Context"}"
'''
        self.assertEqual(list(findings_for(source)), [])

    def test_qualified_code_after_raw_literal_with_trailing_quote(self):
        source = 'package com.notepay.domain.model\nval message = """sample""""\n' \
                 'val view: android.view.View? = null\n'
        self.assertEqual(list(findings_for(source)), [("DomainUiDependency", 3, "android.view.View")])

    def test_compose_alias_and_dao_import_at_actual_source_line(self):
        source = """package com.notepay.feature.home
import androidx.compose.runtime.Composable as View
import com.notepay.data.local.dao.TransactionDao as Dao

@View
fun Example(dao: Dao) = Unit
"""
        self.assertEqual(list(findings_for(source)), [
            ("ComposeDaoReference", 3, "com.notepay.data.local.dao.TransactionDao"),
        ])

    def test_composable_fully_qualified_and_database_type(self):
        source = """package com.notepay.feature.home
@androidx.compose.runtime.Composable
fun Example(db: com.notepay.data.local.NotePayDatabase) = Unit
"""
        self.assertEqual(list(findings_for(source)), [
            ("ComposeDaoReference", 3, "com.notepay.data.local.NotePayDatabase"),
        ])

    def test_repository_dao_and_composable_use_case_are_allowed(self):
        repository = """package com.notepay.data.repository
import com.notepay.data.local.dao.TransactionDao
fun create(dao: TransactionDao) = Unit
"""
        composable = """package com.notepay.feature.home
import androidx.compose.runtime.*
import com.notepay.domain.usecase.AddTransactionUseCase
@Composable fun Home(useCase: AddTransactionUseCase) = Unit
"""
        self.assertEqual(list(findings_for(repository)), [])
        self.assertEqual(list(findings_for(composable)), [])

    def test_global_scope_import_alias_and_direct_qualification(self):
        source = """package com.notepay.feature.home
import kotlinx.coroutines.GlobalScope as Forever
fun example() {
    Forever.launch {}
    kotlinx /* Kotlin comment */ . coroutines.GlobalScope.async {}
}"""
        self.assertEqual(list(findings_for(source)), [
            ("GlobalScopeReference", 2, "kotlinx.coroutines.GlobalScope"),
            ("GlobalScopeReference", 5, "kotlinx.coroutines.GlobalScope"),
        ])

    def test_global_scope_via_wildcard_has_use_site_not_just_import(self):
        source = """package com.notepay.feature.home
import kotlinx.coroutines.*
val scope = GlobalScope
"""
        self.assertEqual(list(findings_for(source)), [
            ("GlobalScopeReference", 3, "kotlinx.coroutines.GlobalScope"),
        ])

    def test_structured_scope_and_unrelated_class_named_global_scope(self):
        source = '''package com.notepay.feature.home
import kotlinx.coroutines.*
fun example(appScope: CoroutineScope) = appScope.launch { println("GlobalScope inputs") }
'''
        self.assertEqual(list(findings_for(source)), [])
        self.assertEqual(list(findings_for("import example.GlobalScope\nval value = GlobalScope")), [])

    def test_cross_feature_import_and_qualification_not_same_feature_or_core(self):
        source = """package com.notepay.feature.home.component
import com.notepay.feature.home.HomeState
import com.notepay.core.designsystem.theme.AppTheme
import com.notepay.feature.auth.Main
val other: com.notepay.feature.home2.Main? = null
"""
        self.assertEqual(list(findings_for(source)), [
            ("CrossFeatureReference", 4, "com.notepay.feature.auth.Main"),
            ("CrossFeatureReference", 5, "com.notepay.feature.home2.Main"),
        ])

    def test_compose_file_with_separate_dao_helper_reports_file_dependency_only(self):
        source = """package com.notepay.feature.home
import androidx.compose.runtime.Composable
import com.notepay.data.local.dao.TransactionDao
class Helper(val dao: TransactionDao)
@Composable fun Home() = Unit
"""
        self.assertEqual(list(findings_for(source)), [
            ("ComposeDaoReference", 3, "com.notepay.data.local.dao.TransactionDao"),
        ])

    def test_reject_wildcard_exception_and_invalid_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "exceptions.json"
            entry = {"rule": "CrossFeatureReference", "path": "app/src/full/kotlin/Home.kt",
                     "references": ["com.notepay.feature.auth.Main"], "reason": "Route",
                     "review_on": "2099-01-01"}
            for changes in ({"references": ["com.notepay.feature.auth.*"]},
                            {"references": []},
                            {"path": "app/src/full/kotlin/*.kt"},
                            {"path": "app/src/full/kotlin/../Home.kt"},
                            {"path": "app/src/test/kotlin/Home.kt"}):
                with self.subTest(changes=changes):
                    config.write_text(json.dumps([{**entry, **changes}]))
                    with self.assertRaises(ValueError):
                        read_exceptions(config, date(2080, 1, 1))

    def test_exact_exception_expiry_and_cli_never_blocks_on_findings(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            full = root / "app/src/full/kotlin/Home.kt"
            full.parent.mkdir(parents=True)
            full.write_text(
                "package com.notepay.feature.home\n"
                "import com.notepay.feature.auth.Main\n"
                "import com.notepay.feature.auth.Unrelated\n",
                encoding="utf-8",
            )
            test = root / "app/src/test/java/Test.kt"
            test.parent.mkdir(parents=True)
            test.write_text("import kotlinx.coroutines.GlobalScope\n", encoding="utf-8")
            config = root / "config/architecture/exceptions.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps([{
                "rule": "CrossFeatureReference",
                "path": full.relative_to(root).as_posix(),
                "references": ["com.notepay.feature.auth.Main", "com.notepay.feature.auth.Unused"],
                "reason": "Intended route",
                "review_on": "2099-01-01",
            }]), encoding="utf-8")
            e = read_exceptions(config, date(2080, 1, 1))
            report = scan(root, e)
            self.assertEqual(report["source_files"], 1)
            self.assertEqual(report["source_files_by_set"], {"main": 0, "full": 1, "play": 0})
            self.assertEqual([item["status"] for item in report["findings"]], ["exception", "candidate"])
            self.assertEqual([item["reference"] for item in report["unused_exceptions"]],
                             ["com.notepay.feature.auth.Unused"])
            expired = scan(root, read_exceptions(config, date(2099, 1, 1)))
            self.assertEqual(expired["findings"][0]["status"], "review-due")

            report_file = root / "report.json"
            result = subprocess.run(
                [sys.executable, str(Path(__file__).with_name("report_architecture.py")),
                 "--root", str(root), "--json-out", str(report_file), "--source-revision", "0" * 40],
                text=True, capture_output=True, check=True,
            )
            self.assertIn("Home.kt:3: CrossFeatureReference [candidate]", result.stdout)
            self.assertEqual(json.loads(report_file.read_text())["mode"], "report-only")
            self.assertEqual(json.loads(report_file.read_text())["source_revision"], "0" * 40)


if __name__ == "__main__":
    unittest.main()
