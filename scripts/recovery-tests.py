#!/usr/bin/env python3
"""Disrupt ONLY Iris development containers to verify durable state and recovery."""
from pathlib import Path
from importlib.machinery import SourceFileLoader
import json,subprocess,time,uuid
root=Path(__file__).resolve().parent.parent
s=SourceFileLoader('iris_smoke',str(root/'scripts/api-smoke.py')).load_module()
c=s.Client();c.login();report=[]
def docker(*args):return subprocess.run([str(root/'scripts/docker.sh'),*args],check=True,capture_output=True,text=True).stdout
def ready():
    end=time.monotonic()+50
    while time.monotonic()<end:
        try:
            if c.call('/actuator/health',auth=False)[0]==200:return
        except Exception:pass
        time.sleep(.5)
    raise AssertionError('Iris did not recover')
def record(name,condition,details):
    report.append({'name':name,'passed':bool(condition),'evidence':details});(root/'.run/recovery-tests.json').write_text(json.dumps(report,ensure_ascii=False,indent=2))
    print(name,'PASS' if condition else 'FAIL',flush=True)
    if not condition:raise AssertionError(name)

# Saved facts, messages, participant separation, and supplemental context survive process restart.
a=c.scripted([s.response(updates=[{'subject':'alice','key':'model','value':'X200'}])])
first=c.wait(c.run({'agent':a,'messages':[{'sender_id':'alice','content':'Alice model X200'},{'sender_id':'bob','content':'Bob model Y100'}],'context':{'customer_id':'recovery-customer'}}))
docker('restart','iris-server');ready();c.login()
second=c.wait(c.run({'session_id':first['session_id'],'messages':[{'sender_id':'bob','content':'continue without context'}]}))
detail=c.admin('/runs/'+second['run_id']);request=c.admin('/runs/'+second['run_id']+'/rounds')['items'][0]['request_snapshot']
record('restart_preserves_memory_and_participants',detail['working_state']['facts']['alice']['model']['value']=='X200' and all(x in json.dumps(request) for x in ['recovery-customer','Alice model X200','Bob model Y100']),{'run_id':second['run_id'],'session_id':second['session_id']})

# Redis hot snapshot loss must reconstruct from MySQL, even across Redis process restart.
docker('exec','iris-dev-redis','redis-cli','-a','iris_dev_redis','--no-auth-warning','FLUSHDB');docker('restart','iris-dev-redis');ready();c.login()
third=c.wait(c.run({'session_id':first['session_id'],'messages':[{'sender_id':'alice','content':'continue after Redis cache loss'}],'context':{}}))
detail=c.admin('/runs/'+third['run_id']);record('redis_loss_rebuilds_from_mysql',third['status']=='completed' and detail['working_state']['facts']['alice']['model']['value']=='X200',{'run_id':third['run_id']})

# Requested external action and blocked queued input survive; a repeated claim must return the same token.
args={'product_model':'X200','symptom':'fault','contact_phone':'13800000000','service_address':'test'}
a=c.scripted([s.tool('ticket_create',args),s.response('resumed after recovery')],tools=['ticket.create'])
r=c.wait(c.run({'agent':a,'messages':[{'content':'repair'}],'context':{'case_id':'recover-'+uuid.uuid4().hex},'execution_context':{'subject_id':'recovery-user','scope_ref':'recovery-scope'}}));aid=r['actions'][0]['action_id'];idem=str(uuid.uuid4())
claim=c.call(f'/api/v1/runs/{r["run_id"]}/actions/{aid}/claim',{},idem=idem,expected=200)[1]
docker('restart','iris-server');ready();c.login()
claim2=c.call(f'/api/v1/runs/{r["run_id"]}/actions/{aid}/claim',{},idem=idem,expected=200)[1]
c.call(f'/api/v1/runs/{r["run_id"]}/tool-results',{'results':[{'action_id':aid,'execution_token':claim2['execution_token'],'status':'succeeded','output':{'ticket_id':'TEST-RECOVER'}}]},expected=202)
final=c.wait(c.call('/api/v1/runs/'+r['run_id'],expected=200)[1]);detail=c.admin('/runs/'+r['run_id'])
record('external_action_claim_survives_restart',final['status']=='completed' and claim['execution_token']==claim2['execution_token'] and claim['execution_context']==claim2['execution_context'] and claim2['execution_context']['attributes']['scope_ref']=='recovery-scope' and 'recovery-scope' not in json.dumps(c.admin('/runs/'+r['run_id']+'/rounds')['items']) and detail['model_calls']==2 and len(detail['actions'])==1,{'run_id':r['run_id'],'action_id':aid})

# Kill mid model attempt: reserve before send remains counted, unknown attempt is not free.
a=c.scripted([s.response('recovered worker')],delay=6000,budget={'max_model_calls':2,'max_tool_calls':10})
r=c.run({'agent':a,'messages':[{'content':'kill worker during provider request'}]})
end=time.monotonic()+10
while time.monotonic()<end:
    if c.admin('/runs/'+r['run_id'])['model_calls']==1:break
    time.sleep(.1)
docker('kill','iris-server');docker('start','iris-server');ready();c.login()
final=c.wait(c.call('/api/v1/runs/'+r['run_id'],expected=200)[1],90);detail=c.admin('/runs/'+r['run_id']);rounds=c.admin('/runs/'+r['run_id']+'/rounds')['items']
record('worker_loss_preserves_attempt_budget',final['status']=='completed' and detail['model_calls']==2 and any(x['status']=='unknown' for x in rounds),{'run_id':r['run_id'],'attempt_statuses':[x['status'] for x in rounds]})
print(f'{len(report)} recovery checks passed.',flush=True)
