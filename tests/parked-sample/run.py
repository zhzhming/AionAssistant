#!/usr/bin/env python3
"""Hermetic fixtures. Child processes are forbidden, including adb."""
import contextlib
import io
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
import parked_sample as s

BASE = '0,100,8000100,\n0,200,20000200,'
MORE = '0,300,10000300,\n0,400,30000400,'
HEAD = '** Graphics info for pid 9876 [com.aion.assistant] **\nStats since: 300ns\nJanky frames: 99%\n'
ARGS = ['--serial', 'hidden:5559', '--port', '5037', '--parked-confirmed']


def win(rows, name='private-window'):
    return f'Window: {name}\n---PROFILEDATA---\nFlags,IntendedVsync,FrameCompleted,\n{rows}\n---PROFILEDATA---\n'


A = HEAD + win(BASE)
B = HEAD + win(BASE + '\n' + MORE)


class Test(unittest.TestCase):
    def test_delta(self):
        d = s.delta(A, B)
        self.assertEqual((d['status'], d['n'], d['p50_ms'], d['p95_ms']), ('ok', 2, 10, 30))
        self.assertEqual(s.delta(A, A)['status'], 'no_new_frames')
        self.assertEqual(s.delta(A, HEAD+win(''))['status'], 'empty_or_invalid')
        self.assertNotIn('p95_ms', s.delta(A, HEAD+win(MORE)))
        self.assertTrue(s.delta(A, B.replace(BASE, BASE.splitlines()[1]))['history_evicted'])

    def test_window_continuity(self):
        def stamp(text, value):
            return text.replace(s.MARK, 'Stats since: '+value+'ns\n'+s.MARK, 1)
        a, b = stamp(A, '700'), stamp(B, '700')
        self.assertEqual(s.delta(a, b)['status'], 'ok')
        for end, reason in [(B, 'window_stats_reset'), (stamp(B, '800'), 'window_stats_reset'),
                            (stamp(B, 'bad'), 'invalid_stats_since'), (stamp(b, '700'), 'invalid_stats_since'),
                            (b+win(BASE,'dialog'), 'window_changed')]:
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, reason):
                s.delta(a, end)
        old = HEAD+win(BASE+'\n'+MORE.splitlines()[0])
        gap = B.replace(BASE, BASE.splitlines()[0])
        self.assertEqual(s.delta(old, gap)['status'], 'inconsistent_rows')
        self.assertNotIn('p95_ms', s.delta(old, gap))

    def test_main_with_untitled_window(self):
        def stamped(rows, name, epoch):
            return win(rows,name).replace(s.MARK, f'Stats since: {epoch}ns\n'+s.MARK, 1)
        main = stamped(BASE, s.MAIN, 700)
        next_main = stamped(BASE+'\n'+MORE, s.MAIN, 700)
        extra = stamped(BASE, '', 800)
        old = HEAD+main+extra
        new = HEAD+extra+next_main
        d = s.delta(old, new)
        self.assertEqual((d['status'],d['window_count'],d['main_activity'],d['n']), ('ok',2,True,2))
        self.assertEqual(s.delta(old, HEAD+main+stamped(MORE,'',800))['status'], 'no_new_frames')
        for end, reason in [(new.replace('800ns','801ns'), 'window_stats_reset'),
                            (HEAD+next_main+win(BASE,''), 'window_stats_reset'),
                            (new+extra,'ambiguous_window'), (HEAD+next_main,'window_changed')]:
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, reason):
                s.delta(old, end)
        with self.assertRaisesRegex(ValueError, 'ambiguous_window'):
            s.delta(HEAD+extra,HEAD+extra)

    def test_flags(self):
        rows = ['1,0,0,']*9 + ['2,0,0,']*14 + [f'0,{x},{x+10},' for x in range(91,182)]
        d = s.delta(HEAD+win('\n'.join(rows[:25])), HEAD+win('\n'.join(rows)))
        self.assertEqual((d['status'], d['after'], d['n']), ('ok', 91, 89))
        self.assertEqual((d['excluded_before'], d['excluded_after'], d['invalid_after']), (23,23,0))

    def test_corrupt(self):
        bad = '-1,500,501,\n0,600,600,\n0,700,9223372036854775807,\n0,800,x,'
        d = s.delta(A, B.replace(MORE, MORE+'\n'+bad))
        self.assertEqual((d['status'], d['invalid_after'], d['n']), ('partial', 4, 2))
        self.assertEqual(s.delta(A, B.replace('8000100', '8000101'))['status'], 'inconsistent_rows')

    def test_refuse(self):
        for text, why in [(None, 'missing'), (HEAD, 'missing_profile'), ('noise', 'unknown_process'),
                          (B[:-5], 'truncated'), (B+'Window: unfinished', 'truncated'), (B.replace(MORE, '0,1'), 'truncated'),
                          (B.replace('9876', '9877'), 'process_restarted'),
                          (B.replace('300ns', '333ns'), 'stats_reset'),
                          (B.replace('private', 'other'), 'window_changed'),
                          (B+win(BASE), 'ambiguous_window')]:
            with self.subTest(why=why), self.assertRaisesRegex(ValueError, why):
                s.delta(A, text)
        with self.assertRaisesRegex(ValueError, 'ambiguous_window'):
            s.delta(A+win(BASE,'two'), B+win(MORE,'two'))

    def test_identity(self):
        for sdk, model, dev, emu in [('26','G6SA-r8a7796','g6sa',False), ('27','G6SA-r8a7796','g6sa',True),
                                     ('27','fakeG6SA-r8a7796','g6sa',False), ('27','x','redroid8_arm64',False),
                                     ('27','x','redroid8_arm64x',True)]:
            with self.assertRaisesRegex(ValueError, 'target_rejected'):
                s.verify(iter_get([sdk,model,dev]), emu)
        with self.assertRaisesRegex(ValueError, 'package_unverified'):
            s.verify(iter_get(['27','x','redroid8_arm64',None]), True)
        s.verify(iter_get(['27','x','redroid8_arm64','package:/hidden/base.apk']), True)

    def test_state(self):
        service = '* ServiceRecord{abc u0 com.aion.assistant/.daynight.LampObserverService}\nprivate'
        d = s.snapshot(iter_get(['9876',service,'2']), 'wake-after')
        self.assertEqual(d, dict(phase='wake-after', process='present', lamp_service='record_seen', ui_night_mode=2))
        d = s.snapshot(iter_get([None,'denied','null']), 'day-before')
        self.assertEqual((d['process'],d['lamp_service'],d['ui_night_mode']), ('unknown','unknown',None))

    def test_cli(self):
        with contextlib.redirect_stderr(io.StringIO()):
            for args in [[], ARGS[:-1], ARGS+['--emulator'], ARGS+['--port','65536']]:
                with self.assertRaises(SystemExit):
                    s.main(args+['frames'])
        probes = ['27','G6SA-r8a7796','g6sa','package:/hidden/base.apk']
        buf = io.StringIO()
        with patch.object(s,'read',side_effect=probes+[A]+probes+[B]) as read, \
                patch.object(s.time,'sleep'), contextlib.redirect_stdout(buf):
            self.assertEqual(s.main(ARGS+['frames']), 0)
        self.assertEqual(json.loads(buf.getvalue())['n'], 2)
        self.assertNotRegex(buf.getvalue(), 'private|9876|hidden|5559|99%')
        self.assertEqual(read.call_args[0], ('hidden:5559',5037,'dumpsys','gfxinfo',s.PKG,'framestats'))


def iter_get(values):
    items = iter(values)
    return lambda *args: next(items)


class ResourceTest(unittest.TestCase):
    def test_pid_and_cpu_window(self):
        stat='17 (com.aion.assistant) S ' + '0 '*10 + '80 20 ' + '0 '*6 + '42'
        commands={('pidof',s.PKG):'17',('cat','/proc/17/cmdline'):s.PKG+'\0',
                  ('cat','/proc/17/stat'):stat,
                  ('dumpsys','meminfo','17'):'** MEMINFO in pid 17 [com.aion.assistant] **\n TOTAL 1024 7 8'}
        point=s.resource_point(lambda *args: commands.get(args)); self.assertEqual(point['pss_kib'],1024); self.assertEqual(point['cpu_ticks'],100)
        with patch.object(s,'resource_point',side_effect=[point,dict(point,sampled_ns=point['sampled_ns']+2_000_000_000,cpu_ticks=110)]),patch.object(s.time,'sleep'):
            output=s.resources(None,2,2,lambda: None)
        self.assertEqual(output['samples'][1]['cpu_pct_one_core'],5)
        commands[('cat','/proc/17/cmdline')]='some.other.package'
        self.assertIsNone(s.resource_point(lambda *args: commands.get(args)))

    def test_pid_reuse_and_missing_data_are_partial(self):
        a=dict(pid=17,start_ticks=42,cpu_ticks=1,pss_kib=200,sampled_ns=1)
        b=dict(a,start_ticks=43,cpu_ticks=2,pss_kib=None,sampled_ns=2)
        with patch.object(s,'resource_point',side_effect=[a,b]),patch.object(s.time,'sleep'):
            result=s.resources(None,2,2,lambda: None)
        self.assertEqual(result['status'],'partial')
        self.assertIsNone(result['samples'][1]['cpu_pct_one_core'])

if __name__ == '__main__':
    with patch.object(s.subprocess, 'run', side_effect=AssertionError('child process forbidden')):
        unittest.main(verbosity=2)
