"""Real local control tests; the candidate metadata and promotion are explicitly synthetic."""
from dataclasses import replace
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from rehearse_distribution import GateError, Promotion, make_fixture, validate, version_code


class RehearsalTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.candidate = make_fixture(self.root)

    def reject(self, **changes):
        with self.assertRaises(GateError):
            validate(replace(self.candidate, **changes), 1_002_002)

    def test_valid_fixture_and_version_bounds(self):
        self.assertEqual(validate(self.candidate, 1_002_002), 1_002_003)
        for tag in ('v0.0.0', 'v01.0.0', 'v1.1000.0', 'v2101.0.0', 'v1.2.3-rc1'):
            with self.subTest(tag=tag), self.assertRaises(GateError):
                version_code(tag)
        self.assertEqual(version_code('v2100.0.0'), 2_100_000_000)

    def test_reject_downgrade_and_reused_code(self):
        for highest in (1_002_003, 1_002_004):
            with self.assertRaises(GateError):
                validate(self.candidate, highest)

    def test_reject_missing_checks_and_stale_ci(self):
        self.reject(checks=frozenset())
        self.reject(green_commit='b' * 40)
        self.reject(synthetic_only=False)

    def test_reject_wrong_package_version_and_simulated_signature(self):
        first, *rest = self.candidate.artifacts
        for changes in ({'package': 'wrong'}, {'version_code': 1}, {'simulated_signature_valid': False},
                        {'simulated_cert_role': 'debug'}, {'commit': 'b' * 40}):
            with self.subTest(changes=changes):
                self.reject(artifacts=(replace(first, **changes), *rest))

    def test_reject_tampered_fixture_and_missing_artifact(self):
        first = self.candidate.artifacts[0]
        first.path.write_bytes(b'changed bytes')
        self.reject()
        first.path.unlink()
        self.reject()

    def test_reject_duplicate_artifact_and_mapping_privacy(self):
        first, second, _ = self.candidate.artifacts
        self.reject(artifacts=(first, second, first))
        mapping, other = self.candidate.mappings
        self.reject(mappings=(replace(mapping, private=False), other))
        mapping.path.write_bytes(b'corrupt mapping')
        self.reject()

    def test_reject_unknown_schema(self):
        self.reject(compatible_prior_schema=False)
        self.reject(compatible_installed_schema=False)

    def test_promotion_order_exact_commit_and_approval(self):
        p = Promotion(1_002_002)
        with self.assertRaises(GateError):
            p.start(self.candidate, approved=False)
        p.start(self.candidate, approved=True)
        for target, commit, approved in [('staged', self.candidate.commit, True),
                                         ('closed', 'b' * 40, True),
                                         ('closed', self.candidate.commit, False)]:
            with self.assertRaises(GateError):
                p.advance(target, commit=commit, approved=approved, healthy=True)
        self.assertEqual(p.state, 'internal')
        p.advance('closed', commit=self.candidate.commit, approved=True, healthy=True)
        p.advance('staged', commit=self.candidate.commit, approved=True, healthy=True)
        p.advance('complete', commit=self.candidate.commit, approved=True, healthy=True)
        self.assertEqual(p.state, 'complete')

    def test_promotion_halts_on_changed_artifact_or_missing_mapping(self):
        stages = ('closed', 'staged', 'complete')
        for index, target in enumerate(stages):
            for missing_mapping in (False, True):
                with self.subTest(target=target, missing_mapping=missing_mapping):
                    candidate = make_fixture(self.root)
                    p = Promotion(1_002_002)
                    p.start(candidate, approved=True)
                    for stage in stages[:index]:
                        p.advance(stage, commit=candidate.commit, approved=True, healthy=True)
                    if missing_mapping:
                        candidate.mappings[0].path.unlink()
                    else:
                        candidate.artifacts[0].path.write_bytes(b'changed')
                    with self.assertRaises(GateError):
                        p.advance(target, commit=candidate.commit, approved=True, healthy=True)
                    self.assertEqual(p.state, 'halted')
                    self.assertEqual(p.highest_used_code, 1_002_003)
                    hotfix = make_fixture(self.root, 'v1.2.4', 'b' * 40)
                    p.start(hotfix, approved=True)
                    p.advance('closed', commit=hotfix.commit, approved=True, healthy=True)
                    self.assertEqual(p.highest_used_code, 1_002_004)

    def test_promotion_halts_on_unreadable_fixture(self):
        p = Promotion(1_002_002)
        p.start(self.candidate, approved=True)
        with patch.object(Path, 'read_bytes', side_effect=PermissionError), self.assertRaises(GateError):
            p.advance('closed', commit=self.candidate.commit, approved=True, healthy=True)
        self.assertEqual(p.state, 'halted')
        self.assertEqual(p.highest_used_code, 1_002_003)

    def test_halt_and_safe_hotfix(self):
        p = Promotion(1_002_002)
        p.start(self.candidate, approved=True)
        p.advance('closed', commit=self.candidate.commit, approved=True, healthy=True)
        p.advance('staged', commit=self.candidate.commit, approved=True, healthy=True)
        with self.assertRaises(GateError):
            p.advance('complete', commit=self.candidate.commit, approved=True, healthy=False)
        self.assertEqual(p.state, 'halted')
        with self.assertRaises(GateError):
            p.start(self.candidate, approved=True)
        hotfix = make_fixture(self.root, 'v1.2.4', 'b' * 40)
        with self.assertRaises(GateError):
            p.start(replace(hotfix, compatible_installed_schema=False), approved=True)
        p.start(hotfix, approved=True)
        self.assertEqual(p.state, 'internal')
        self.assertEqual(p.highest_used_code, 1_002_004)


if __name__ == '__main__':
    unittest.main()
