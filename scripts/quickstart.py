#!/usr/bin/env python3
"""A two-turn authenticated conversation without resending context or printing the API key."""
from pathlib import Path
from urllib.request import Request,urlopen
import json,time,uuid
root=Path(__file__).resolve().parent.parent
key=(root/'.secrets/iris-api-key').read_text().strip()
def call(path,body=None):
    req=Request('http://localhost:8080/api/v1'+path,data=json.dumps(body).encode() if body else None,headers={'Authorization':'Bearer '+key,'Content-Type':'application/json','Idempotency-Key':str(uuid.uuid4())})
    with urlopen(req,timeout=45) as response:return json.load(response)
def wait(run):
    while run['status'] in ('queued','running'):time.sleep(.2);run=call('/runs/'+run['run_id'])
    print(json.dumps(run,ensure_ascii=False,indent=2));return run
first=wait(call('/runs',{'agent':'mock-agent','messages':[{'sender_id':'alice','content':'我的型号是 X200'}],'context':{'customer_id':'demo'}}))
wait(call('/runs',{'session_id':first['session_id'],'messages':[{'sender_id':'alice','content':'重启还是不行'}]}))
