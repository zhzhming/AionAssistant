#!/usr/bin/env python3
"""Portable host B8 CI. Production input always comes from --source-root, never a frozen fixture."""
import argparse,hashlib,json,os,shutil,subprocess,tempfile,time
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--source-root',required=True,type=Path);p.add_argument('--output',type=Path);a=p.parse_args();here=Path(__file__).resolve().parent
root=a.source_root.resolve();candidates=[root/'app/src/main/java',root/'src/main/java',root]
java=next((d for d in candidates if (d/'com/aion/assistant/display/DisplayController.java').is_file()),None)
if java is None:p.error('source root must contain app/src/main/java or be a Java source root')
O=(a.output or Path(tempfile.mkdtemp(prefix='b8-ci-'))).resolve();O.mkdir(parents=True,exist_ok=True);src=O/'src';shutil.copytree(here/'fixture',src,dirs_exist_ok=True)
settings_fixture=here/'bin/settings'
if not settings_fixture.is_file():p.error('Missing required tests/b8/bin/settings fixture; refuse incomplete CI package')
runtime_bin=O/'fixture-bin';runtime_bin.mkdir(exist_ok=True)
settings_runtime=runtime_bin/'settings';shutil.copyfile(settings_fixture,settings_runtime);settings_runtime.chmod(0o700)
names={'DisplayController':'display','BootTaskExecutor':'boottask','SystemTools':'tools'};manifest={}
for name,package in names.items():
 f=java/'com/aion/assistant'/package/(name+'.java');b=f.read_bytes();t=src/'com/aion/assistant'/package/(name+'.java');t.parent.mkdir(parents=True,exist_ok=True);t.write_bytes(b);manifest[str(f)]=hashlib.sha256(b).hexdigest()
owned=java/'com/aion/assistant/boottask/OwnedShell.java';manifest[str(owned)]=hashlib.sha256(owned.read_bytes()).hexdigest()
summary={'source_root':str(root),'source_sha256':manifest,'owned_shell':'API fault stub, not production execution','production_modified':False,'results':[],'gate':'RUNNING','output':str(O)}
(O/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
def run(name,cmd,env=None):
 start=time.monotonic()
 with (O/(name+'.log')).open('w') as log:r=subprocess.run(cmd,stdout=log,stderr=subprocess.STDOUT,env=env,timeout=150)
 text=(O/(name+'.log')).read_text();import re;m=re.search(r'ASSERTIONS_PASS=(\d+)',text)
 x={'case':name,'exit':r.returncode,'assertions':int(m.group(1)) if m else 0,'seconds':round(time.monotonic()-start,3)};summary['results'].append(x);print(json.dumps(x),flush=True)
 if r.returncode:print(text[-10000:],flush=True)
 return r.returncode==0
classes=O/'classes';classes.mkdir(exist_ok=True)
ok=run('compile',['javac','-encoding','UTF-8','-d',str(classes)]+[str(f) for f in sorted(src.rglob('*.java'))])
if ok:
 for case in ['suite','unknown','throw','commit-start','commit-clear','prefs-unknown','diagnostic','boot-quarantine','rebuild-write','rebuild-read','animations','policies']:
  d=O/('state-'+('rebuild' if case.startswith('rebuild-') else case));d.mkdir(exist_ok=True);env=os.environ.copy();env['AION_DISPLAY_STATE']=str(d);env['PATH']=str(runtime_bin)+os.pathsep+env['PATH'];cmd=['java','-cp',str(classes)]+(['AnimationTest'] if case=='animations' else ['PolicyTransactionTest'] if case=='policies' else ['B8Test',case]);ok=run(case,cmd,env) and ok
summary['total_assertions']=sum(x['assertions'] for x in summary['results']);summary['gate']='PASS_SCOPED_FULL_CLASS_STUB' if ok else 'NOT_PASS';summary['production_after_sha256']={f:hashlib.sha256(Path(f).read_bytes()).hexdigest() for f in manifest};summary['source_changed_during_run']=summary['production_after_sha256']!=manifest
(O/'summary.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary,indent=2));raise SystemExit(0 if ok else 1)
