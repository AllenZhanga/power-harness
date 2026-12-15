#!/usr/bin/env python3
"""Compare all real dialogue facts with MySQL-backed views after recovery checks."""
from pathlib import Path
from importlib.machinery import SourceFileLoader
import json

root=Path(__file__).resolve().parent.parent
report=root/'.run/live-dialogue-tests.json';recovery=root/'.run/recovery-tests.json'
items=json.loads(report.read_text());recovered=json.loads(recovery.read_text())
if len(items)!=8 or not all(x['passed'] for x in items):raise SystemExit('Complete the 8 real dialogue cases first.')
if len(recovered)!=4 or not all(x['passed'] for x in recovered):raise SystemExit('Complete Docker recovery checks first.')
s=SourceFileLoader('iris_smoke',str(root/'scripts/api-smoke.py')).load_module()
c=s.Client();c.login();evidence=[]
for item in items:
 path=Path(item['transcript_dir'])/(item['name']+'.json')
 if path.stat().st_mtime>recovery.stat().st_mtime:raise SystemExit('Recovery checks predate dialogue: '+item['name'])
 trace=json.loads(path.read_text());actual=c.admin('/runs/'+item['run_ids'][-1])['working_state']['facts']
 if actual!=trace['turns'][-1]['facts']:raise AssertionError('Durable facts differ: '+item['name'])
 item['memory_survived_restart']=True
 evidence.append({'name':item['name'],'run_id':item['run_ids'][-1],'facts_match':True})
(root/'.run/live-dialogue-after-restart.json').write_text(json.dumps(evidence,ensure_ascii=False,indent=2))
report.write_text(json.dumps(items,ensure_ascii=False,indent=2))
print('All 8 real dialogue memories match after app restarts and Redis loss.')
