"""Actual Docker API/SSE/HTTPS/Java/caller and output contract verification."""

from importlib.machinery import SourceFileLoader
from pathlib import Path
from urllib.request import Request, urlopen
import json, time, unittest, uuid, subprocess

s = SourceFileLoader(
    "iris_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()


def stream(client, run_id, cursor=None, key=None):
    headers = {
        "Authorization": "Bearer " + (key or client.key),
        "Accept": "text/event-stream",
    }
    if cursor:
        headers["Last-Event-ID"] = cursor
    with urlopen(
        Request(s.BASE + "/api/v1/runs/" + run_id + "/stream", headers=headers),
        timeout=25,
    ) as response:
        event = {}
        data = []
        for raw in response:
            line = raw.decode().rstrip("\r\n")
            if line.startswith("event:"):
                event["type"] = line[6:].strip()
            elif line.startswith("id:"):
                event["id"] = line[3:].strip()
            elif line.startswith("data:"):
                data.append(line[5:].strip())
            elif not line and data:
                event["data"] = json.loads("\n".join(data))
                yield event
                if event["type"] in (
                    "run.completed",
                    "run.stopped",
                    "run.paused",
                    "stream.error",
                ):
                    return
                event = {}
                data = []


class RuntimeContracts(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def test_01_reply_and_result_coexist(self):
        agent = self.c.scripted(
            [
                s.tool(
                    "respond",
                    {
                        "status": "completed",
                        "reply": "工单结果请查收",
                        "result": {"ticket_id": "TEST-COEXIST"},
                    },
                )
            ]
        )
        out = self.c.wait(
            self.c.run(
                {"agent": agent, "messages": [{"content": "返回文字和业务数据"}]}
            )
        )
        self.assertEqual(out["status"], "completed")
        self.assertEqual(out["reply"], "工单结果请查收")
        self.assertEqual(out["result"]["ticket_id"], "TEST-COEXIST")
        self.assertIn("reply_id", out)

    def test_02_schema_required_result_and_background_result(self):
        schema = {
            "type": "object",
            "required": ["ok"],
            "properties": {"ok": {"type": "boolean"}},
        }
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "script": [
                    s.tool("respond", {"status": "completed", "result": {"ok": True}})
                ],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "background"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "output_schema": schema,
                "builtin_tools": [
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
                "output_format": "json",
            },
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "background"}]})
        )
        self.assertEqual(out["status"], "completed")
        self.assertEqual(out["result"], {"ok": True})
        self.assertNotIn("reply", out)

    def test_03_java_tool_executes_inside_iris(self):
        tool, _, _ = self.c.config(
            "tool",
            {
                "name": "create_java_ticket",
                "description": "TEST Java ticket",
                "input_schema": {"type": "object"},
                "output_schema": {"type": "object", "required": ["ticket_id"]},
                "effect": "write",
                "execution_mode": "java",
                "handler": "demo.ticket",
                "output_format": "json",
            },
        )
        agent = self.c.scripted(
            [
                s.tool("create_java_ticket", {"model": "X200"}),
                s.tool(
                    "respond",
                    {
                        "status": "completed",
                        "reply": "Java 测试工单完成",
                        "result": {"path": "java"},
                    },
                ),
            ],
            tools=[tool],
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "create"}]})
        )
        self.assertEqual(out["status"], "completed", out)
        d = self.c.admin("/runs/" + out["run_id"])
        self.assertEqual(d["actions"][0]["status"], "succeeded")
        self.assertTrue(d["actions"][0]["result"]["ticket_id"].startswith("TEST-JAVA-"))
        self.assertEqual(d["model_calls"], 2)

    def test_03_independent_writes_and_retry_budget(self):
        tool = self.c.config(
            "tool",
            {
                "name": "record_ticket",
                "description": "TEST Java writes",
                "input_schema": {"type": "object"},
                "effect": "write",
                "execution_mode": "java",
                "handler": "demo.ticket",
            },
        )[0]
        agent = self.c.scripted(
            [
                s.tool("record_ticket", {"model": model})
                for model in ("X200", "X300", "X200", "X200")
            ],
            tools=[tool],
            budget={"max_same_action_retries": 1},
        )
        body = {"agent": agent, "messages": [{"content": "test repeated writes"}]}
        idem = uuid.uuid4().hex
        out = self.c.wait(self.c.run(body, idem))
        self.assertEqual(out["status"], "limit_reached", out)
        self.assertEqual(out["stop_reason"], "NO_PROGRESS_LIMIT")
        self.assertEqual(self.c.run(body, idem)["run_id"], out["run_id"])
        detail = self.c.admin("/runs/" + out["run_id"])
        self.assertEqual(detail["tool_calls"], 3)
        actions = detail["actions"]
        self.assertEqual(len(actions), 3)
        self.assertEqual(len({a["result"]["ticket_id"] for a in actions}), 3)
        self.assertEqual(
            len({a["execution_context"]["idempotency_key"] for a in actions}), 3
        )

    def test_04_https_tool_executes_inside_iris(self):
        tool, _, _ = self.c.config(
            "tool",
            {
                "name": "create_http_ticket",
                "description": "TEST HTTPS ticket",
                "input_schema": {"type": "object"},
                "output_schema": {"type": "object", "required": ["ticket_id"]},
                "effect": "write",
                "execution_mode": "http",
                "url": "https://iris-tool-fixture:8443/tickets",
                "output_format": "json",
            },
        )
        agent = self.c.scripted(
            [
                s.tool("create_http_ticket", {"model": "X200"}),
                s.response("HTTP 测试工单完成"),
            ],
            tools=[tool],
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "create"}]})
        )
        self.assertEqual(out["status"], "completed", out)
        d = self.c.admin("/runs/" + out["run_id"])
        self.assertEqual(d["actions"][0]["status"], "succeeded")
        self.assertTrue(d["actions"][0]["result"]["ticket_id"].startswith("TEST-HTTP-"))
        self.assertEqual(d["actions"][0]["result"]["requests"], 1)

    def test_05_caller_tool_pauses_and_resumes(self):
        agent = self.c.scripted(
            [
                s.tool(
                    "ticket_create",
                    {
                        "product_model": "X200",
                        "symptom": "broken",
                        "contact_phone": "13800000000",
                        "service_address": "测试地址",
                    },
                ),
                s.response("调用方执行完成"),
            ],
            tools=["ticket.create"],
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "create"}]})
        )
        self.assertEqual(out["status"], "needs_action")
        aid = out["actions"][0]["action_id"]
        claim = self.c.call(
            f"/api/v1/runs/{out['run_id']}/actions/{aid}/claim", {}, expected=200
        )[1]
        client = "import sys,json,ssl,urllib.request; p=json.load(sys.stdin); r=urllib.request.Request('https://iris-tool-fixture:8443/tickets',data=json.dumps(p['arguments']).encode(),headers={'Content-Type':'application/json','Idempotency-Key':p['idempotency_key']}); print(urllib.request.urlopen(r,context=ssl.create_default_context(cafile='/fixture/cert.pem')).read().decode())"
        output = json.loads(
            subprocess.check_output(
                [
                    str(Path(__file__).with_name("docker.sh")),
                    "exec",
                    "-i",
                    "iris-tool-fixture",
                    "python",
                    "-c",
                    client,
                ],
                input=json.dumps(
                    {
                        "arguments": out["actions"][0]["arguments"],
                        "idempotency_key": claim["idempotency_key"],
                    }
                ),
                text=True,
            )
        )
        self.assertEqual(output["requests"], 1)
        self.c.call(
            f"/api/v1/runs/{out['run_id']}/tool-results",
            {
                "results": [
                    {
                        "action_id": aid,
                        "execution_token": claim["execution_token"],
                        "status": "succeeded",
                        "output": output,
                    }
                ]
            },
            expected=202,
        )
        final = self.c.wait(
            self.c.call("/api/v1/runs/" + out["run_id"], expected=200)[1]
        )
        self.assertEqual(final["status"], "completed")
        self.assertEqual(final["run_id"], out["run_id"])
        self.assertEqual(
            self.c.admin("/runs/" + out["run_id"])["actions"][0]["result"]["ticket_id"],
            output["ticket_id"],
        )

    def test_06_sse_emits_upstream_deltas_before_completion(self):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "stream_script": [
                    {"delay_ms": 250, "delta": {"content": "真正"}},
                    {"delay_ms": 350, "delta": {"content": "流式"}},
                    {"delay_ms": 350, "delta": {"content": "回复"}},
                ],
                "script": [s.response("真正流式回复")],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "stream"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "builtin_tools": [
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
            },
        )
        run = self.c.run({"agent": agent, "messages": [{"content": "stream"}]})
        events = []
        start = time.monotonic()
        name = ""
        data = []
        req = Request(
            s.BASE + "/api/v1/runs/" + run["run_id"] + "/stream",
            headers={
                "Authorization": "Bearer " + self.c.key,
                "Accept": "text/event-stream",
            },
        )
        with urlopen(req, timeout=20) as response:
            self.assertIn("text/event-stream", response.headers["Content-Type"])
            for line in response:
                line = line.decode().rstrip("\r\n")
                if line.startswith("event:"):
                    name = line[6:].strip()
                elif line.startswith("data:"):
                    data.append(line[5:].strip())
                elif not line and data:
                    events.append(
                        (name, json.loads("\n".join(data)), time.monotonic() - start)
                    )
                    data = []
                    if name in ("run.completed", "run.stopped", "run.paused"):
                        break
        delta = [x for x in events if x[0] == "reply.delta"]
        final = events[-1]
        self.assertEqual("".join((x[1]["delta"] for x in delta)), "真正流式回复")
        self.assertEqual(final[0], "run.completed")
        self.assertLess(delta[0][2], final[2] - 0.25)
        self.assertEqual(final[1]["reply"], "真正流式回复")
        self.c.call(
            "/api/v1/runs/" + run["run_id"] + "/stream", auth=False, expected=401
        )

    def test_07_model_pickers_types_are_verified_server_side(self):
        models = {
            x["config_key"]: x for x in self.c.admin("/configs?kind=model")["items"]
        }
        self.assertEqual(models["mock"]["model_type"], "chat")
        self.assertEqual(models["mock-asr"]["model_type"], "asr")

    def test_08_caller_test_fixture_drives_tool_results(self):
        tool, _, _ = self.c.config(
            "tool",
            {
                "name": "fixture_query",
                "description": "test fixture",
                "effect": "read",
                "execution_mode": "caller",
                "input_schema": {"type": "object"},
            },
        )
        agent = self.c.scripted(
            [s.tool("fixture_query", {}), s.response("fixture done")], tools=[tool]
        )
        case = self.c.admin(
            "/test-cases",
            {
                "name": "SSE/tools regression",
                "fixture": {
                    "agent": agent,
                    "steps": [{"content": "query"}],
                    "tool_results": {tool: {"answer": "test fixture"}},
                },
                "expected": {"status": "completed", "reply_contains": "fixture done"},
            },
        )
        execution = self.c.admin(
            "/test-executions", {"test_case_ref": case["id"], "mode": "sandbox"}
        )
        end = time.monotonic() + 15
        while execution["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.15)
            execution = self.c.admin("/test-executions/" + execution["id"])
        self.assertEqual(execution["status"], "completed", execution)

    def test_09_https_get_receives_encoded_arguments(self):
        tool, _, _ = self.c.config(
            "tool",
            {
                "name": "query_http",
                "description": "GET arguments",
                "input_schema": {"type": "object"},
                "effect": "read",
                "execution_mode": "http",
                "method": "GET",
                "url": "https://iris-tool-fixture:8443/query?fixed=1",
            },
        )
        agent = self.c.scripted(
            [
                s.tool("query_http", {"model": "X200 & 中文", "count": 2}),
                s.response("GET done"),
            ],
            tools=[tool],
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "query"}]})
        )
        self.assertEqual(out["status"], "completed", out)
        action = self.c.admin("/runs/" + out["run_id"])["actions"][0]
        self.assertEqual(
            action["result"]["query"],
            {"fixed": ["1"], "model": ["X200 & 中文"], "count": ["2"]},
        )

    def test_10_large_business_results_are_bounded_and_traceable_in_memory(self):
        result = {
            "records": [{"index": i, "note": "业务数据" * 30} for i in range(150)]
        }
        agent = self.c.scripted(
            [s.tool("respond", {"status": "completed", "result": result})]
        )
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "generate data"}]})
        )
        self.assertEqual(first["result"], result)
        second = self.c.wait(
            self.c.run(
                {
                    "session_id": first["session_id"],
                    "messages": [{"content": "follow up"}],
                }
            )
        )
        self.assertEqual(second["status"], "completed", second)
        request = self.c.admin("/runs/" + second["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]
        text = json.dumps(request, ensure_ascii=False)
        self.assertIn(first["run_id"], text)
        self.assertIn("result_excerpt", text)
        self.assertIn("read_run_result", json.dumps(request))
        self.assertLess(len(text), 13000)

    def streaming_agent(self, delay=650):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "stream_script": [
                    {"delay_ms": 250, "delta": {"content": "甲"}},
                    {"delay_ms": delay, "delta": {"content": "乙"}},
                    {"delay_ms": delay, "delta": {"content": "丙"}},
                ],
                "script": [s.response("甲乙丙")],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "stream"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "builtin_tools": [
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
            },
        )
        return agent

    def test_11_last_event_id_reconnect_does_not_repeat_deltas_or_inference(self):
        r = self.c.run(
            {"agent": self.streaming_agent(), "messages": [{"content": "reconnect"}]}
        )
        cursor = None
        connection = stream(self.c, r["run_id"])
        for e in connection:
            if e["type"] == "reply.delta":
                cursor = e["id"]
                self.assertEqual(e["data"]["delta"], "甲")
                break
        connection.close()
        self.assertIsNotNone(cursor)
        events = list(stream(self.c, r["run_id"], cursor))
        self.assertEqual(
            "".join((e["data"]["delta"] for e in events if e["type"] == "reply.delta")),
            "乙丙",
        )
        self.assertEqual(events[-1]["type"], "run.completed")
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["model_calls"], 1)

    def test_12_cancel_stops_stream_and_does_not_report_partial_reply_as_completed(
        self,
    ):
        r = self.c.run(
            {"agent": self.streaming_agent(1200), "messages": [{"content": "cancel"}]}
        )
        events = []
        for e in stream(self.c, r["run_id"]):
            events.append(e)
            if e["type"] == "reply.delta":
                self.c.call("/api/v1/runs/" + r["run_id"] + "/cancel", {}, expected=200)
        self.assertEqual(events[-1]["type"], "run.stopped")
        self.assertEqual(events[-1]["data"]["status"], "cancelled")
        self.assertNotIn("reply", events[-1]["data"])

    def test_13_result_is_not_streamed_until_complete_and_schema_valid(self):
        schema = {
            "type": "object",
            "required": ["ok"],
            "properties": {"ok": {"type": "boolean"}},
        }
        args = json.dumps(
            {
                "status": "completed",
                "reply": "可展示的草稿",
                "result": {"ok": "invalid"},
            }
        )
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "stream_script": [
                    {
                        "delay_ms": 250,
                        "delta": {
                            "tool_calls": [
                                {
                                    "index": 0,
                                    "function": {
                                        "name": "respond",
                                        "arguments": args[:40],
                                    },
                                }
                            ]
                        },
                    },
                    {
                        "delay_ms": 300,
                        "delta": {
                            "tool_calls": [
                                {"index": 0, "function": {"arguments": args[40:]}}
                            ]
                        },
                    },
                ],
                "script": [
                    s.tool(
                        "respond",
                        {
                            "status": "completed",
                            "reply": "可展示的草稿",
                            "result": {"ok": "invalid"},
                        },
                    )
                ],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "schema"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "output_schema": schema,
                "budget": {"max_model_calls": 2},
                "builtin_tools": [
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
                "output_format": "json",
            },
        )
        r = self.c.run({"agent": agent, "messages": [{"content": "schema"}]})
        events = list(stream(self.c, r["run_id"]))
        self.assertTrue(any((e["type"] == "reply.delta" for e in events)))
        self.assertEqual(events[-1]["type"], "run.stopped")
        self.assertEqual(events[-1]["data"]["status"], "limit_reached")
        self.assertEqual(events[-1]["data"]["stop_reason"], "MODEL_CALL_LIMIT")
        self.assertNotIn("result", events[-1]["data"])
        self.assertFalse(any(("result" in e["data"] for e in events)))

    def test_14_stream_obeys_app_isolation_and_read_scope(self):
        app = self.c.admin(
            "/apps",
            {
                "app_key": "it-stream-" + uuid.uuid4().hex[:8],
                "name": "stream auth",
                "default_agent": "mock-agent",
                "allowed_agents": ["mock-agent"],
                "scopes": ["runs:write"],
            },
        )
        key = self.c.admin("/apps/" + app["id"] + "/api-keys", {})["api_key"]
        r = self.c.wait(
            self.c.run({"agent": "mock-agent", "messages": [{"content": "private"}]})
        )
        self.c.call("/api/v1/runs/" + r["run_id"] + "/stream", key=key, expected=403)
        app2 = self.c.admin(
            "/apps",
            {
                "app_key": "it-stream-" + uuid.uuid4().hex[:8],
                "name": "stream isolation",
                "default_agent": "mock-agent",
                "allowed_agents": ["mock-agent"],
                "scopes": ["runs:read"],
            },
        )
        key2 = self.c.admin("/apps/" + app2["id"] + "/api-keys", {})["api_key"]
        self.c.call("/api/v1/runs/" + r["run_id"] + "/stream", key=key2, expected=404)

    def test_15_revoked_key_closes_existing_subscription(self):
        agent = self.streaming_agent(2000)
        app = self.c.admin(
            "/apps",
            {
                "app_key": "it-stream-" + uuid.uuid4().hex[:8],
                "name": "stream revoke",
                "default_agent": agent,
                "allowed_agents": [agent],
                "scopes": ["runs:read", "runs:write"],
            },
        )
        key = self.c.admin("/apps/" + app["id"] + "/api-keys", {})
        r = self.c.call(
            "/api/v1/runs",
            {"agent": agent, "messages": [{"content": "revoke"}]},
            key=key["api_key"],
            expected=202,
        )[1]
        events = []
        for e in stream(self.c, r["run_id"], key=key["api_key"]):
            events.append(e)
            if e["type"] == "reply.delta":
                self.c.admin("/api-keys/" + key["key_id"] + "/revoke", {})
        self.assertEqual(events[-1]["type"], "stream.error")
        self.assertEqual(events[-1]["data"]["error"]["code"], "INVALID_API_KEY")
        cleanup = self.c.admin("/apps/" + app["id"] + "/api-keys", {})["api_key"]
        self.c.call(
            "/api/v1/runs/" + r["run_id"] + "/cancel", {}, key=cleanup, expected=200
        )

    def test_16_historical_result_cannot_be_read_from_another_session(self):
        first = self.c.wait(
            self.c.run(
                {
                    "agent": self.c.scripted(
                        [
                            s.tool(
                                "respond",
                                {
                                    "status": "completed",
                                    "result": {"private": "hidden"},
                                },
                            )
                        ]
                    ),
                    "messages": [{"content": "private result"}],
                }
            )
        )
        other = self.c.scripted(
            [
                s.tool(
                    "read_run_result", {"run_id": first["run_id"], "path": "/private"}
                ),
                s.response("scoped read rejected"),
            ]
        )
        out = self.c.wait(
            self.c.run(
                {
                    "agent": other,
                    "messages": [{"content": "attempt cross session read"}],
                }
            )
        )
        self.assertEqual(out["status"], "completed", out)
        rounds = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]
        self.assertIn("HISTORY_NOT_FOUND", json.dumps(rounds[-1]["request_snapshot"]))
        self.assertNotIn("hidden", json.dumps(rounds[-1]["request_snapshot"]))

    def test_17_invalid_http_configuration_is_rejected_during_validation(self):
        base = {
            "name": "bad_http",
            "description": "invalid HTTP",
            "execution_mode": "http",
            "effect": "read",
            "input_schema": {"type": "object"},
            "url": "https://iris-tool-fixture:8443/query",
        }
        for patch, code in [
            ({"url": "https://invalid host/"}, "TOOL_URL_DENIED"),
            ({"method": "DELETE"}, "TOOL_METHOD_DENIED"),
            ({"timeout_ms": -1}, "TOOL_TIMEOUT_INVALID"),
        ]:
            cfg = self.c.admin(
                "/configs",
                {
                    "kind": "tool",
                    "config_key": "it-" + uuid.uuid4().hex[:12],
                    "name": "HTTP validation",
                },
            )
            version = self.c.admin(
                "/configs/" + cfg["id"] + "/versions",
                {"version_key": "1", "document": {**base, **patch}},
            )
            validation = self.c.admin(
                f"/configs/{cfg['id']}/versions/{version['id']}/validate", {}
            )
            self.assertFalse(validation["valid"])
            self.assertEqual(validation["errors"][0]["code"], code)


if __name__ == "__main__":
    unittest.main(verbosity=2)
