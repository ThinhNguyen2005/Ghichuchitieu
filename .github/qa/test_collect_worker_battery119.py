"""Synthetic checkin parser and guard controls, not battery measurements."""
import unittest
from unittest.mock import patch

from collect_worker_battery119 import EvidenceError, guard, interval, parse_checkin, verify_apk, verify_fixture

PKG = 'com.notepay.benchmark'
UID = 10432
SHA = 'c' * 64
BASE = f'''9,0,i,vers,36,999,14,14
9,0,i,uid,{UID},{PKG}
9,0,l,bt,1,100,100,100,100,12345,90,90,1000,1000,1000,0
9,{UID},l,jb,"private-tag,do-not-export",5,1,0,0
9,{UID},l,jbc,"private-tag,do-not-export",0,1,0
9,{UID},l,awl,5,3
9,1000,l,jb,"unrelated",999,99,0,0
'''
END = BASE.replace(',100,100,100,100,12345,90,90,', ',1900,100,1900,100,12345,1850,90,').replace(',5,1,0,0', ',15,3,0,0').replace(',0,1,0\n', ',0,3,0\n').replace(',awl,5,3', ',awl,20,10')


class BatteryControls(unittest.TestCase):
    def test_scenario_delta_and_no_raw_tags(self):
        before = parse_checkin(BASE, UID, PKG)
        after = parse_checkin(END, UID, PKG)
        result = interval(before, after, 1800)
        self.assertEqual(result['observed_deltas'], {'job_observed_ms': 10, 'job_observed_starts': 2,
                         'job_completion_observed': 2, 'partial_wakelock_ms': 15,
                         'background_partial_wakelock_ms': 7})
        self.assertNotIn('private-tag', repr(result))
        self.assertNotIn(str(UID), repr(result))

    def test_reject_unknown_duplicate_and_shared_uid(self):
        for data in (BASE.replace('vers,36', 'vers,37'), BASE.replace(PKG, 'wrong'), BASE + f'9,0,i,uid,{UID},other\n',
                     BASE + f'9,{UID},l,awl,0,0\n', BASE + f'9,{UID},l,jb,"private-tag,do-not-export",5,1,0,0\n'):
            with self.subTest(data=data), self.assertRaises(EvidenceError):
                parse_checkin(data, UID, PKG)

    def test_reset_or_screen_on_or_decreasing_metrics_invalid(self):
        start = parse_checkin(BASE, UID, PKG)
        for raw in (END.replace('12345', '12346'), END.replace('1850,90', '120,90'), END.replace(',awl,20,10', ',awl,1,0')):
            with self.assertRaises(EvidenceError):
                interval(start, parse_checkin(raw, UID, PKG), 1800)

    def test_absent_wakelock_is_unknown_not_zero(self):
        start = parse_checkin(BASE, UID, PKG)
        end = parse_checkin(END.replace(f'9,{UID},l,awl,20,10\n', ''), UID, PKG)
        self.assertIsNone(interval(start, end, 1800)['observed_deltas']['partial_wakelock_ms'])

    def test_guard_disposable_fixture(self):
        guard('emulator-5554', PKG, 'b' * 40, SHA)
        for serial, package in (('phone', PKG), ('emulator-5554', 'com.notepay')):
            with self.assertRaises(EvidenceError):
                guard(serial, package, 'b' * 40, SHA)
        raw = f'<hierarchy><node package="{PKG}" text="BENCHMARK_READY:100:2026-12-31:warm_silk"/></hierarchy>'
        verify_fixture(raw, PKG, 100, '2026-12-31', 'warm_silk')
        with self.assertRaises(EvidenceError):
            verify_fixture(raw, PKG, 1000, '2026-12-31', 'warm_silk')

    @patch('collect_worker_battery119.adb')
    def test_verify_installed_apk_and_uid(self, mocked):
        path = '/data/app/~~a/com.notepay.benchmark-a/base.apk'
        mocked.side_effect = ['1', '34', 'package:' + path, SHA + ' ' + path, f'package:{PKG} uid:{UID}']
        self.assertEqual(verify_apk('emulator-5554', PKG, SHA), UID)
        mocked.side_effect = ['1', '35']
        with self.assertRaises(EvidenceError):
            verify_apk('emulator-5554', PKG, SHA)


if __name__ == '__main__':
    unittest.main()
