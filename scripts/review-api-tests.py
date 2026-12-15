#!/usr/bin/env python3
"""Regression checks for code review findings, against the real Docker deployment."""
from importlib.machinery import SourceFileLoader
from pathlib import Path
import hashlib,http.client,json,subprocess,time,unittest,uuid
s=SourceFileLoader('iris_smoke',str(Path(__file__).with_name('api-smoke.py'))).load_module()
class ReviewAPI(unittest.TestCase):
    @classmethod
    def setUpClass(cls):cls.c=s.Client();cls.c.login()
    def test_01_caller_result_must_match_pinned_output_schema(self):
        tool,_,_=self.c.config('tool',{'name':'review_write','description':'Review caller action','execution_mode':'caller','effect':'write','input_schema':{'type':'object'},'output_schema':{'type':'object','required':['ticket_id'],'properties':{'ticket_id':{'type':'string'}}}})
        agent=self.c.scripted([s.tool('review_write',{}),s.response('verified')],tools=[tool]);r=self.c.wait(self.c.run({'agent':agent,'messages':[{'content':'write'}]}));aid=r['actions'][0]['action_id']
        claim=self.c.call(f'/api/v1/runs/{r["run_id"]}/actions/{aid}/claim',{},expected=200)[1]
        body={'results':[{'action_id':aid,'execution_token':claim['execution_token'],'status':'succeeded','output':{'ticket_id':42}}]}
        try:
            self.c.call(f'/api/v1/runs/{r["run_id"]}/tool-results',body,expected=422)
            detail=self.c.admin('/runs/'+r['run_id']);self.assertEqual(detail['actions'][0]['status'],'executing')
            body['results'][0]['output']={'ticket_id':'TEST-REVIEW'}
            self.c.call(f'/api/v1/runs/{r["run_id"]}/tool-results',body,expected=202)
            self.assertEqual(self.c.wait(self.c.call('/api/v1/runs/'+r['run_id'],expected=200)[1])['status'],'completed')
        finally:
            action=self.c.admin('/runs/'+r['run_id'])['actions'][0]
            if action['status'] in ('executing','unknown'):self.c.admin('/actions/'+aid+'/reconcile',{'expected_action_version':action['version'],'status':'failed','evidence':{'source':'test cleanup'}})
    def test_02_write_output_validation_failure_requires_reconciliation(self):
        tool,_,_=self.c.config('tool',{'name':'review_java_write','description':'A successful Java write with unusable response','execution_mode':'java','handler':'demo.ticket','effect':'write','input_schema':{'type':'object'},'output_schema':{'type':'object','required':['missing_field']}})
        agent=self.c.scripted([s.tool('review_java_write',{}),s.response('done')],tools=[tool]);r=self.c.wait(self.c.run({'agent':agent,'messages':[{'content':'write'}]}));detail=self.c.admin('/runs/'+r['run_id']);action=detail['actions'][0]
        try:
            self.assertEqual(r['status'],'needs_action');self.assertEqual(action['status'],'unknown');self.assertEqual(detail['model_calls'],1)
            self.c.admin('/actions/'+action['id']+'/reconcile',{'expected_action_version':action['version'],'status':'succeeded','output':{'ticket_id':'TEST-WRONG'},'evidence':{'source':'review test'}},expected=422)
        finally:
            if action['status'] in ('unknown','executing'):self.c.admin('/actions/'+action['id']+'/reconcile',{'expected_action_version':action['version'],'status':'failed','evidence':{'source':'test cleanup'}})
    def test_03_late_model_response_cannot_complete_over_time_budget(self):
        agent=self.c.scripted([s.response('too late')],delay=1500,budget={'max_model_calls':2,'max_tool_calls':10,'max_active_duration_ms':1000})
        r=self.c.wait(self.c.run({'agent':agent,'messages':[{'content':'time budget'}]}));self.assertEqual(r['status'],'limit_reached');self.assertEqual(r['error']['code'],'TIME_LIMIT');self.assertNotIn('reply',r)
        detail=self.c.admin('/runs/'+r['run_id']);self.assertEqual(detail['model_calls'],1)
    def test_04_upload_finishing_after_complete_cannot_replace_ready_content(self):
        size=65536;u=self.c.call('/api/v1/media/uploads',{'filename':'race.txt','mime_type':'text/plain','size_bytes':size},expected=200)[1]
        conn=http.client.HTTPConnection('127.0.0.1',8080,timeout=10)
        conn.putrequest('PUT','/api/v1/media/uploads/'+u['upload_id']+'/content');conn.putheader('Authorization','Bearer '+self.c.key);conn.putheader('Content-Type','application/octet-stream');conn.putheader('Content-Length',str(size));conn.endheaders();conn.send(b'A'*(size//2))
        # The partial request has a staging file only after the server starts receiving it.
        docker=Path(__file__).with_name('docker.sh');end=time.monotonic()+5
        while time.monotonic()<end:
            listing=subprocess.check_output([str(docker),'exec','iris-server','ls','/app/media'],text=True)
            if u['resource_ref']+'.tmp_' in listing:break
            time.sleep(.05)
        else:self.fail('Upload did not reach the staging boundary')
        self.c.call('/api/v1/media/uploads/'+u['upload_id']+'/content',method='PUT',raw=b'B'*size,expected=200)
        self.c.call('/api/v1/media/uploads/'+u['upload_id']+'/complete',{},expected=200)
        try:
            conn.send(b'A'*(size//2));response=conn.getresponse();response.read();self.assertEqual(response.status,409)
            actual=subprocess.check_output([str(docker),'exec','iris-server','sha256sum','/app/media/'+u['resource_ref']],text=True).split()[0]
            self.assertEqual(actual,hashlib.sha256(b'B'*size).hexdigest())
        finally:conn.close()
    def test_05_persisted_tool_request_is_resumed_before_next_model_call(self):
        tool,_,_=self.c.config('tool',{'name':'review_resume_echo','description':'Recovery fixture','execution_mode':'java','handler':'echo','effect':'read','input_schema':{'type':'object'}})
        response=s.tool('review_resume_echo',{'message':'execute exactly once'},id='review-persisted-call')
        agent=self.c.scripted([response,s.response('recovered from persisted response')],delay=3500,tools=[tool])
        r=self.c.run({'agent':agent,'messages':[{'content':'recover saved tool response'}]});end=time.monotonic()+10
        while time.monotonic()<end:
            detail=self.c.admin('/runs/'+r['run_id'])
            if detail['model_calls']==1:break
            time.sleep(.05)
        else:self.fail('Provider attempt did not start')
        cp=detail['checkpoint'];cp['transcript'].append(response)
        def sqljson(value):return 'CONVERT(0x'+json.dumps(value,ensure_ascii=False).encode().hex()+' USING utf8mb4)'
        statement=f"START TRANSACTION; SELECT id FROM iris_session WHERE id='{r['session_id']}' FOR UPDATE; UPDATE iris_model_call SET status='succeeded',response_snapshot_json={sqljson(response)},usage_json='{{}}' WHERE run_id='{r['run_id']}' AND status='started'; UPDATE iris_run SET checkpoint_json={sqljson(cp)},status='queued',worker_id=NULL,lease_until=NULL,fencing_token=fencing_token+1 WHERE id='{r['run_id']}'; COMMIT;"
        subprocess.run([str(Path(__file__).with_name('docker.sh')),'exec','-i','iris-dev-mysql','sh','-c','MYSQL_PWD=iris_dev mysql -uiris iris'],input=statement,text=True,stdout=subprocess.DEVNULL,check=True)
        final=self.c.wait(self.c.call('/api/v1/runs/'+r['run_id'],expected=200)[1],20);detail=self.c.admin('/runs/'+r['run_id'])
        self.assertEqual(final['status'],'completed');self.assertEqual(detail['model_calls'],2);self.assertEqual(detail['tool_calls'],1)
        self.assertEqual(len(detail['actions']),1);self.assertEqual(detail['actions'][0]['status'],'succeeded');self.assertEqual(detail['actions'][0]['result'],{'message':'execute exactly once'})

if __name__=='__main__':unittest.main(verbosity=2)
