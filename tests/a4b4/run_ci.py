#!/usr/bin/env python3
"""Portable A4 full-class API-double CI + B4 static review. Python3 + JDK17 only.
Required siblings: make_stubs.py, A4Suite.java, A4RaceSuite.java.
No Android SDK, network, Gradle, SSH, device, or frozen production copies.
"""
import argparse,hashlib,json,re,shutil,subprocess,sys,time
from pathlib import Path
HERE=Path(__file__).resolve().parent
PATHS=['apps/AppManager.java','apps/InstalledApp.java','core/SafetyPolicy.java','taskmgr/TaskManager.java','boottask/TaskRunManager.java','ui/ToolsActivity.java','ui/TaskMgrActivity.java','tools/SystemTools.java']
DEPENDENCIES=['make_stubs.py','A4Suite.java','A4RaceSuite.java','run_ci.py']
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def scrub(s):
 return re.sub(r'//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',lambda m:' '*len(m.group()),s)
def method(src,name):
 clean=scrub(src);m=re.search(r'\b'+re.escape(name)+r'\s*\([^;{}]*\)\s*\{',clean)
 if not m:return ''
 start=m.end()-1;depth=0
 for i in range(start,len(clean)):
  if clean[i]=='{':depth+=1
  elif clean[i]=='}':
   depth-=1
   if depth==0:return src[start:i+1]
 return ''
def static_checks(src):
 rows=[]
 def ck(n,v):rows.append({'name':n,'pass':bool(v)})
 m=method(src['taskmgr/TaskManager.java'],'cleanPackagesReport')
 positions=[m.find(x) for x in ['for (String pkg:','SafetyPolicy.blocksDestructiveOperation(context,pkg)','if (force) submitted=forceStop']]
 ck('B4-01 deduplicate targets','new java.util.LinkedHashSet<>(packages)' in m)
 ck('B4-02 live SafetyPolicy inside per-package loop before submit',min(positions)>=0 and positions==sorted(positions))
 ck('B4-03 force=false protects SYSTEM/UPDATED_SYSTEM; unknown skips',all(x in m for x in ['if (!force && !protectedTarget)','getApplicationInfo(pkg,0)','ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP','catch (Throwable unknown) { protectedTarget=true; }']))
 ck('B4-04 SUBMITTED never claims process exited',all(x in m for x in ['PROTECTED/UNKNOWN','FAILED','SUBMITTED（退出状态未核实）','不代表进程已退出']))
 ck('B4-05 cancellation before per-package submit','Thread.currentThread().isInterrupted()' in m and m.index('isInterrupted()')<m.find('SafetyPolicy.blocksDestructiveOperation'))
 bridge=method(src['tools/SystemTools.java'],'cleanBackgroundProcessesReport')
 ck('B4-06 SystemTools delegates force=false',re.search(r'TaskManager\.cleanPackagesReport\(\s*context,new java.util.ArrayList<>\(targets\),false\)',bridge))
 s=src['core/SafetyPolicy.java']
 ck('B4-07 runtime UID/shared-peer fail-closed guard',all(x in s for x in ['getApplicationInfo(pkg','getPackagesForUid(ai.uid)','ai.uid == Process.myUid()','appId < 10000','peers == null || peers.length == 0','catch (Exception e)']))
 # 12-25: 清理后台已从 ToolsActivity 移除（并入应用管理→后台管理去重），B4 清理车道只校 TaskMgrActivity
 for f in ['ui/TaskMgrActivity.java']:
  s=src[f]
  ck(f+' singleton cleanup lane',all(x in s for x in ['mRuns=TaskRunManager.get(this)','mRuns.submit("cleanup"','mRuns.snapshot("cleanup")']))
  paired=any('cleanupHandler.post(cleanupPoll)' in method(s,start) and 'cleanupHandler.removeCallbacks(cleanupPoll)' in method(s,stop) for start,stop in [('onStart','onStop'),('onResume','onPause')])
  ck(f+' lifecycle-paired polling and restored seen runId',paired and all(x in s for x in ['savedInstanceState.getString("shown_cleanup", "")','out.putString("shown_cleanup",mShownCleanup)','!job.active','!job.runId.equals(mShownCleanup)']))
 s=src['boottask/TaskRunManager.java']
 ck('B4-12 single application owner',all(x in s for x in ['static TaskRunManager instance','private Job owner','owner!=null','owner=job','if (owner==job) owner=null']))
 ck('B4-13 process reconstruction quarantines, never auto-reruns',all(x in s for x in ['if (inFlight(state))','state="UNKNOWN"','quarantined=true','不自动重跑']))
 return rows

def main():
 p=argparse.ArgumentParser(description=__doc__)
 p.add_argument('--source-root',type=Path,required=True)
 p.add_argument('--output-dir',type=Path,help='Must not exist; default is a unique results directory beside this script')
 p.add_argument('--static-only',action='store_true',help='No javac/java; never reports A4 runtime PASS')
 p.add_argument('--wait-seconds',type=int,default=60)
 p.add_argument('--compile-timeout',type=int,default=600)
 p.add_argument('--suite-timeout',type=int,default=600)
 a=p.parse_args();root=a.source_root.resolve();java=root/'app/src/main/java/com/aion/assistant'
 out=(a.output_dir or HERE/('results_'+str(time.time_ns()))).resolve();out.mkdir(parents=True,exist_ok=False)
 result={'status':'RUNNING','source_root':str(root),'output_dir':str(out),'static_only':a.static_only,'a4_runtime':'NOT_RUN','b4_static':'NOT_RUN','started_epoch':time.time()}
 commands=[];checks=[];before={};after={};logs=[]
 def save(): (out/'summary.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
 def run(label,cmd,timeout):
  commands.append({'label':label,'argv':cmd});(out/'commands.json').write_text(json.dumps(commands,indent=2)+'\n')
  with (out/(label+'.log')).open('w') as f:
   try:
    r=subprocess.run(cmd,stdout=f,stderr=subprocess.STDOUT,text=True,timeout=timeout)
    return r.returncode
   except subprocess.TimeoutExpired:
    f.write('\nHARNESS_TIMEOUT '+label+'\n');return 124
 save()
 try:
  for f in DEPENDENCIES:
   if not (HERE/f).is_file():raise RuntimeError('Missing required sibling: '+f)
  result['test_sha256']={f:sha(HERE/f) for f in DEPENDENCIES}
  before={f:sha(java/f) for f in PATHS};result['sha256_before']=before
  src={f:(java/f).read_text() for f in PATHS}
  checks=static_checks(src);result['b4_static']='PASS' if all(c['pass'] for c in checks) else 'FAIL'
  result['b4_checks']=checks
  (out/'B4_static.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2)+'\n')
  if not a.static_only:
   if not shutil.which('javac') or not shutil.which('java'):raise RuntimeError('Need JDK17 javac and java on PATH')
   if run('stubs',[sys.executable,str(HERE/'make_stubs.py'),'--output',str(out/'stubs')],60)!=0:raise RuntimeError('API stub generation failed')
   (out/'classes').mkdir()
   cmd=['javac','-J-XX:TieredStopAtLevel=1','-J-Xmx384m','-encoding','UTF-8','-sourcepath','','-d',str(out/'classes')]+[str(x) for x in sorted((out/'stubs').rglob('*.java'))]+[str(HERE/'A4Suite.java'),str(HERE/'A4RaceSuite.java')]+[str(java/f) for f in PATHS[:3]]
   rc=run('compile',cmd,a.compile_timeout);result['compile_exit']=rc;save()
   if rc:raise RuntimeError('Compilation failed/timed out; see compile.log')
   suites={}
   for suite in ['A4Suite','A4RaceSuite']:
    rc=run(suite,['java','-XX:TieredStopAtLevel=1','-Da4.wait.seconds='+str(a.wait_seconds),'-cp',str(out/'classes'),'com.aion.assistant.apps.'+suite],a.suite_timeout)
    suites[suite]=rc;logs.append((suite,(out/(suite+'.log')).read_text()));result['suite_exits']=suites;save()
   result['a4_runtime']='PASS' if all(rc==0 for rc in suites.values()) else 'FAIL_OR_HARNESS_ERROR'
  result['status']='STATIC_ONLY' if a.static_only else 'PASS' if result['a4_runtime']=='PASS' and result['b4_static']=='PASS' else 'FAIL'
 except Exception as e:
  result['status']='HARNESS_ERROR';result['error']=str(e)
 finally:
  try:
   after={f:sha(java/f) for f in PATHS};result['sha256_after']=after
   result['changed_during_run']=[f for f in before if before[f]!=after[f]]
   if result['changed_during_run']:result['status']='SOURCE_CHANGED'
  except Exception as e:result['hash_error']=str(e)
  result['finished_epoch']=time.time();save()
  report=['# A4/B4 portable current-source CI', '', 'Status: '+result['status'],'A4 runtime: '+result['a4_runtime'],'B4 static: '+result['b4_static'],'Source root: '+str(root),'']
  if 'error' in result:report+=['Error: '+result['error'],'']
  report+=['## Scope','- Required four files: make_stubs.py / A4Suite.java / A4RaceSuite.java / run_ci.py.','- Compiles the full current AppManager, InstalledApp, SafetyPolicy directly from --source-root, unchanged. No production snapshot is compiled.','- Only API boundaries and shell ProcessBuilder are doubles; no real pm/am, device, SSH, network or /system writes.','- UID 10234, non-protected test name, safe peers; race harness asserts exact injected PM/installer identity and main-loop ownership before starting.','- B4 is STATIC ONLY: paired lifecycle polls accept Tools onResume/onPause and TaskMgr onStart/onStop.','- SystemTools settings are outside scope. Full-file hashes detect edits but do not expand review coverage.','- First-round 32/32 applied to old source only. Old installer-not-entered was TEST WIRING ERROR: anonymous subclasses resolved inherited pm/installer fields, not intended injected locals; this is now guarded.','- Four races: timeout, final-success, user-cancel, pending-confirmation-start-failure, each completed before installer throws; require exactly one callback, zero shell starts, receiver removal, no timer or late-receipt callback.','- A4 runtime NOT_RUN or HARNESS_ERROR is never reported as PASS. Each run writes a new results directory, so old results cannot masquerade as current results.','','## B4 assertions']
  report += [('PASS ' if c['pass'] else 'FAIL ')+c['name'] for c in checks]
  report += ['', '## Source SHA-256 before run']+[f'- {f}: {v}' for f,v in before.items()]
  report += ['', 'Changed during run: '+str(result.get('changed_during_run','unknown'))]
  for name,text in logs:report+=['','## '+name,'```',text.strip(),'```']
  (out/'REPORT.md').write_text('\n'.join(report)+'\n')
 print(json.dumps({'status':result['status'],'a4_runtime':result['a4_runtime'],'b4_static':result['b4_static'],'output_dir':str(out)},ensure_ascii=False),flush=True)
 return 0 if result['status'] in ('PASS','STATIC_ONLY') and result['b4_static']=='PASS' else 1
if __name__=='__main__':sys.exit(main())
