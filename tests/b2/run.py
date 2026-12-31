#!/usr/bin/env python3
"""Freeze sources per run, compile complete production classes against host stubs."""
import argparse,pathlib,shutil,subprocess,json,hashlib,sys,os
HERE=pathlib.Path(__file__).resolve().parent
ap=argparse.ArgumentParser();ap.add_argument('--source-root',default=str(next((p for p in [pathlib.Path.cwd(),*HERE.parents] if (p/'app/src/main/java').is_dir()),pathlib.Path.cwd())));ap.add_argument('--out',default=None);ap.add_argument('--only',default='');a=ap.parse_args()
root=pathlib.Path(a.source_root);srcroot=root/'app/src/main/java';out=pathlib.Path(a.out or __import__('tempfile').mkdtemp(prefix='aion-b2-'));out.mkdir(parents=True,exist_ok=True);print('EVIDENCE '+str(out),flush=True)
build=pathlib.Path(__import__('tempfile').mkdtemp(prefix='compile-',dir=out));src=build/'src';src.mkdir()
for p in (HERE/'stubs').rglob('*.java'):
 q=src/p.relative_to(HERE/'stubs');q.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,q)
manifest={}
for name in ['TaskRunManager','BootTaskReceiver','BootTaskExecutor','OwnedShell','BootTask','BootTaskStore']:
 rel=pathlib.Path('com/aion/assistant/boottask')/(name+'.java');p=srcroot/rel;b=p.read_bytes();manifest[str(rel)]=hashlib.sha256(b).hexdigest();q=src/rel;q.parent.mkdir(parents=True,exist_ok=True)
 text=b.decode()
 if name=='OwnedShell':text=text.replace('/system/bin/setsid',shutil.which('setsid') or '/usr/bin/setsid').replace('/system/bin/sh','/bin/sh')
 q.write_text(text)
for name in ['ShellActivity','BootTaskActivity']:
 rel=pathlib.Path('com/aion/assistant/ui')/(name+'.java');p=srcroot/rel;manifest[str(rel)]=hashlib.sha256(p.read_bytes()).hexdigest();q=src/rel;q.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(p,q)
(out/'production-sha256.json').write_text(json.dumps(manifest,indent=2))
classes=build/'classes';classes.mkdir()
files=list(src.rglob('*.java'))+list((HERE/'tests').rglob('*.java'))
r=subprocess.run(['javac','-J-XX:TieredStopAtLevel=1','-encoding','UTF-8','-d',str(classes)]+list(map(str,files)),capture_output=True,text=True);(out/'compile.log').write_text(r.stdout+r.stderr)
if r.returncode:print(r.stdout+r.stderr);sys.exit(r.returncode)
cases=['concurrency','cross-kind','cancel-before','cancel-during','cancel-final','cancel-after','restore','inflight','restore-failure','diagnostics','commit-1-false','commit-1-throw','commit-2-false','commit-2-throw','commit-3-false','commit-3-throw','worker-throw','callback-throw','bounded','receiver-normal','receiver-concurrent','receiver-busy','receiver-manager-false','receiver-manager-throw','receiver-store-false','receiver-store-throw','receiver-final-false','receiver-final-throw','receiver-empty','receiver-invalid','batch-normal','batch-interrupt','batch-log','owned-preinterrupt','ui-recreate','ui-capture']
cases+=['loader-setup-failure','thread-failure-manager','thread-failure-dispatcher','crash-1','crash-2','batch-cancel-handshake','receiver-manager-setup-failure','restore-commit-false','restore-commit-throw']
if a.only:
 requested=set(a.only.split(','));unknown=requested-set(cases)
 if unknown:ap.error('unknown cases: '+','.join(sorted(unknown)))
 cases=[x for x in cases if x in requested]
if not cases:ap.error('zero test cases selected; refusing a false green')
java_opts=['-XX:TieredStopAtLevel=1']
ver_out=subprocess.run(['java','-version'],capture_output=True,text=True)
ver_txt=ver_out.stdout+ver_out.stderr
import re as _re
_m=_re.search(r'version "(\d+)',ver_txt)
if _m and int(_m.group(1))>=18: java_opts.append('-Djava.security.manager=allow')
results=[]
for case in cases:
 try:
  r=subprocess.run(['java',*java_opts,'-cp',str(classes),'B2Regression',case],capture_output=True,text=True,timeout=20)
  (out/(case+'.log')).write_text(r.stdout+r.stderr);ok=r.returncode==0 and 'RESULT PASS' in r.stdout
  print(('PASS ' if ok else 'FAIL ')+case,flush=True)
  if not ok:print((r.stdout+r.stderr)[-2500:])
  results.append({'case':case,'pass':ok,'exit':r.returncode})
 except subprocess.TimeoutExpired as e:
  (out/(case+'.log')).write_text(str(e));results.append({'case':case,'pass':False,'timeout':True});print('TIMEOUT '+case,flush=True)
(out/'summary.json').write_text(json.dumps({'source_root':str(root),'production_sha256':manifest,'adaptation':'Only OwnedShell absolute executable paths changed to host; /proc and ProcessBuilder are real; Os uses host kill subprocess. Android/UI/preferences/JSON are host test doubles.','cases':results,'passed':sum(x['pass'] for x in results),'total':len(results)},indent=2))
sys.exit(0 if all(x['pass'] for x in results) else 1)
