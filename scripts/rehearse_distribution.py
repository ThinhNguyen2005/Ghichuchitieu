"""Offline synthetic release rehearsal. Never reads credentials, uses networks, or publishes.

Metadata here is fictional; hash checks read actual fixture bytes, not Android signatures.
No interface accepts real artifact files, accounts, or a release target.
"""
from dataclasses import dataclass, field
from hashlib import sha256
from pathlib import Path
import json
import re
import tempfile


class GateError(ValueError):
    """A simulated promotion must stop."""


CHECKS = frozenset({'static', 'full-play-build', 'r8', '16k', 'upgrade', 'schema', 'privacy'})
ARTIFACTS = {
    'full-apk': ('com.notepay.full', 'full-direct'),
    'play-apk': ('com.notepay', 'play-direct'),
    'play-aab': ('com.notepay', 'play-upload'),
}
MAPPINGS = frozenset({'full-mapping', 'play-mapping'})


def digest(path: Path) -> str:
    return sha256(path.read_bytes()).hexdigest()


def version_code(tag: str) -> int:
    if not re.fullmatch(r'v(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)', tag, flags=re.ASCII):
        raise GateError('invalid stable tag')
    major, minor, patch = map(int, tag[1:].split('.'))
    code = major * 1_000_000 + minor * 1_000 + patch
    if minor >= 1000 or patch >= 1000 or not 1 <= code <= 2_100_000_000:
        raise GateError('versionCode out of range')
    return code


@dataclass(frozen=True)
class Artifact:
    kind: str
    path: Path
    package: str
    version_name: str
    version_code: int
    simulated_cert_role: str
    simulated_signature_valid: bool
    checksum: str
    commit: str


@dataclass(frozen=True)
class Mapping:
    kind: str
    path: Path
    checksum: str
    commit: str
    private: bool


@dataclass(frozen=True)
class Candidate:
    tag: str
    commit: str
    green_commit: str
    checks: frozenset[str]
    artifacts: tuple[Artifact, ...]
    mappings: tuple[Mapping, ...]
    compatible_prior_schema: bool = True
    compatible_installed_schema: bool = True
    synthetic_only: bool = True


def verify_fixtures(fixtures: tuple[Artifact | Mapping, ...]) -> None:
    for fixture in fixtures:
        try:
            if not fixture.path.is_file() or fixture.path.stat().st_size == 0:
                raise GateError(f'{fixture.kind} fixture missing or empty')
            if digest(fixture.path) != fixture.checksum:
                raise GateError(f'{fixture.kind} fixture checksum mismatch')
        except OSError as error:
            raise GateError(f'{fixture.kind} fixture unreadable') from error


def validate(candidate: Candidate, highest_used_code: int) -> int:
    if not candidate.synthetic_only:
        raise GateError('only synthetic metadata is supported')
    code = version_code(candidate.tag)
    if code <= highest_used_code:
        raise GateError('versionCode reused or downgrade')
    if not re.fullmatch(r'[a-f0-9]{40}', candidate.commit) or candidate.green_commit != candidate.commit:
        raise GateError('CI provenance differs from candidate')
    if not CHECKS <= candidate.checks:
        raise GateError('required checks missing')
    if not candidate.compatible_prior_schema or not candidate.compatible_installed_schema:
        raise GateError('schema compatibility unproven')
    if sorted(a.kind for a in candidate.artifacts) != sorted(ARTIFACTS):
        raise GateError('artifact matrix incomplete or duplicated')
    if sorted(m.kind for m in candidate.mappings) != sorted(MAPPINGS):
        raise GateError('mapping set incomplete or duplicated')
    fixtures = (*candidate.artifacts, *candidate.mappings)
    paths = [fixture.path for fixture in fixtures]
    if len(set(paths)) != len(paths):
        raise GateError('fixture path reused')
    expected_name = candidate.tag[1:]
    for artifact in candidate.artifacts:
        package, cert_role = ARTIFACTS[artifact.kind]
        name = expected_name + ('-full' if artifact.kind == 'full-apk' else '')
        if (artifact.package, artifact.version_name, artifact.version_code) != (package, name, code):
            raise GateError('artifact package/version mismatch')
        if not artifact.simulated_signature_valid or artifact.simulated_cert_role != cert_role:
            raise GateError('simulated signer mismatch')
        if artifact.commit != candidate.commit:
            raise GateError('artifact provenance mismatch')
    for mapping in candidate.mappings:
        if not mapping.private or mapping.commit != candidate.commit:
            raise GateError('mapping privacy/provenance mismatch')
    verify_fixtures(fixtures)
    return code


@dataclass
class Promotion:
    """Mock state only. There is intentionally no hosting or store client."""
    highest_used_code: int
    state: str = 'ready'
    candidate_commit: str | None = None
    candidate_code: int | None = None
    _approved_fixtures: tuple[Artifact | Mapping, ...] = field(default=(), init=False, repr=False)

    def start(self, candidate: Candidate, *, approved: bool) -> None:
        if self.state not in {'ready', 'halted'} or not approved:
            raise GateError('start/hotfix requires approved ready state')
        code = validate(candidate, self.highest_used_code)
        self.highest_used_code = code
        self.candidate_commit = candidate.commit
        self.candidate_code = code
        self._approved_fixtures = (*candidate.artifacts, *candidate.mappings)
        self.state = 'internal'

    def advance(self, target: str, *, commit: str, approved: bool, healthy: bool) -> None:
        if not healthy:
            self.halt()
            raise GateError('signal requires halt')
        next_state = {'internal': 'closed', 'closed': 'staged', 'staged': 'complete'}.get(self.state)
        if not approved or commit != self.candidate_commit or target != next_state or not self._approved_fixtures:
            raise GateError('promotion approval/order/provenance mismatch')
        try:
            verify_fixtures(self._approved_fixtures)
        except GateError:
            self.halt()
            raise
        self.state = target

    def halt(self) -> None:
        if self.state not in {'internal', 'closed', 'staged', 'complete'}:
            raise GateError('no candidate to halt')
        self.state = 'halted'
        # Never lower highest_used_code: installed devices may retain the affected version.


def make_fixture(root: Path, tag: str = 'v1.2.3', commit: str = 'a' * 40) -> Candidate:
    code = version_code(tag)
    artifacts = []
    mappings = []
    for kind, (package, role) in ARTIFACTS.items():
        path = root / (kind + '.fixture')
        path.write_bytes(f'SYNTHETIC NON-ANDROID ARTIFACT {kind} {tag} {commit}'.encode())
        name = tag[1:] + ('-full' if kind == 'full-apk' else '')
        artifacts.append(Artifact(kind, path, package, name, code, role, True, digest(path), commit))
    for kind in sorted(MAPPINGS):
        path = root / (kind + '.fixture')
        path.write_bytes(f'SYNTHETIC PRIVATE MAPPING {kind} {tag} {commit}'.encode())
        mappings.append(Mapping(kind, path, digest(path), commit, True))
    return Candidate(tag, commit, commit, CHECKS, tuple(artifacts), tuple(mappings))


def main() -> None:
    with tempfile.TemporaryDirectory(prefix='notepay-synthetic-rehearsal-') as directory:
        path = Path(directory)
        promotion = Promotion(highest_used_code=1_002_002)
        candidate = make_fixture(path)
        promotion.start(candidate, approved=True)
        promotion.advance('closed', commit=candidate.commit, approved=True, healthy=True)
        promotion.advance('staged', commit=candidate.commit, approved=True, healthy=True)
        try:
            promotion.advance('complete', commit=candidate.commit, approved=True, healthy=False)
        except GateError:
            if promotion.state != 'halted':
                raise
        else:
            raise AssertionError('synthetic bad signal was not halted')
        hotfix = make_fixture(path, 'v1.2.4', 'b' * 40)
        promotion.start(hotfix, approved=True)
        print(json.dumps({'mode': 'SYNTHETIC_ONLY', 'result': 'PASS', 'simulated_halt': True,
                          'hotfix_state': promotion.state, 'hotfix_version_code': promotion.candidate_code,
                          'external_actions': 'none; no network, tag, release, upload or track client'}))


if __name__ == '__main__':
    main()
