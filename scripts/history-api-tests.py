#!/usr/bin/env python3
"""History browsing and continuation use the persisted session, never a replay."""
from pathlib import Path
from importlib.machinery import SourceFileLoader
from urllib.parse import quote
import time, unittest, uuid

s = SourceFileLoader('iris_smoke', str(Path(__file__).with_name('api-smoke.py'))).load_module()

class HistoryAPI(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def test_search_pagination_titles_and_query_validation(self):
        marker = '历史续聊-' + uuid.uuid4().hex
        ids = []
        for number in range(2):
            out = self.c.admin('/sessions', {'agent': 'mock-agent'})
            sid = out['session_id']; ids.append(sid)
            self.c.admin('/sessions/' + sid + '/messages', {'messages': [{'content': marker + '-' + str(number)}]})
        first = self.c.admin('/sessions?limit=1&q=' + quote(marker))
        second = self.c.admin('/sessions?limit=1&cursor=' + str(first['next_cursor']) + '&q=' + quote(marker))
        self.assertTrue(first['has_more']); self.assertFalse(second['has_more'])
        self.assertEqual({first['items'][0]['id'], second['items'][0]['id']}, set(ids))
        self.assertTrue(first['items'][0]['title'].startswith(marker))
        self.assertNotIn('first_message', first['items'][0])
        named = self.c.admin('/sessions?q=' + quote('Mock 体验'))
        self.assertTrue(set(ids) <= {x['id'] for x in named['items']})
        for sid in ids:
            self.assertEqual(self.c.admin('/sessions/' + sid + '/runs')['items'], [])
        self.c.admin('/sessions?limit=101', expected=400)
        self.c.admin('/sessions?cursor=-1', expected=400)
        self.c.admin('/sessions?q=' + 'a' * 201, expected=400)
        s.Client().call('/admin/v1/sessions', auth=False, expected=401)

    def test_console_continues_original_application_session(self):
        app = self.c.admin('/apps', {'app_key': 'it-history-' + uuid.uuid4().hex[:10], 'name': 'History continuation', 'default_agent': 'mock-agent', 'allowed_agents': ['mock-agent'], 'scopes': ['runs:write', 'runs:read']})
        key = self.c.admin('/apps/' + app['id'] + '/api-keys', {})['api_key']
        original = self.c.call('/api/v1/runs', {'agent': 'mock-agent', 'messages': [{'sender_id': 'member-a', 'content': 'Original app history'}]}, key=key, expected=[200, 202])[1]
        for _ in range(150):
            detail = self.c.admin('/runs/' + original['run_id'])
            if detail['status'] not in ('queued', 'running'): break
            time.sleep(.1)
        self.assertEqual(detail['status'], 'completed')
        resumed = self.c.admin('/playground/runs', {'session_id': original['session_id'], 'messages': [{'sender_id': 'member-b', 'content': 'Continue original session'}]}, expected=[200, 202])
        self.assertEqual(resumed['session_id'], original['session_id'])
        for _ in range(150):
            detail = self.c.admin('/runs/' + resumed['run_id'])
            if detail['status'] not in ('queued', 'running'): break
            time.sleep(.1)
        self.assertEqual(detail['status'], 'completed')
        self.assertEqual(detail['app_id'], app['id'])
        self.assertEqual(detail['run_seq'], 2)
        self.c.call('/api/v1/runs/' + resumed['run_id'], expected=404)

if __name__ == '__main__':
    unittest.main(verbosity=2)
