"""Read-only memory sample collector for #91's disposable synthetic benchmark package.

Not a retained-object detector. Does not drive UI, force GC, inspect heap, or publish.
Manual route/settling checkpoints are operator attestations, not automated UI evidence.
"""
import argparse
import datetime as dt
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGES = {'com.notepay.benchmark', 'com.notepay.full.benchmark'}
FIXTURE_COUNTS = {100, 1000, 10000}
PRESETS = {'warm_silk', 'minimal_canvas'}
CYCLES = 20


class CollectionError(RuntimeError):
    pass


def check_identity(serial: str, package: str, commit: str, apk_sha: str) -> None:
    if not re.fullmatch(r'emulator-[0-9]+', serial) or package not in PACKAGES:
        raise CollectionError('only disposable benchmark emulator packages are allowed')
    if not re.fullmatch(r'[0-9a-f]{40}', commit) or not re.fullmatch(r'[0-9a-f]{64}', apk_sha):
        raise CollectionError('exact commit and APK SHA-256 are required')


def adb(serial: str, *args: str) -> str:
    try:
        result = subprocess.run(['adb', '-s', serial, *args], capture_output=True, text=True,
                                check=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        # Do not expose raw system output to reports or terminal logs.
        raise CollectionError('adb command failed or timed out') from None
    return result.stdout.strip()


def verify_apk(serial: str, package: str, expected_sha: str) -> None:
    if adb(serial, 'shell', 'getprop', 'ro.kernel.qemu') != '1':
        raise CollectionError('emulator identity not confirmed')
    paths = adb(serial, 'shell', 'pm', 'path', package).splitlines()
    if len(paths) != 1 or not re.fullmatch(r'package:/data/app/[A-Za-z0-9_./=+~-]+/base\.apk', paths[0]):
        raise CollectionError('one installed benchmark APK is required; split APKs not supported by this collector')
    path = paths[0].removeprefix('package:')
    actual = adb(serial, 'shell', 'sha256sum', path).split()
    if len(actual) != 2 or actual[0] != expected_sha or actual[1] != path:
        raise CollectionError('installed benchmark APK does not match expected artifact SHA-256')


def verify_fixture_xml(raw: str, package: str, count: int, date: str, preset: str) -> None:
    if count not in FIXTURE_COUNTS or preset not in PRESETS:
        raise CollectionError('unknown synthetic fixture')
    try:
        day = dt.date.fromisoformat(date)
        if day.isoformat() != date:
            raise ValueError('date notation')
        xml_start = raw.index('<hierarchy')
        xml_end = raw.index('</hierarchy>') + len('</hierarchy>')
        document = ET.fromstring(raw[xml_start:xml_end])
    except (ET.ParseError, ValueError):
        raise CollectionError('fixture marker UI unavailable') from None
    expected = f'BENCHMARK_READY:{count}:{date}:{preset}'
    if not any(node.get('text') == expected and node.get('package') == package for node in document.iter('node')):
        raise CollectionError('exact benchmark seed marker not visible')


def process_pid(serial: str, package: str) -> int:
    raw = adb(serial, 'shell', 'pidof', package)
    if not re.fullmatch(r'[0-9]+', raw) or int(raw) <= 0:
        raise CollectionError('exactly one package process required')
    return int(raw)


def parse_meminfo(raw: str, package: str, pid: int) -> dict[str, int]:
    headers = re.findall(r'\*\* MEMINFO in pid (\d+) \[([^]]+)\] \*\*', raw)
    if headers != [(str(pid), package)]:
        raise CollectionError('memory report package/process mismatch')
    patterns = {
        'total_pss_kb': r'\bTOTAL PSS:\s*(\d+)',
        'total_rss_kb': r'\bTOTAL RSS:\s*(\d+)',
        'activities': r'\bActivities:\s*(\d+)',
        'app_contexts': r'\bAppContexts:\s*(\d+)',
        'views': r'\bViews:\s*(\d+)',
        'view_root_impl': r'\bViewRootImpl:\s*(\d+)',
    }
    values = {}
    for key, pattern in patterns.items():
        matches = re.findall(pattern, raw)
        if len(matches) != 1:
            raise CollectionError(f'memory field missing or ambiguous: {key}')
        values[key] = int(matches[0])
    return values


def sample(serial: str, package: str, pid: int) -> dict[str, int]:
    if process_pid(serial, package) != pid:
        raise CollectionError('process restarted; do not compare samples')
    raw = adb(serial, 'shell', 'dumpsys', 'meminfo', package)
    result = parse_meminfo(raw, package, pid)
    if process_pid(serial, package) != pid:
        raise CollectionError('process restarted during sample')
    return result


def summarize(samples: list[dict[str, int]]) -> dict:
    if len(samples) != CYCLES + 1:
        raise CollectionError('baseline plus 20 complete samples required')
    keys = samples[0].keys()
    if any(s.keys() != keys for s in samples):
        raise CollectionError('sample fields changed')
    return {key: {'baseline': samples[0][key], 'last': samples[-1][key],
                  'delta': samples[-1][key] - samples[0][key],
                  'peak': max(s[key] for s in samples)} for key in keys}


def collect(args) -> dict:
    check_identity(args.serial, args.package, args.commit, args.apk_sha256)
    if not 10 <= args.settle_seconds <= 120:
        raise CollectionError('settling time must be 10–120 seconds and fixed for comparison')
    verify_apk(args.serial, args.package, args.apk_sha256)
    # Verify fixture marker before reading process memory; XML is not stored or printed.
    verify_fixture_xml(adb(args.serial, 'shell', 'uiautomator', 'dump', '/dev/tty'), args.package,
                       args.fixture_count, args.fixture_date, args.preset)
    api = adb(args.serial, 'shell', 'getprop', 'ro.build.version.sdk')
    if not re.fullmatch(r'\d+', api) or int(api) < 34:
        raise CollectionError('API 34+ benchmark emulator required')
    input('Open Home in the seeded benchmark app. Press Enter when Home is stable: ')
    pid = process_pid(args.serial, args.package)
    samples = []
    for cycle in range(CYCLES + 1):
        if cycle:
            input(f'Cycle {cycle}/20: Home → transaction form → Back → BillSplit → Back; '
                  'rotate, background, foreground, restore orientation, return Home. Press Enter: ')
        time.sleep(args.settle_seconds)
        samples.append(sample(args.serial, args.package, pid))
    verify_apk(args.serial, args.package, args.apk_sha256)
    return {'mode': 'SYNTHETIC_BENCHMARK_MANUAL_JOURNEY', 'commit': args.commit,
            'apk_sha256': args.apk_sha256, 'package': args.package, 'api': int(api),
            'fixture_count': args.fixture_count, 'fixture_date': args.fixture_date, 'preset': args.preset,
            'settle_seconds': args.settle_seconds, 'cycles_operator_attested': CYCLES,
            'same_process': True, 'samples': samples, 'summary': summarize(samples),
            'interpretation': 'memory trend only; no retained-path, leak or pass/fail claim'}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', required=True, choices=sorted(PACKAGES))
    parser.add_argument('--commit', required=True)
    parser.add_argument('--apk-sha256', required=True)
    parser.add_argument('--fixture-count', type=int, choices=sorted(FIXTURE_COUNTS), required=True)
    parser.add_argument('--fixture-date', required=True)
    parser.add_argument('--preset', choices=sorted(PRESETS), required=True)
    parser.add_argument('--settle-seconds', type=int, default=30)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        parser.error('output already exists; do not overwrite evidence')
    try:
        report = collect(args)
        with args.output.open('x', encoding='utf-8') as output:
            json.dump(report, output, indent=2)
            output.write('\n')
    except (CollectionError, EOFError, KeyboardInterrupt, OSError) as exc:
        # Never print arbitrary OSError path or system details.
        parser.exit(1, f'Collection incomplete: {exc if isinstance(exc, CollectionError) else "interrupted or output unavailable"}\n')
    print('Sanitized 21-sample memory trend saved; retained paths and leak gate remain unverified.')


if __name__ == '__main__':
    main()
