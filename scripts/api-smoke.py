"""Real MySQL/Redis/Docker API integration checks. Never prints credentials."""

from pathlib import Path
from urllib.request import Request, urlopen, build_opener, HTTPCookieProcessor
from urllib.error import HTTPError
from http.cookiejar import CookieJar
import concurrent.futures
import json, os, time, unittest, uuid

ROOT = Path(__file__).resolve().parent.parent
BASE = os.environ.get("IRIS_TEST_URL", "http://127.0.0.1:8080")


def _valid_json(value):
    try:
        json.loads(value)
        return True
    except ValueError:
        return False


class Client:

    def __init__(self):
        self.key = (ROOT / ".secrets/iris-api-key").read_text().strip()
        self.csrf = ""
        self.cookies = CookieJar()
        self.opener = build_opener(HTTPCookieProcessor(self.cookies))

    def call(
        self,
        path,
        body=None,
        method=None,
        key=None,
        idem=None,
        auth=True,
        admin=False,
        expected=None,
        raw=None,
    ):
        method = method or ("POST" if body is not None else "GET")
        headers = {"Content-Type": "application/json"}
        if auth and (not admin):
            headers["Authorization"] = "Bearer " + (key or self.key)
        if admin:
            headers["X-CSRF-Token"] = self.csrf
        if method not in ("GET", "HEAD"):
            headers["Idempotency-Key"] = idem or str(uuid.uuid4())
        if path.endswith("/runs") and method == "POST":
            headers["Prefer"] = "respond-async"
        data = (
            raw
            if raw is not None
            else json.dumps(body).encode() if body is not None else None
        )
        req = Request(BASE + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=50) as r:
                status = r.status
                data = r.read()
        except HTTPError as e:
            status = e.code
            data = e.read()
        try:
            result = json.loads(data)
        except Exception:
            result = {"raw_bytes": len(data)}
        if expected is not None and status not in (
            [expected] if isinstance(expected, int) else expected
        ):
            raise AssertionError(f"{method} {path}: HTTP {status}: {result}")
        return (status, result)

    def login(self):
        _, r = self.call(
            "/admin/v1/auth/login",
            {
                "username": "admin",
                "password": (ROOT / ".secrets/admin-password").read_text().strip(),
            },
            auth=False,
            admin=True,
            expected=200,
        )
        self.csrf = r["csrf_token"]

    def admin(self, path, body=None, method=None, expected=200):
        return self.call(
            "/admin/v1" + path, body, method, admin=True, expected=expected
        )[1]

    def run(self, body, idem=None):
        return self.call("/api/v1/runs", body, idem=idem, expected=[200, 202])[1]

    def wait(self, r, timeout=20):
        end = time.monotonic() + timeout
        while r["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.1)
            _, r = self.call("/api/v1/runs/" + r["run_id"], expected=200)
        if r["status"] in ("queued", "running"):
            raise AssertionError("Run did not stop within timeout")
        return r

    def config(self, kind, document, key=None):
        key = key or "it-" + uuid.uuid4().hex[:12]
        c = self.admin(
            "/configs", {"kind": kind, "config_key": key, "name": "Integration " + key}
        )
        v = self.admin(
            "/configs/" + c["id"] + "/versions",
            {"version_key": "1.0.0", "document": document},
        )
        val = self.admin(
            f"/configs/{c['id']}/versions/{v['id']}/validate", {}, expected=200
        )
        if not val["valid"]:
            raise AssertionError(val)
        self.admin(
            f"/configs/{c['id']}/versions/{v['id']}/publish",
            {"expected_version": v["version"], "validated_digest": val["digest"]},
        )
        return (key, c, v)

    def scripted(self, script, delay=0, tools=None, skills=None, budget=None):
        script = [
            item
            for entry in script
            for item in (entry if isinstance(entry, list) else [entry])
        ]
        model, _, _ = self.config(
            "model",
            {
                "provider": "mock",
                "model_id": "test",
                "script": script,
                "delay_ms": delay,
            },
        )
        json_output = any(
            "result" in json.loads(call.get("function", {}).get("arguments", "{}"))
            for entry in script
            for call in entry.get("tool_calls", [])
            if call.get("function", {}).get("name") == "respond"
            and call.get("function", {}).get("arguments", "{}").lstrip().startswith("{")
            and _valid_json(call["function"]["arguments"])
        )
        agent, _, _ = self.config(
            "agent",
            {
                "instructions": "用于可控状态机测试。"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{memory}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "output_format": "json" if json_output else "text",
                "tools": tools or [],
                "skills": skills or [],
                "budget": budget or {"max_model_calls": 6, "max_tool_calls": 10},
                "builtin_tools": [
                    "write_memory",
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
            },
        )
        return agent


def response(reply="测试完成", status="completed", updates=None):
    args = {"status": status, "reply": reply}
    final = tool("respond", args)
    return (
        [tool("write_memory", {"updates": updates}), final]
        if updates is not None
        else final
    )


def tool(name, args, id=None):
    return {
        "role": "assistant",
        "tool_calls": [
            {
                "id": id or "call_" + uuid.uuid4().hex[:12],
                "type": "function",
                "function": {
                    "name": name,
                    "arguments": json.dumps(args, ensure_ascii=False),
                },
            }
        ],
    }


class IrisAPI(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = Client()
        cls.c.login()

    def test_01_health_and_openapi(self):
        self.assertEqual(
            self.c.call("/actuator/health", auth=False, expected=200)[1]["status"], "UP"
        )
        spec = self.c.call("/openapi.json", auth=False, expected=200)[1]
        self.assertEqual(spec["openapi"], "3.1.0")
        self.assertIn("/api/v1/runs", spec["paths"])

    def test_02_auth_and_csrf(self):
        self.c.call("/api/v1/runs/missing", auth=False, expected=401)
        self.c.call("/api/v1/runs/missing", key="iris_bad_secret", expected=401)
        Client().call("/admin/v1/configs", auth=False, expected=401)
        old = self.c.csrf
        self.c.csrf = "invalid"
        self.c.call("/admin/v1/configs", {}, admin=True, expected=403)
        self.c.csrf = old

    def test_03_first_request_idempotency_and_conflict(self):
        body = {"agent": "mock-agent", "messages": [{"content": "first"}]}
        idem = str(uuid.uuid4())
        with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: self.c.run(body, idem), range(4)))
        self.assertEqual(len({r["run_id"] for r in results}), 1)
        self.assertEqual(len({r["session_id"] for r in results}), 1)
        self.c.call(
            "/api/v1/runs",
            {**body, "context": {"changed": True}},
            idem=idem,
            expected=409,
        )

    def test_04_context_retained_without_resending(self):
        a = self.c.scripted(
            [
                response(
                    updates=[
                        {"subject": "alice", "key": "product_model", "value": "X200"}
                    ]
                )
            ]
        )
        first = self.c.wait(
            self.c.run(
                {
                    "agent": a,
                    "messages": [{"sender_id": "alice", "content": "型号X200"}],
                    "context": {"customer_id": "customer_retained"},
                }
            )
        )
        second = self.c.wait(
            self.c.run(
                {
                    "session_id": first["session_id"],
                    "messages": [{"sender_id": "alice", "content": "还是不行"}],
                }
            )
        )
        detail = self.c.admin("/runs/" + second["run_id"])
        self.assertEqual(
            detail["working_state"]["facts"]["alice"]["product_model"]["value"], "X200"
        )
        rounds = self.c.admin("/runs/" + second["run_id"] + "/rounds")["items"]
        self.assertIn("customer_retained", json.dumps(rounds[0]["request_snapshot"]))
        self.c.call(
            "/api/v1/runs",
            {
                "agent": "mock-agent",
                "session_id": first["session_id"],
                "messages": [{"content": "x"}],
            },
            expected=409,
        )

    def test_05_queue_input_isolation(self):
        a = self.c.scripted([response("prior reply")], delay=1200)
        first = self.c.run({"agent": a, "messages": [{"content": "first_private"}]})
        second = self.c.run(
            {
                "session_id": first["session_id"],
                "messages": [{"content": "future_private"}],
                "context": {"future_secret": "not_in_first"},
            }
        )
        first = self.c.wait(first)
        second = self.c.wait(second)
        r1 = self.c.admin("/runs/" + first["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]
        r2 = self.c.admin("/runs/" + second["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]
        self.assertNotIn("future_private", json.dumps(r1))
        self.assertNotIn("not_in_first", json.dumps(r1))
        self.assertIn("prior reply", json.dumps(r2))
        self.assertIn("future_private", json.dumps(r2))

    def test_06_budget_counts_actual_attempts(self):
        t, _, _ = self.c.config(
            "tool",
            {
                "name": "echo",
                "description": "echo",
                "input_schema": {"type": "object"},
                "execution_mode": "caller",
                "effect": "read",
            },
        )
        a = self.c.scripted(
            [tool("echo", {})],
            tools=[t],
            budget={"max_model_calls": 2, "max_tool_calls": 10},
        )
        r = self.c.wait(self.c.run({"agent": a, "messages": [{"content": "loop"}]}))
        for _ in range(3):
            if r["status"] != "needs_action":
                break
            aid = r["actions"][0]["action_id"]
            claim = self.c.call(
                f"/api/v1/runs/{r['run_id']}/actions/{aid}/claim", {}, expected=200
            )[1]
            self.c.call(
                f"/api/v1/runs/{r['run_id']}/tool-results",
                {
                    "results": [
                        {
                            "action_id": aid,
                            "execution_token": claim["execution_token"],
                            "status": "succeeded",
                            "output": {},
                        }
                    ]
                },
                expected=202,
            )
            r = self.c.wait(self.c.call("/api/v1/runs/" + r["run_id"], expected=200)[1])
        self.assertEqual(r["status"], "limit_reached")
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["model_calls"], 2)

    def test_07_unregistered_tool_cannot_execute(self):
        a = self.c.scripted([tool("not_registered", {})])
        r = self.c.wait(self.c.run({"agent": a, "messages": [{"content": "bad tool"}]}))
        self.assertEqual(r["status"], "failed")
        self.assertEqual(r["error"]["code"], "TOOL_NOT_ALLOWED")

    def test_08_external_claim_callback_and_dedup(self):
        args = {
            "product_model": "X200",
            "symptom": "不开机",
            "contact_phone": "13800000000",
            "service_address": "测试地址",
        }
        a = self.c.scripted(
            [tool("ticket_create", args), response("测试工单已创建")],
            tools=["ticket.create"],
        )
        r = self.c.wait(self.c.run({"agent": a, "messages": [{"content": "报修"}]}))
        self.assertEqual(r["status"], "needs_action")
        aid = r["actions"][0]["action_id"]
        idem = str(uuid.uuid4())
        claim = self.c.call(
            f"/api/v1/runs/{r['run_id']}/actions/{aid}/claim",
            {},
            idem=idem,
            expected=200,
        )[1]
        claim2 = self.c.call(
            f"/api/v1/runs/{r['run_id']}/actions/{aid}/claim",
            {},
            idem=idem,
            expected=200,
        )[1]
        self.assertEqual(claim["execution_token"], claim2["execution_token"])
        self.c.call(f"/api/v1/runs/{r['run_id']}/actions/{aid}/claim", {}, expected=409)
        body = {
            "results": [
                {
                    "action_id": aid,
                    "execution_token": claim["execution_token"],
                    "status": "succeeded",
                    "output": {"ticket_id": "TEST-1"},
                }
            ]
        }
        self.c.call(f"/api/v1/runs/{r['run_id']}/tool-results", body, expected=202)
        r = self.c.wait(self.c.call("/api/v1/runs/" + r["run_id"], expected=200)[1])
        self.assertEqual(r["status"], "completed")
        self.c.call(f"/api/v1/runs/{r['run_id']}/tool-results", body, expected=202)
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["model_calls"], 2)

    def test_09_cancel_and_late_result(self):
        args = {
            "product_model": "X200",
            "symptom": "故障",
            "contact_phone": "13800000000",
            "service_address": "测试地址",
        }
        a = self.c.scripted(
            [tool("ticket_create", args), response("late")], tools=["ticket.create"]
        )
        r = self.c.wait(self.c.run({"agent": a, "messages": [{"content": "报修"}]}))
        aid = r["actions"][0]["action_id"]
        claim = self.c.call(
            f"/api/v1/runs/{r['run_id']}/actions/{aid}/claim", {}, expected=200
        )[1]
        self.c.call(f"/api/v1/runs/{r['run_id']}/cancel", {}, expected=200)
        self.c.call(
            f"/api/v1/runs/{r['run_id']}/tool-results",
            {
                "results": [
                    {
                        "action_id": aid,
                        "execution_token": claim["execution_token"],
                        "status": "succeeded",
                        "output": {"ticket_id": "TEST-LATE"},
                    }
                ]
            },
            expected=202,
        )
        out = self.c.call("/api/v1/runs/" + r["run_id"], expected=200)[1]
        self.assertEqual(out["status"], "cancelled")
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["model_calls"], 1)

    def test_10_config_immutable_and_new_version(self):
        key, c, v = self.c.config(
            "model", {"provider": "mock", "model_id": "immutable"}
        )
        self.c.admin(
            f"/configs/{c['id']}/versions/{v['id']}",
            {"expected_version": 2, "document": {"provider": "mock"}},
            method="PATCH",
            expected=409,
        )
        draft = self.c.admin(
            "/configs/" + c["id"] + "/versions",
            {"version_key": "2.0.0", "document": {"provider": "unsupported"}},
        )
        val = self.c.admin(f"/configs/{c['id']}/versions/{draft['id']}/validate", {})
        self.assertFalse(val["valid"])
        self.c.admin(
            f"/configs/{c['id']}/versions/{draft['id']}/publish",
            {"expected_version": 1, "validated_digest": draft["digest"]},
            expected=422,
        )

    def test_11_app_key_lifecycle_and_isolation(self):
        app = self.c.admin(
            "/apps",
            {
                "app_key": "it-" + uuid.uuid4().hex[:8],
                "name": "隔离测试",
                "default_agent": "mock-agent",
                "allowed_agents": ["mock-agent"],
                "scopes": ["runs:read", "runs:write"],
            },
        )
        k = self.c.admin("/apps/" + app["id"] + "/api-keys", {})
        r = self.c.call(
            "/api/v1/runs",
            {"agent": "mock-agent", "messages": [{"content": "isolated"}]},
            key=k["api_key"],
            expected=[200, 202],
        )[1]
        self.c.call("/api/v1/runs/" + r["run_id"], expected=404)
        self.c.call(
            "/api/v1/runs",
            {"agent": "after-sales", "messages": [{"content": "denied"}]},
            key=k["api_key"],
            expected=403,
        )
        new = self.c.admin("/api-keys/" + k["key_id"] + "/rotate", {})
        self.c.call("/api/v1/runs/" + r["run_id"], key=k["api_key"], expected=401)
        self.c.call("/api/v1/runs/" + r["run_id"], key=new["api_key"], expected=200)
        self.c.admin("/api-keys/" + new["key_id"] + "/revoke", {})
        self.c.call("/api/v1/runs/" + r["run_id"], key=new["api_key"], expected=401)

    def test_12_skill_resource_is_independent_of_method_loading(self):
        skill = self.c.config(
            "skill",
            {
                "name": "reference-skill",
                "description": "test reference",
                "instructions": "METHOD_CONTENT",
                "resources": {"references/demo.md": "RESOURCE_CONTENT"},
            },
        )[0]

        def read(name="reference-skill", path="references/demo.md"):
            return tool("read_skill_resource", {"name": name, "path": path})

        a = self.c.scripted(
            [
                read(),
                read("unbound"),
                read(path="../demo.md"),
                read(path="missing.md"),
                tool("activate_skill", {"name": "reference-skill"}),
                {"role": "assistant", "content": "done"},
            ],
            skills=[skill],
        )
        r = self.c.wait(self.c.run({"agent": a, "messages": [{"content": "read"}]}))
        self.assertEqual(r["status"], "completed", r)
        detail = self.c.admin("/runs/" + r["run_id"])
        self.assertEqual(detail["tool_calls"], 5)
        results = detail["checkpoint"]["tool_results"]
        self.assertEqual(results[0], {"content": "RESOURCE_CONTENT"})
        self.assertEqual(
            [x["error"]["code"] for x in results[1:4]],
            ["SKILL_NOT_ALLOWED", "INVALID_SKILL_PATH", "SKILL_RESOURCE_NOT_FOUND"],
        )
        self.assertEqual(
            results[4],
            {"instructions": "METHOD_CONTENT", "resources": ["references/demo.md"]},
        )

    def test_13_delivery_receipt_actual_content(self):
        r = self.c.wait(
            self.c.run({"agent": "mock-agent", "messages": [{"content": "receipt"}]})
        )
        self.c.call(
            "/api/v1/sessions/" + r["session_id"] + "/delivery-receipts",
            {
                "reply_id": r["reply_id"],
                "status": "edited",
                "content": "人工实际发送的回复",
            },
            expected=200,
        )
        msgs = self.c.admin("/sessions/" + r["session_id"] + "/messages")["items"]
        self.assertTrue(
            any(
                (
                    m.get("actor") == "assistant" and m["parts"] == "人工实际发送的回复"
                    for m in msgs
                )
            )
        )

    def test_14_test_case_execution_and_replay(self):
        case = self.c.admin(
            "/test-cases",
            {
                "name": "自动 Mock 回归",
                "fixture": {"agent": "mock-agent", "steps": [{"content": "case"}]},
                "expected": {"status": "completed", "reply_contains": "Mock"},
            },
        )
        execution = self.c.admin(
            "/test-executions", {"test_case_ref": case["id"], "mode": "mock"}
        )
        end = time.monotonic() + 15
        while execution["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.2)
            execution = self.c.admin("/test-executions/" + execution["id"])
        self.assertEqual(execution["status"], "completed")
        self.assertTrue(execution["assertions"]["evidence_refs"])
        rid = execution["assertions"]["evidence_refs"][0]["run_id"]
        replay = self.c.admin("/runs/" + rid + "/replays", {})
        end = time.monotonic() + 10
        while replay["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.2)
            replay = self.c.admin("/test-executions/" + replay["id"])
        self.assertEqual(replay["status"], "completed")
        self.assertEqual(replay["assertions"]["external_requests"], 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
