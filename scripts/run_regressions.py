#!/usr/bin/env python3
"""Secret-free JVM regressions against current production sources; never Android UID evidence."""
from pathlib import Path
import subprocess, tempfile, shutil, sys, json, hashlib
ROOT=Path(__file__).resolve().parents[1]
TESTS=ROOT/'tests'
RESULTS=ROOT/'build/regression-results'
RESULTS.mkdir(parents=True,exist_ok=True)
rows=[]
def call(name,args,timeout=180):
    p=subprocess.run(args,cwd=ROOT,text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=timeout)
    (RESULTS/(name+'.log')).write_text(p.stdout)
    print(p.stdout,flush=True)
    rows.append({'suite':name,'exit':p.returncode,'evidence_layer':'host-JVM / framework stubs or loopback sockets; NOT Android/system/car'})
    if p.returncode: raise RuntimeError(name+' FAILED')
try:
    call('parked-sample',[sys.executable,'-B',str(TESTS/'parked-sample/run.py')])
    call('network-report',[sys.executable,str(TESTS/'network-report/run.py')])
    call('backkey',[sys.executable,str(TESTS/'backkey/run.py')])
    call('backkey-window',[sys.executable,str(TESTS/'backkey/window.py')])
    call('backkey-drag',[sys.executable,str(TESTS/'backkey/drag.py')])
    call('wallpaper-restore',[sys.executable,str(TESTS/'wallpaper/restore.py')])
    call('fileshare-labels',[sys.executable,str(TESTS/'fileshare/labels.py')])
    call('apps-preview',[sys.executable,str(TESTS/'ui/apps_preview.py')])
    call('stats-page',[sys.executable,str(TESTS/'ui/stats_page.py')])
    call('page-cache',[sys.executable,str(TESTS/'ui/page_cache.py')])
    call('pill-retry',[sys.executable,str(TESTS/'ui/pill_retry.py')])
    call('daynight',[sys.executable,str(TESTS/'daynight/run.py')])
    call('network',['sh',str(TESTS/'network/run.sh'),str(ROOT),'strict','16'],240)
    with tempfile.TemporaryDirectory(prefix='aion-fs-life-') as tmp:
        tmp=Path(tmp);src=tmp/'src';shutil.copytree(TESTS/'fileshare/src',src)
        production=ROOT/'app/src/main/java/com/aion/assistant/fileshare/FileShareService.java'
        target=src/'com/aion/assistant/fileshare/FileShareService.java'
        target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(production,target)
        sources=sorted(str(p) for p in src.rglob('*.java'))
        out=tmp/'classes';out.mkdir()
        call('fileshare-compile',['javac','--release','8','-encoding','UTF-8','-d',str(out)]+sources)
        modes=['destroy-io','destroy-runtime','destroy-error','destroy-success','overlap-io','overlap-runtime','overlap-success','capture-ctor','stale-stop-throws','superseded-io','superseded-runtime','superseded-success','superseded-live-no-destroy','both-running','current-io','current-runtime','current-error','current-stop-throws','disabled','explicit-stop','start-failure','restart-live','restart-pending','restart-drained','rotate','initial-lock','ctor-failure','failure-log-failure','success-log-failure']
        for mode in modes:
            call('fileshare-'+mode,['java','-ea','-cp',str(out),'IndependentLifecycleTest',mode],20)
    # Mandatory suites: a missing runner is a gate failure, never a silently skipped test.
    required={
        'b3': ('run_ci.py','--output-dir'),
        'b2': ('run.py','--out'),
        'b8': ('run_ci.py','--output'),
        'a4b4': ('run_ci.py','--output-dir'),
        'c8': ('run_ci.py','--output-dir'),
        'c6': ('run_ci.py','--output-dir'),
    }
    for suite,(entry,out_flag) in required.items():
        runner=TESTS/suite/entry
        if not runner.is_file(): raise RuntimeError('MISSING_REQUIRED_SUITE '+suite)
        # A4/B4 refuses pre-existing output, preventing stale results from being reused.
        output=RESULTS/suite
        if suite in ('a4b4','c6'):
            output=Path(tempfile.mkdtemp(prefix=suite+'-',dir=RESULTS))/'run'
        call(suite,[sys.executable,str(runner),'--source-root',str(ROOT),out_flag,str(output)],600)
except Exception as error:
    print(str(error),file=sys.stderr)
    sys.exit(1)
finally:
    (RESULTS/'summary.json').write_text(json.dumps(rows,indent=2)+'\n')
print('HOST_REGRESSIONS_PASS (not Android UID/system/car acceptance)')
