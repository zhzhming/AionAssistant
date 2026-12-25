#!/usr/bin/env python3
"""API 27 parked diagnostics. No device I/O at import time."""
import argparse
import json
import math
import re
import subprocess
import time

PKG = 'com.aion.assistant'
LAMP = '.daynight.LampObserverService'
MARK = '---PROFILEDATA---'
LIMIT = 2**63 - 1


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


def parse(text):
    if not text:
        raise ValueError('missing')
    if re.search('truncat|timed out', text, re.I) or text.count(MARK) % 2:
        raise ValueError('truncated')
    pid = re.findall(r'Graphics info for pid (\d+) \[' + re.escape(PKG) + r'\]', text)
    if len(pid) != 1:
        raise ValueError('unknown_process')
    epoch = re.search(r'Stats since:\s*(\d+)', text)
    windows = {}
    parts = text.split(MARK)
    for i in range(1, len(parts), 2):
        names = re.findall(r'(?m)^\s*Window:\s*([^\r\n]+)', parts[i-1])
        if len(names) != 1 or names[0] in windows:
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
        windows[names[0]] = rows, invalid, excluded
    if not windows:
        raise ValueError('missing_profile')
    return pid[0], epoch and epoch[1], windows


def delta(first, second):
    p, t, a = parse(first)
    q, u, b = parse(second)
    if p != q:
        raise ValueError('process_restarted')
    if t != u:
        raise ValueError('stats_reset')
    common = a.keys() & b.keys()
    if len(common) != 1:
        raise ValueError('window_changed' if not common else 'ambiguous_window')
    name = common.pop()
    old, bad0, skip0 = a[name]
    new, bad1, skip1 = b[name]
    out = dict(invalid_before=bad0, invalid_after=bad1, before=len(old), after=len(new),
               excluded_before=skip0, excluded_after=skip1)
    if not old or not new:
        return dict(out, status='empty_or_invalid')
    overlap = old.keys() & new.keys()
    if not overlap or max(old) not in overlap:
        return dict(out, status='possible_truncation_or_reset')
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
    parser.add_argument('phase', choices=['frames', 'day-before', 'day-after', 'wake-before', 'wake-after'])
    parser.add_argument('--seconds', type=int, choices=range(1, 11), default=1)
    args = parser.parse_args(argv)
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
        else:
            result = snapshot(get, args.phase)
            result['status'] = 'partial' if any(x in (None, 'unknown') for x in result.values()) else 'ok'
    except ValueError as err:
        result = dict(status=str(err))
    print(json.dumps(dict(result, target='emulator' if args.emulator else 'parked')))
    return 0 if result['status'] == 'ok' else 2


if __name__ == '__main__':
    raise SystemExit(main())
