#!/usr/bin/env python3
"""Current-source C8 full loader API-stub and selected extracted-method regressions.
Not Android graphics, codec, system-UID or vehicle acceptance.
"""
from pathlib import Path
import argparse,subprocess,shutil,tempfile,sys,json
p=argparse.ArgumentParser();p.add_argument('--source-root',type=Path,required=True);p.add_argument('--output-dir',type=Path,required=True);a=p.parse_args()
a.output_dir.mkdir(parents=True,exist_ok=True)
out=Path(tempfile.mkdtemp(prefix='c8-current-',dir=a.output_dir))
here=Path(__file__).resolve().parent
for n in ['run.py','LoaderSuite.java','ExtractedSuite.template']:shutil.copy2(here/n,out/n)
r=subprocess.run([sys.executable,str(out/'run.py'),str(a.source_root.resolve())],capture_output=True,text=True,timeout=180)
(out/'run.log').write_text(r.stdout+r.stderr)
print(r.stdout,flush=True)
if r.returncode:print(r.stderr,file=sys.stderr)
(out/'summary.json').write_text(json.dumps({'exit':r.returncode,'layer':'host full loader API doubles + selected methods; NOT Android/system/car','output':str(out)},indent=2))
raise SystemExit(r.returncode)
