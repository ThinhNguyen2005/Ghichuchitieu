"""Read-only Android 14 battery/job trend collector for a disposable benchmark emulator.

No network, device mutation, raw tags/UIDs/dumps, upload, or power/Vitals conclusion.
AOSP checkin format 36 is intentionally pinned; unknown formats fail closed.
"""
import argparse
import csv
import datetime as dt
import json
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGES = {'com.notepay.benchmark', 'com.notepay.full.benchmark'}
PRESETS = {'warm_silk', 'minimal_canvas'}
SCENARIOS = {'connected_idle', 'offline_idle', 'reconnect', 'signedout_idle'}


class EvidenceError(RuntimeError):
    pass


def guard(serial, package, commit, apk_sha):
    if not re.fullmatch(r'emulator-[0-9]+', serial) or package not in PACKAGES:
        raise EvidenceError('benchmark emulator packages only')
    if not re.fullmatch(r'[0-9a-f]{40}', commit) or not re.fullmatch(r'[0-9a-f]{64}', apk_sha):
        raise EvidenceError('exact commit and APK SHA-256 required')


def adb(serial, *args):
    try:
        return subprocess.run(['adb', '-s', serial, *args], check=True, capture_output=True,
                              text=True, timeout=30).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        raise EvidenceError('read-only ADB request failed') from None


def verify_apk(serial, package, apk_sha):
    if adb(serial, 'shell', 'getprop', 'ro.kernel.qemu') != '1' or adb(serial, 'shell', 'getprop', 'ro.build.version.sdk') != '34':
        raise EvidenceError('only API34 emulator with known format supported')
    paths = adb(serial, 'shell', 'pm', 'path', package).splitlines()
    if len(paths) != 1 or not re.fullmatch(r'package:/data/app/[A-Za-z0-9_./=+~-]+/base\.apk', paths[0]):
        raise EvidenceError('single installed benchmark APK required')
    path = paths[0].removeprefix('package:')
    digest = adb(serial, 'shell', 'sha256sum', path).split()
    if digest != [apk_sha, path]:
        raise EvidenceError('installed APK hash mismatch')
    raw = adb(serial, 'shell', 'cmd', 'package', 'list', 'packages', '-U', package)
    match = re.fullmatch(r'package:' + re.escape(package) + r' uid:(\d+)', raw)
    if not match or int(match[1]) < 10000:
        raise EvidenceError('unique application UID not confirmed')
    return int(match[1])  # private in-memory identity, not report data


def verify_fixture(raw, package, count, date, preset):
    if count not in {100, 1000, 10000} or preset not in PRESETS:
        raise EvidenceError('unknown #91 fixture')
    try:
        if dt.date.fromisoformat(date).isoformat() != date:
            raise ValueError
        start = raw.index('<hierarchy')
        end = raw.index('</hierarchy>') + len('</hierarchy>')
        nodes = ET.fromstring(raw[start:end])
    except (ET.ParseError, ValueError):
        raise EvidenceError('fixture marker XML unavailable') from None
    marker = f'BENCHMARK_READY:{count}:{date}:{preset}'
    if not any(n.get('package') == package and n.get('text') == marker for n in nodes.iter('node')):
        raise EvidenceError('exact fixture marker not visible')


def nonnegative(text):
    if not re.fullmatch(r'\d+', text):
        raise EvidenceError('unsupported checkin counter format')
    return int(text)


def parse_checkin(raw, uid, package):
    """AOSP Android14 checkin v36. Never return raw tags/UID/timestamp."""
    try:
        rows = list(csv.reader(raw.splitlines(), strict=True))
    except csv.Error:
        raise EvidenceError('malformed CSV') from None
    versions = [r for r in rows if r[:4] == ['9', '0', 'i', 'vers']]
    if len(versions) != 1 or len(versions[0]) < 5 or versions[0][4] != '36':
        raise EvidenceError('unknown checkin version')
    uid_mappings = [r for r in rows if r[:4] == ['9', '0', 'i', 'uid'] and len(r) >= 6 and r[4] == str(uid)]
    if uid_mappings != [['9', '0', 'i', 'uid', str(uid), package]]:
        raise EvidenceError('package UID absent, shared, or ambiguous')
    battery = [r for r in rows if r[:4] == ['9', '0', 'l', 'bt']]
    if len(battery) != 1 or len(battery[0]) != 16:
        raise EvidenceError('unsupported battery timebase row')
    bt = battery[0]
    # bt: start count, on-battery realtime/uptime, total realtime/uptime,
    # stats start clock, screen-off battery realtime/uptime, capacity fields, doze.
    timebase = (nonnegative(bt[4]), nonnegative(bt[9]))
    timings = {'battery_realtime_ms': nonnegative(bt[5]), 'screen_off_battery_ms': nonnegative(bt[10])}
    metrics = {'job_observed_ms': 0, 'job_observed_starts': 0,
               'job_completion_observed': 0, 'partial_wakelock_ms': None,
               'background_partial_wakelock_ms': None}
    seen = set()
    for row in rows:
        if row[:3] != ['9', str(uid), 'l'] or len(row) < 4:
            continue
        kind = row[3]
        if kind == 'jb':
            if len(row) != 9 or (kind, row[4]) in seen:
                raise EvidenceError('unsupported/duplicate job row')
            seen.add((kind, row[4]))
            metrics['job_observed_ms'] += nonnegative(row[5])
            metrics['job_observed_starts'] += nonnegative(row[6])
        elif kind == 'jbc':
            if len(row) < 6 or (kind, row[4]) in seen:
                raise EvidenceError('unsupported/duplicate job completion row')
            seen.add((kind, row[4]))
            # Internal stop-reason layout is platform/module dependent. Sum only;
            # reason classification requires matching local Inspector/Perfetto evidence.
            metrics['job_completion_observed'] += sum(nonnegative(x) for x in row[5:])
        elif kind == 'awl':
            if len(row) != 6 or kind in seen:
                raise EvidenceError('unsupported/duplicate aggregated wakelock row')
            seen.add(kind)
            metrics['partial_wakelock_ms'] = nonnegative(row[4])
            metrics['background_partial_wakelock_ms'] = nonnegative(row[5])
    return timebase, timings, metrics


def interval(before, after, elapsed_ms):
    if before[0] != after[0]:
        raise EvidenceError('battery stats epoch changed; no valid delta')
    if elapsed_ms <= 0:
        raise EvidenceError('invalid elapsed window')
    battery_ms = after[1]['battery_realtime_ms'] - before[1]['battery_realtime_ms']
    off_ms = after[1]['screen_off_battery_ms'] - before[1]['screen_off_battery_ms']
    if battery_ms < elapsed_ms * .9 or off_ms < battery_ms * .9 or off_ms > battery_ms or battery_ms > elapsed_ms * 1.1:
        raise EvidenceError('window not demonstrably on battery and screen off')
    deltas = {}
    for key, value in after[2].items():
        initial = before[2][key]
        if initial is None or value is None:
            deltas[key] = None  # no row is not zero evidence
        elif value < initial:
            raise EvidenceError('counter decreased; invalid delta')
        else:
            deltas[key] = value - initial
    return {'elapsed_ms_host': elapsed_ms, 'on_battery_ms': battery_ms,
            'screen_off_battery_ms': off_ms, 'observed_deltas': deltas}


def snapshot(serial, package, uid):
    # -c is current stats in checkin format; --checkin may consume saved prior data.
    return parse_checkin(adb(serial, 'shell', 'dumpsys', 'batterystats', '-c', '--charged', package), uid, package)


def collect(args):
    guard(args.serial, args.package, args.commit, args.apk_sha256)
    if not 30 <= args.minutes <= 240:
        raise EvidenceError('matched windows must be 30–240 minutes')
    uid = verify_apk(args.serial, args.package, args.apk_sha256)
    verify_fixture(adb(args.serial, 'shell', 'uiautomator', 'dump', '/dev/tty'), args.package,
                   args.fixture_count, args.fixture_date, args.preset)
    input('On the disposable emulator, set the attested scenario and turn the screen off. Press Enter: ')
    begin = snapshot(args.serial, args.package, uid)
    start = time.monotonic()
    # No ADB polling during observation window.
    time.sleep(args.minutes * 60)
    end = snapshot(args.serial, args.package, uid)
    elapsed = round((time.monotonic() - start) * 1000)
    if verify_apk(args.serial, args.package, args.apk_sha256) != uid:
        raise EvidenceError('installed UID changed during observation')
    delta = interval(begin, end, elapsed)
    return {'mode': 'SYNTHETIC_BENCHMARK_DEVICE_TREND', 'api': 34, 'commit': args.commit,
            'apk_sha256': args.apk_sha256, 'package': args.package, 'fixture_count': args.fixture_count,
            'fixture_date': args.fixture_date, 'preset': args.preset, 'scenario_operator_attested': args.scenario,
            'minutes_planned': args.minutes, 'metrics': delta,
            'interpretation': 'UID aggregate observed counters; no worker-level stop reason, cloud sync or energy/Vitals verdict'}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--package', required=True, choices=sorted(PACKAGES))
    p.add_argument('--commit', required=True)
    p.add_argument('--apk-sha256', required=True)
    p.add_argument('--fixture-count', required=True, type=int, choices=[100, 1000, 10000])
    p.add_argument('--fixture-date', required=True)
    p.add_argument('--preset', required=True, choices=sorted(PRESETS))
    p.add_argument('--scenario', required=True, choices=sorted(SCENARIOS))
    p.add_argument('--minutes', type=int, default=120)
    p.add_argument('--output', type=Path, required=True)
    args = p.parse_args()
    if args.output.exists():
        p.error('existing output must not be overwritten')
    try:
        result = collect(args)
        with args.output.open('x', encoding='utf-8') as file:
            json.dump(result, file, indent=2)
            file.write('\n')
    except (EvidenceError, OSError, EOFError, KeyboardInterrupt) as error:
        p.exit(1, f'Incomplete observation: {error if isinstance(error, EvidenceError) else "interrupted/output unavailable"}\n')
    print('Sanitized observed interval saved. No battery/leak/Vitals verdict.')


if __name__ == '__main__':
    main()
