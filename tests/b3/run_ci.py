#!/usr/bin/env python3
"""Portable Store-only JVM contract suite. Requires Python 3 and JDK 11+.

Loads CURRENT full BootTaskStore.java/BootTask.java from --source-root.
Never compiles Receiver/Executor/TaskRunManager; never writes source-root.
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

PACKAGE = Path('com/aion/assistant/boottask')
NAMES = ('BootTaskStore.java', 'BootTask.java')
MODES = ('identity-matrix', 'source-sequences', 'restart-states',
         'commit-boundaries', 'concurrency', 'invalid-model')

def digest(data):
    return hashlib.sha256(data).hexdigest()

def resolve_sources(root):
    # Accept repository root, Java source root, old snapshot src, or package dir.
    for folder in (root / 'app/src/main/java' / PACKAGE,
                   root / 'src/main/java' / PACKAGE,
                   root / 'src' / PACKAGE,
                   root / PACKAGE, root):
        if all((folder / name).is_file() for name in NAMES):
            return {name: (folder / name).resolve() for name in NAMES}
    raise ValueError('No complete BootTaskStore.java + BootTask.java pair under ' + str(root))

def execute(command, timeout):
    try:
        process = subprocess.run(command, capture_output=True, text=True, timeout=timeout)
        return process.returncode, process.stdout + process.stderr
    except subprocess.TimeoutExpired as error:
        return -1, 'TIMEOUT: ' + str(error)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-root', required=True, type=Path,
                        help='repository root, Java source root, src, or boottask package directory')
    parser.add_argument('--output-dir', '--output', type=Path,
                        default=Path.cwd() / 'store-ci-results',
                        help='parent for a fresh per-run artifact directory')
    parser.add_argument('--scenario', action='append', choices=MODES,
                        help='repeat to select scenarios; default runs all six')
    parser.add_argument('--timeout', type=int, default=60,
                        help='seconds per compile/scenario (default 60)')
    args = parser.parse_args()
    if args.timeout < 1:
        parser.error('--timeout must be positive')
    java, javac = shutil.which('java'), shutil.which('javac')
    if not java or not javac:
        parser.error('java and javac are required (JDK 11+)')
    try:
        inputs = resolve_sources(args.source_root.resolve())
    except ValueError as error:
        parser.error(str(error))
    support = Path(__file__).resolve().parent / 'store_ci/src'
    stubs = sorted(support.rglob('*.java'))
    if not (support / 'StoreCiRegression.java').is_file() or len(stubs) != 9:
        parser.error('Missing Store-only support tree; copy run_ci.py AND store_ci/')
    args.output_dir.mkdir(parents=True, exist_ok=True)
    artifacts = Path(tempfile.mkdtemp(prefix='run-', dir=str(args.output_dir.resolve())))
    snapshot = artifacts / 'src'
    classes = artifacts / 'classes'
    (snapshot / PACKAGE).mkdir(parents=True)
    classes.mkdir()
    hashes = {}
    for name, path in inputs.items():
        data = path.read_bytes()
        hashes[name] = digest(data)
        target = snapshot / PACKAGE / name
        if target.resolve() == path:
            raise ValueError('Refusing to overwrite input source')
        target.write_bytes(data)
    sources = sorted(snapshot.rglob('*.java')) + stubs
    # Explicit sources + isolated sourcepath exclude stale Receiver or executor classes.
    command = [javac, '--release', '8', '-Xlint:all', '-sourcepath', str(snapshot),
               '-d', str(classes)] + [str(path) for path in sources]
    code, text = execute(command, args.timeout)
    (artifacts / 'compile.log').write_text(text)
    summary = {
        'scope': 'STORE-ONLY SOFTWARE STUBS; NOT ANDROID BROADCAST/DEVICE VALIDATION',
        'time': datetime.datetime.now().astimezone().isoformat(),
        'source_root': str(args.source_root.resolve()),
        'input_files': {name: str(path) for name, path in inputs.items()},
        'source_sha256': hashes,
        'support_sha256': {str(p.relative_to(support)): digest(p.read_bytes()) for p in stubs},
        'compile_command': command, 'compile_exit_code': code,
        'java_version': execute([java, '-version'], args.timeout)[1].strip(),
        'artifacts': str(artifacts), 'results': []
    }
    if code == 0:
        for mode in (args.scenario or MODES):
            run = [java, '-ea', '-cp', str(classes), 'StoreCiRegression', mode]
            result, log = execute(run, args.timeout)
            (artifacts / (mode + '.log')).write_text(log)
            match = re.search(r'^RESULT PASS ' + re.escape(mode) + r' checks=(\d+)$', log, re.M)
            ok = result == 0 and match is not None
            summary['results'].append({'scenario': mode, 'passed': ok,
                                       'checks': int(match.group(1)) if match else 0,
                                       'exit_code': result, 'command': run,
                                       'log': mode + '.log'})
            print(('PASS ' if ok else 'FAIL ') + mode, flush=True)
    else:
        print('FAIL compilation\n' + text, file=sys.stderr)
    after = {name: digest(path.read_bytes()) for name, path in inputs.items()}
    summary.update(source_sha256_after=after, input_unchanged=after == hashes,
                   scenarios=len(summary['results']),
                   passed=sum(r['passed'] for r in summary['results']),
                   failed=sum(not r['passed'] for r in summary['results']),
                   checks=sum(r['checks'] for r in summary['results']))
    summary['passed_all'] = code == 0 and bool(summary['results']) and summary['failed'] == 0 and summary['input_unchanged']
    (artifacts / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n')
    print(json.dumps({k: summary[k] for k in ('passed_all', 'scenarios', 'passed', 'failed', 'checks', 'input_unchanged', 'source_sha256', 'artifacts')}, indent=2))
    return 0 if summary['passed_all'] else 1

if __name__ == '__main__':
    sys.exit(main())
