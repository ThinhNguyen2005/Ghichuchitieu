"""Parser/gate controls only, not emulator, memory or leak evidence."""
import unittest
from unittest.mock import patch

from collect_memory118 import (CollectionError, check_identity, parse_meminfo,
                               summarize, verify_apk, verify_fixture_xml)

PKG = 'com.notepay.benchmark'
SHA = 'a' * 64
SYNTHETIC_MEMINFO = f'''** MEMINFO in pid 123 [{PKG}] **
TOTAL PSS: 75000 TOTAL RSS: 110000 TOTAL SWAP PSS: 10
Views: 36 ViewRootImpl: 1
AppContexts: 4 Activities: 1
'''


class CollectControls(unittest.TestCase):
    def test_allowlist_and_exact_identity(self):
        check_identity('emulator-5554', PKG, 'b' * 40, SHA)
        for serial, package, commit, sha in [('phone123', PKG, 'b' * 40, SHA),
                                               ('emulator-5554', 'com.notepay', 'b' * 40, SHA),
                                               ('emulator-5554', PKG, 'main', SHA),
                                               ('emulator-5554', PKG, 'b' * 40, 'bad')]:
            with self.assertRaises(CollectionError):
                check_identity(serial, package, commit, sha)

    @patch('collect_memory118.adb')
    def test_installed_artifact_and_emulator_guard(self, run):
        path = '/data/app/~~a/com.notepay.benchmark-b/base.apk'
        run.side_effect = ['1', 'package:' + path, SHA + '  ' + path]
        verify_apk('emulator-5554', PKG, SHA)
        for response in (['0'], ['1', 'package:' + path + '\npackage:/other'],
                         ['1', 'package:' + path, 'b' * 64 + ' ' + path]):
            run.side_effect = response
            with self.assertRaises(CollectionError):
                verify_apk('emulator-5554', PKG, SHA)

    def test_fixture_marker_requires_exact_package_and_seed(self):
        marker = 'BENCHMARK_READY:100:2026-12-31:warm_silk'
        raw = f'<hierarchy><node package="{PKG}" text="{marker}"/></hierarchy>UI hierarchy dumped'
        verify_fixture_xml(raw, PKG, 100, '2026-12-31', 'warm_silk')
        for broken in (raw.replace(PKG, 'com.notepay'), raw.replace(':100:', ':1000:'), 'no XML'):
            with self.assertRaises(CollectionError):
                verify_fixture_xml(broken, PKG, 100, '2026-12-31', 'warm_silk')

    def test_meminfo_extracts_only_numeric_fields(self):
        self.assertEqual(parse_meminfo(SYNTHETIC_MEMINFO + '\nprivate path ignored', PKG, 123),
                         {'total_pss_kb': 75000, 'total_rss_kb': 110000, 'activities': 1,
                          'app_contexts': 4, 'views': 36, 'view_root_impl': 1})
        for broken in (SYNTHETIC_MEMINFO.replace('123', '124'), SYNTHETIC_MEMINFO.replace('Views:', 'Unknown:'),
                       SYNTHETIC_MEMINFO + SYNTHETIC_MEMINFO, SYNTHETIC_MEMINFO + 'Activities: 9'):
            with self.assertRaises(CollectionError):
                parse_meminfo(broken, PKG, 123)

    def test_requires_complete_cycle_matrix_and_reports_growth_not_verdict(self):
        records = [{'activities': n, 'total_pss_kb': 1000 + n} for n in range(21)]
        self.assertEqual(summarize(records)['activities'], {'baseline': 0, 'last': 20, 'delta': 20, 'peak': 20})
        with self.assertRaises(CollectionError):
            summarize(records[:-1])
        with self.assertRaises(CollectionError):
            summarize(records[:-1] + [{'activities': 1}])


if __name__ == '__main__':
    unittest.main()
