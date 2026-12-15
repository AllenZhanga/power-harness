#!/usr/bin/env python3
"""Archive configuration and apps created by this repository's automation, preserving evidence."""
from importlib.machinery import SourceFileLoader
from pathlib import Path
s=SourceFileLoader('iris_smoke',str(Path(__file__).with_name('api-smoke.py'))).load_module()
c=s.Client();c.login();count=0
for item in c.admin('/configs')['items']:
    key=item['config_key']
    if item['status']=='active' and key.startswith(('it-','ui-','zip-api-','bad-','live-agent-','live-empty-','live-json-','live-guard-')):
        c.admin('/configs/'+item['id'],{'expected_version':item['version'],'status':'inactive'},method='PATCH');count+=1
print(f'Archived {count} automated test configs. Historical runs and versions retained.')

apps=0
for item in c.admin('/apps')['items']:
    if item['status']=='active' and item['app_key'].startswith(('it-','ui-app-','idem-')):
        body={k:item[k] for k in ['name','default_agent','allowed_agents','scopes','quota']}
        body.update(expected_version=item['version'],status='inactive')
        c.admin('/apps/'+item['id'],body,method='PATCH');apps+=1
print(f'Disabled {apps} automated test apps; their keys no longer authorize requests.')
