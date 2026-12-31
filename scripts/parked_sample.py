#!/usr/bin/env python3
"""API 27 parked diagnostics. No device I/O at import time."""
import argparse
import json
import math
import re
import subprocess
import time

PKG = 'com.aion.assistant'
MAIN = PKG + '/' + PKG + '.ui.MainActivity'
LAMP = '.daynight.LampObserverService'
MARK = '---PROFILEDATA---'
LIMIT = 2**63 - 1
# Linux arm/arm64 userspace ABI USER_HZ (not kernel CONFIG_HZ).
CPU_TICKS_PER_SECOND = 100


def read(serial, port, *args):
    try:
        p = subprocess.run(['adb', '-P', str(port), '-s', serial, 'shell', *args],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                           stdin=subprocess.DEVNULL, timeout=12)
        if not p.returncode:
            return p.stdout.decode('utf8', 'replace').strip()
        if args[0] == 'pidof' and p.returncode == 1 and not p.stdout and not p.stderr:
            return ''
    except (OSError, subprocess.SubprocessError):
        pass
    return None


def verify(get, emulator):
    sdk, model, device = [get('getprop', key) for key in
                          ('ro.build.version.sdk', 'ro.product.model', 'ro.product.device')]
    vehicle = model == 'G6SA-r8a7796' and device == 'g6sa'
    virtual = 'redroid8_arm64' in (model, device) and model != 'G6SA-r8a7796' and device != 'g6sa'
    if sdk != '27' or not model or not device or not (virtual if emulator else vehicle):
        raise ValueError('target_rejected')
    if not re.fullmatch(r'package:/[^\n]+\.apk', get('pm', 'path', PKG) or ''):
        raise ValueError('package_unverified')


def snapshot(get, phase):
    pid = get('pidof', PKG)
    state = 'absent' if pid == '' else 'present' if re.fullmatch('[1-9][0-9]*', pid or '') else 'unknown'
    services = get('dumpsys', 'activity', 'services', PKG) or ''
    lamp = 'unknown'
    if re.search(r'(?m)^\s*\* ServiceRecord\{[^\n}]* ' + re.escape(PKG + '/') +
                 '(?:' + re.escape(PKG) + ')?' + re.escape(LAMP) + r'[ }]', services):
        lamp = 'record_seen'
    elif 'ACTIVITY MANAGER SERVICES' in services and '(nothing)' in services:
        lamp = 'not_listed'
    mode = get('settings', 'get', 'secure', 'ui_night_mode')
    return dict(phase=phase, process=state, lamp_service=lamp,
                ui_night_mode=int(mode) if mode in ('0', '1', '2') else None)


def resource_point(get):
    raw = get('pidof', PKG)
    if not re.fullmatch(r'[1-9][0-9]*', raw or ''):
        return None
    cmdline = get('cat', f'/proc/{raw}/cmdline')
    if cmdline is None or cmdline.rstrip('\0') != PKG:
        return None
    stat = get('cat', f'/proc/{raw}/stat') or ''
    prefix, sep, tail = stat.rpartition(') ')
    fields = tail.split()
    if not sep or not prefix.startswith(raw + ' (') or len(fields) < 20 or not fields[19].isdigit():
        return None
    # /proc/PID/stat aggregates threads. PID/schedstat measures only the leader.
    cpu = sum(map(int, fields[11:13])) if all(x.isdigit() for x in fields[11:13]) else None
    now = time.monotonic_ns()
    memory = get('dumpsys', 'meminfo', raw) or ''
    header = re.findall(r'MEMINFO in pid (\d+) \[([^\]]+)\]', memory)
    totals = re.findall(r'(?m)^\s*TOTAL PSS:\s+(\d+)(?:\s|$)', memory)
    if not totals:
        totals = re.findall(r'(?m)^\s*TOTAL\s+(\d+)(?:\s|$)', memory)
    pss = int(totals[0]) if header == [(raw, PKG)] and len(totals) == 1 else None
    verified = (get('cat', f'/proc/{raw}/stat') or '').rpartition(') ')[2].split()
    if len(verified) < 20 or verified[19] != fields[19] or get('pidof', PKG) != raw:
        return None
    return dict(pid=int(raw), start_ticks=int(fields[19]), cpu_ticks=cpu, pss_kib=pss, sampled_ns=now)


def resources(get, count, seconds, validate):
    points = []
    for index in range(count):
        if index:
            time.sleep(seconds)
            validate()
        points.append(resource_point(get))
    first = next((p for p in points if p), None)
    for previous, current in zip([None] + points, points):
        if current is None:
            continue
        current['cpu_pct_one_core'] = None
        current['since_first_ms'] = (current['sampled_ns'] - first['sampled_ns']) // 1_000_000
        if (previous and (current['pid'], current['start_ticks']) == (previous['pid'], previous['start_ticks'])
                and previous['cpu_ticks'] is not None and current['cpu_ticks'] is not None
                and current['cpu_ticks'] >= previous['cpu_ticks']):
            elapsed = current['sampled_ns'] - previous['sampled_ns']
            if elapsed > 0:
                current['cpu_pct_one_core'] = round(100 * 1_000_000_000 * (current['cpu_ticks'] - previous['cpu_ticks'])
                                                     / (elapsed * CPU_TICKS_PER_SECOND), 3)
    complete = all(p and p['pss_kib'] is not None for p in points) and all(
        p and p['cpu_pct_one_core'] is not None for p in points[1:])
    return dict(status='ok' if complete else 'partial', phase='resources', requested=count,
                samples=points, wait_s=seconds, cpu_ticks_per_second=CPU_TICKS_PER_SECOND)


def stats_since(section):
    # API 27 emits separate process and per-window clocks.
    values = re.findall(r'(?m)^[ \t]*Stats since:[ \t]*([^\n]*)', section)
    if not values:
        return None
    if len(values) != 1 or not re.fullmatch(r'[0-9]+(?:ns)?', values[0].strip()):
        raise ValueError('invalid_stats_since')
    return values[0].strip().rstrip('ns')


def parse(text):
    if not text:
        raise ValueError('missing')
    if re.search('truncat|timed out', text, re.I) or text.count(MARK) % 2:
        raise ValueError('truncated')
    pid = re.findall(r'Graphics info for pid (\d+) \[' + re.escape(PKG) + r'\]', text)
    if len(pid) != 1:
        raise ValueError('unknown_process')
    epoch = stats_since(re.split(r'(?m)^[ \t]*Window:', text, maxsplit=1)[0])
    windows = {}
    parts = text.split(MARK)
    if len(parts) > 1 and re.search(r'(?m)^[ \t]*Window:', parts[-1]):
        raise ValueError('truncated')
    for i in range(1, len(parts), 2):
        section = re.split(r'(?m)^[ \t]*Window:', parts[i-1])
        if len(section) != 2:
            raise ValueError('ambiguous_window')
        name, _, detail = section[1].partition('\n')
        name = name.strip()
        if name in windows:
            raise ValueError('ambiguous_window')
        lines = parts[i].strip().splitlines()
        if not lines:
            raise ValueError('missing_header')
        header = lines[0].rstrip(',').split(',')
        keys = ['Flags', 'IntendedVsync', 'FrameCompleted']
        if any(header.count(k) != 1 for k in keys):
            raise ValueError('unknown_header')
        cols = [header.index(k) for k in keys]
        rows, invalid, excluded = {}, 0, 0
        for line in lines[1:]:
            fields = line.strip().rstrip(',').split(',')
            if len(fields) != len(header):
                raise ValueError('truncated')
            try:
                flag, start, end = (int(fields[c]) for c in cols)
            except ValueError:
                invalid += 1
                continue
            if flag > 0:
                excluded += 1
                continue
            if flag < 0 or not 0 < start < end < LIMIT or start in rows:
                invalid += 1
                continue
            rows[start] = end
        windows[name] = rows, invalid, excluded, stats_since(detail)
    if not windows:
        raise ValueError('missing_profile')
    return pid[0], epoch, windows


def delta(first, second):
    p, t, a = parse(first)
    q, u, b = parse(second)
    if p != q:
        raise ValueError('process_restarted')
    if t != u:
        raise ValueError('stats_reset')
    if a.keys() != b.keys():
        raise ValueError('window_changed')
    if len(a) == 1 and '' not in a:
        name = next(iter(a))
    elif a.keys() == {MAIN, ''}:
        # API 27: one untitled overlay alongside the activity. Never pool their frames.
        name = MAIN
        if any(a[k][3] is None or a[k][3] != b[k][3] for k in a):
            raise ValueError('window_stats_reset')
    else:
        raise ValueError('ambiguous_window')
    old, bad0, skip0, start0 = a[name]
    new, bad1, skip1, start1 = b[name]
    if start0 != start1:
        raise ValueError('window_stats_reset')
    out = dict(window_count=len(a), main_activity=name == MAIN,
               invalid_before=bad0, invalid_after=bad1, before=len(old), after=len(new),
               excluded_before=skip0, excluded_after=skip1)
    if not old or not new:
        return dict(out, status='empty_or_invalid')
    overlap = old.keys() & new.keys()
    if not overlap or max(old) not in overlap:
        return dict(out, status='possible_truncation_or_reset')
    # A rolling history can evict a prefix, not a hole within retained rows.
    earliest = min(overlap)
    if any(k > earliest for k in old.keys() - overlap):
        return dict(out, status='inconsistent_rows')
    added = new.keys() - old.keys()
    if any(old[k] != new[k] for k in overlap) or any(k <= max(old) for k in added):
        return dict(out, status='inconsistent_rows')
    ms = sorted((new[k]-k)/1e6 for k in added)
    out.update(n=len(ms), history_evicted=bool(old.keys()-new.keys()))
    if not ms:
        return dict(out, status='no_new_frames')
    return dict(out, status='partial' if bad0 or bad1 else 'ok',
                p50_ms=ms[(len(ms)-1)//2], p95_ms=ms[math.ceil(.95*len(ms))-1], max_ms=ms[-1])


def main(argv=None):
    parser = argparse.ArgumentParser(allow_abbrev=False)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--port', type=int, required=True, help='local adb server port')
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--parked-confirmed', action='store_true')
    group.add_argument('--emulator', action='store_true')
    parser.add_argument('phase', choices=['frames', 'day-before', 'day-after', 'wake-before', 'wake-after', 'resources'])
    parser.add_argument('--seconds', type=int, choices=range(1, 11), default=1)
    parser.add_argument('--samples', type=int, choices=range(2, 13), default=3)
    parser.add_argument('--interval', type=int, choices=range(1, 601), default=5, help='resources: seconds between each independent snapshot')
    parser.add_argument('--wake-observed-ms', type=int, help='human-observed wake-to-usable duration, wake-after only')
    args = parser.parse_args(argv)
    if args.wake_observed_ms is not None and (args.phase != 'wake-after' or args.wake_observed_ms < 0):
        parser.error('wake observation requires wake-after and nonnegative duration')
    if not 1 <= args.port <= 65535 or not re.fullmatch('[A-Za-z0-9][A-Za-z0-9._:-]{0,126}', args.serial):
        parser.error('invalid serial or port')

    def get(*cmd):
        return read(args.serial, args.port, *cmd)

    try:
        verify(get, args.emulator)
        if args.phase == 'frames':
            command = ('dumpsys', 'gfxinfo', PKG, 'framestats')
            first = get(*command)
            parse(first)
            time.sleep(args.seconds)
            verify(get, args.emulator)
            result = delta(first, get(*command))
            result.update(wait_s=args.seconds, phase='frames')
        elif args.phase == 'resources':
            result = resources(get, args.samples, args.interval, lambda: verify(get, args.emulator))
        else:
            result = snapshot(get, args.phase)
            result['status'] = 'partial' if any(x in (None, 'unknown') for x in result.values()) else 'ok'
            if args.phase == 'wake-after':
                result['wake_to_usable_ms'] = args.wake_observed_ms
                result['wake_to_usable_source'] = 'operator' if args.wake_observed_ms is not None else 'unmeasured'
    except ValueError as err:
        result = dict(status=str(err))
    print(json.dumps(dict(result, target='emulator' if args.emulator else 'parked')))
    return 0 if result['status'] == 'ok' else 2


if __name__ == '__main__':
    raise SystemExit(main())
