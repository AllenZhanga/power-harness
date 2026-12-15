"""Docker checks of optional managed prompts, semantic memory and the generic model loop."""

from pathlib import Path
from importlib.machinery import SourceFileLoader
import json, unittest, uuid, time

s = SourceFileLoader(
    "iris_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()


def memory(updates):
    return s.tool("write_memory", {"updates": updates})


def fact(subject="alice", key="model", value="X200"):
    return {"subject": subject, "key": key, "value": value}


class DialogueAPI(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def details(self, out):
        return self.c.admin("/runs/" + out["run_id"])

    def rounds(self, out):
        return self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]

    def execute(self, script, messages=None, **kwargs):
        return self.c.wait(
            self.c.run(
                {
                    "agent": self.c.scripted(script, **kwargs),
                    "messages": messages or [{"sender_id": "alice", "content": "X200"}],
                }
            )
        )

    def test_01_direct_prompt_versions_are_fixed_per_session(self):
        agent, cfg, _ = self.c.config(
            "agent", {"model": "mock", "instructions": "PROMPT_A"}
        )
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "one"}]})
        )
        v = self.c.admin(
            "/configs/" + cfg["id"] + "/versions",
            {
                "version_key": "2",
                "document": {"model": "mock", "instructions": "PROMPT_B"},
            },
        )
        check = self.c.admin(
            "/configs/" + cfg["id"] + "/versions/" + v["id"] + "/validate", {}
        )
        self.assertTrue(check["valid"])
        self.c.admin(
            "/configs/" + cfg["id"] + "/versions/" + v["id"] + "/publish",
            {"expected_version": v["version"], "validated_digest": check["digest"]},
        )
        old = self.c.wait(
            self.c.run(
                {"session_id": first["session_id"], "messages": [{"content": "two"}]}
            )
        )
        new = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "three"}]})
        )
        self.assertIn(
            "PROMPT_A", json.dumps(self.rounds(old)[0]["request_snapshot"]["messages"])
        )
        self.assertIn(
            "PROMPT_B", json.dumps(self.rounds(new)[0]["request_snapshot"]["messages"])
        )
        self.assertNotEqual(
            self.details(old)["snapshot"]["config"]["agent"]["_version_id"],
            self.details(new)["snapshot"]["config"]["agent"]["_version_id"],
        )

    def test_02_group_names_and_memory_subjects_are_preserved(self):
        out = self.execute(
            [memory([fact(), fact("bob", value="X300")]), s.response("saved")],
            messages=[
                {"sender_id": "alice", "sender_name": "张三", "content": "X200"},
                {"sender_id": "bob", "sender_name": "李四", "content": "X300"},
            ],
        )
        self.assertEqual(out["status"], "completed", out)
        d = self.details(out)
        req = self.rounds(out)[0]["request_snapshot"]
        tool = next(
            (
                t["function"]
                for t in req["tools"]
                if t["function"]["name"] == "write_memory"
            )
        )
        self.assertEqual(
            set(
                tool["parameters"]["properties"]["updates"]["items"]["properties"][
                    "subject"
                ]["enum"]
            ),
            {"case", "alice", "bob"},
        )
        self.assertIn("张三", json.dumps(req["messages"], ensure_ascii=False))
        self.assertIn("李四", json.dumps(req["messages"], ensure_ascii=False))
        self.assertEqual(len(d["snapshot"]["context"]["current_messages"]), 2)
        for who, value in [("alice", "X200"), ("bob", "X300")]:
            self.assertEqual(d["working_state"]["facts"][who]["model"]["value"], value)

    def test_03_invalid_memory_is_feedback_and_corrected_by_model(self):
        out = self.execute(
            [memory([fact("user_alice")]), memory([fact()]), s.response("saved")]
        )
        self.assertEqual(out["status"], "completed", out)
        d = self.details(out)
        self.assertEqual(d["model_calls"], 3)
        self.assertNotIn("user_alice", d["working_state"]["facts"])
        self.assertEqual(d["working_state"]["facts"]["alice"]["model"]["value"], "X200")
        self.assertIn(
            "SCHEMA_VALIDATION", json.dumps(self.rounds(out)[1]["request_snapshot"])
        )

    def test_04_memory_validation_is_atomic_and_cannot_bypass_budget(self):
        out = self.execute(
            [memory([fact(), fact("invented")])],
            budget={"max_model_calls": 2, "max_tool_calls": 10},
        )
        self.assertEqual(out["status"], "limit_reached")
        self.assertNotIn("reply", out)
        self.assertEqual(self.details(out)["working_state"]["facts"], {})

    def test_05_knowledge_lookup_respects_the_selected_query(self):
        out = self.execute(
            [
                s.tool("knowledge_search", {"query": "上门费用", "model": "X200"}),
                s.tool(
                    "knowledge_search",
                    {"query": "无法开机，电源灯不亮", "model": "X200"},
                ),
                s.response("lookups done"),
            ],
            tools=["knowledge.search"],
        )
        self.assertEqual(out["status"], "completed", out)
        actions = self.details(out)["actions"]
        self.assertFalse(actions[0]["result"]["matched"])
        self.assertEqual(actions[0]["result"]["documents"], [])
        self.assertTrue(actions[1]["result"]["matched"])
        self.assertEqual(actions[1]["result"]["documents"][0]["model"], "X200")

    def test_06_console_delivery_is_idempotent_and_not_duplicated_in_history(self):
        first = self.c.wait(
            self.c.run(
                {
                    "agent": "mock-agent",
                    "messages": [{"sender_id": "alice", "content": "first"}],
                }
            )
        )
        body = {"reply_id": first["reply_id"], "status": "delivered"}
        idem = "it-delivery-" + uuid.uuid4().hex
        path = "/admin/v1/sessions/" + first["session_id"] + "/delivery-receipts"
        for _ in range(2):
            self.c.call(path, body, admin=True, idem=idem, expected=200)
        second = self.c.wait(
            self.c.run(
                {
                    "session_id": first["session_id"],
                    "messages": [{"sender_id": "alice", "content": "second"}],
                }
            )
        )
        assistant = [
            m
            for m in self.rounds(second)[0]["request_snapshot"]["messages"]
            if m["role"] == "assistant"
        ]
        self.assertEqual(len(assistant), 1)
        self.assertEqual(assistant[0]["content"], first["reply"])

    def test_07_unknown_template_variable_is_rejected(self):
        cfg = self.c.admin(
            "/configs",
            {
                "kind": "agent",
                "config_key": "it-" + uuid.uuid4().hex[:12],
                "name": "invalid variable",
            },
        )
        v = self.c.admin(
            "/configs/" + cfg["id"] + "/versions",
            {"version_key": "1", "document": {"instructions": "{{eval_code}}"}},
        )
        validation = self.c.admin(
            "/configs/" + cfg["id"] + "/versions/" + v["id"] + "/validate", {}
        )
        self.assertFalse(validation["valid"])
        self.assertEqual(validation["errors"][0]["code"], "INVALID_PROMPT")

    def test_08_native_text_ends_in_one_call_without_mandatory_memory(self):
        out = self.execute([{"role": "assistant", "content": "你希望先了解哪一点？"}])
        d = self.details(out)
        self.assertEqual(out["reply"], "你希望先了解哪一点？")
        self.assertEqual(out["status"], "completed")
        self.assertEqual(d["model_calls"], 1)
        self.assertEqual(d["tool_calls"], 0)
        self.assertEqual(d["working_state"]["facts"], {})
        self.assertFalse(
            any(
                (
                    e["event_type"] == "response.protocol_required"
                    for e in self.c.admin("/runs/" + out["run_id"] + "/events")["items"]
                )
            )
        )

    def test_09_test_manager_checks_durable_memory(self):
        agent = self.c.scripted([memory([fact()]), s.response("done")])
        for expected, status in [("X200", "completed"), ("X300", "failed")]:
            case = self.c.admin(
                "/test-cases",
                {
                    "name": "Durable memory assertion",
                    "fixture": {
                        "agent": agent,
                        "steps": [{"sender_id": "alice", "content": "X200"}],
                    },
                    "expected": {
                        "state_checks": [
                            {
                                "path": "/working_state/facts/alice/model/value",
                                "equals": expected,
                            }
                        ]
                    },
                },
            )
            result = self.c.admin(
                "/test-executions", {"test_case_ref": case["id"], "mode": "mock"}
            )
            end = time.monotonic() + 15
            while result["status"] in ("queued", "running") and time.monotonic() < end:
                time.sleep(0.1)
                result = self.c.admin("/test-executions/" + result["id"])
            self.assertEqual(result["status"], status, result)
            self.assertEqual(
                result["assertions"]["assertions"][0]["check"], "state_equals"
            )

    def test_10_malformed_tool_json_is_feedback_not_program_repair(self):
        for invalid in ["{bad", '{"reply":"must not complete"} trailing']:
            with self.subTest(invalid=invalid):
                broken = s.tool("respond", {})
                broken["tool_calls"][0]["function"]["arguments"] = invalid
                out = self.execute(
                    [
                        broken,
                        memory([fact()]),
                        s.response("model fixed", status="needs_input"),
                    ]
                )
                self.assertEqual(out["status"], "needs_input", out)
                self.assertEqual(out["reply"], "model fixed")
                self.assertEqual(self.details(out)["model_calls"], 3)
                self.assertIn(
                    "INVALID_TOOL_ARGUMENTS",
                    json.dumps(self.rounds(out)[1]["request_snapshot"]),
                )

    def test_11_numeric_identity_is_rejected_without_coercion(self):
        out = self.execute(
            [memory([fact(123)]), memory([fact("123")]), s.response("fixed")],
            messages=[{"sender_id": "123", "content": "X200"}],
        )
        self.assertEqual(out["status"], "completed")
        self.assertEqual(
            self.details(out)["working_state"]["facts"]["123"]["model"]["value"], "X200"
        )
        self.assertIn(
            "SCHEMA_VALIDATION", json.dumps(self.rounds(out)[1]["request_snapshot"])
        )

    def test_12_memory_and_output_are_independent_optional_capabilities(self):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "script": [
                    memory([fact()]),
                    {"role": "assistant", "content": "已记住型号。"},
                ],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "model": model,
                "builtin_tools": ["write_memory"],
                "instructions": "\n{{memory}}",
            },
        )
        out = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [{"sender_id": "alice", "content": "X200"}],
                }
            )
        )
        self.assertEqual(out["status"], "completed", out)
        self.assertEqual(
            self.details(out)["working_state"]["facts"]["alice"]["model"]["value"],
            "X200",
        )
        names = [
            t["function"]["name"]
            for t in self.rounds(out)[0]["request_snapshot"]["tools"]
        ]
        self.assertEqual(names, ["write_memory"])

    def test_13_empty_response_arguments_are_feedback_not_runtime_crash(self):
        bare = s.tool("respond", {})
        bare["tool_calls"][0]["function"]["arguments"] = ""
        out = self.execute([bare, s.response("valid response")])
        self.assertEqual(out["status"], "completed", out)
        self.assertEqual(out["reply"], "valid response")
        self.assertEqual(self.details(out)["model_calls"], 2)

    def test_14_recorded_replay_uses_saved_tool_feedback_without_requests(self):
        bad = s.tool("respond", {"reply": ["bad"]})
        out = self.execute([bad, memory([fact()]), s.response("corrected")])
        self.assertEqual(out["status"], "completed", out)
        replay = self.c.admin("/runs/" + out["run_id"] + "/replays", {})
        end = time.monotonic() + 10
        while replay["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.1)
            replay = self.c.admin("/test-executions/" + replay["id"])
        self.assertEqual(replay["status"], "completed", replay)
        self.assertEqual(replay["assertions"]["external_requests"], 0)
        self.assertEqual(replay["assertions"]["result"]["reply"], "corrected")
        self.assertTrue(
            any(("event_id" in ref for ref in replay["assertions"]["evidence_refs"]))
        )

    def test_15_model_parameters_are_validated_before_publish(self):
        for patch in [{"thinking": "unknown"}, {"timeout_seconds": 1}]:
            cfg = self.c.admin(
                "/configs",
                {
                    "kind": "model",
                    "config_key": "it-thinking-" + uuid.uuid4().hex[:12],
                    "name": "invalid model",
                },
            )
            v = self.c.admin(
                "/configs/" + cfg["id"] + "/versions",
                {
                    "version_key": "1",
                    "document": {
                        "provider": "deepseek",
                        "model_id": "deepseek-flash",
                        "secret_ref": "deepseek-api-key",
                        **patch,
                    },
                },
            )
            check = self.c.admin(
                f"/configs/{cfg['id']}/versions/{v['id']}/validate", {}
            )
            self.assertFalse(check["valid"])
            self.assertEqual(check["errors"][0]["code"], "INVALID_MODEL_CONFIG")

    def test_16_model_corrects_invalid_reply_parts_then_history_remains_usable(self):
        bad = s.tool("respond", {"reply": ["invalid string part"]})
        fake = s.tool(
            "respond",
            {
                "reply": [
                    {"type": "image", "resource_ref": "media_not_owned_or_existing"}
                ]
            },
        )
        good = s.tool(
            "respond", {"reply": [{"type": "text", "text": "valid text part"}]}
        )
        agent = self.c.scripted([bad, fake, good])
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "first"}]})
        )
        self.assertEqual(first["status"], "completed", first)
        self.assertEqual(self.details(first)["model_calls"], 3)
        for invalid in [
            ["bad part"],
            [{"type": "image", "resource_ref": "media_not_owned_or_existing"}],
        ]:
            self.c.call(
                "/api/v1/sessions/" + first["session_id"] + "/delivery-receipts",
                {"reply_id": first["reply_id"], "status": "edited", "content": invalid},
                expected=422,
            )
        self.c.call(
            "/api/v1/sessions/" + first["session_id"] + "/delivery-receipts",
            {"reply_id": first["reply_id"], "status": "delivered"},
            expected=200,
        )
        second = self.c.wait(
            self.c.run(
                {"session_id": first["session_id"], "messages": [{"content": "second"}]}
            )
        )
        self.assertEqual(second["status"], "completed", second)
        self.assertIn(
            {
                "role": "assistant",
                "content": [{"type": "text", "text": "valid text part"}],
            },
            self.rounds(second)[0]["request_snapshot"]["messages"],
        )

    def test_17_text_parts_and_model_data_have_no_business_word_gate(self):
        output = s.tool(
            "respond",
            {
                "reply": [
                    {"type": "text", "text": "工单已"},
                    {"type": "text", "text": "创建"},
                ],
                "result": {"ticket_id": "MODEL-DATA-ONLY"},
            },
        )
        model, _, _ = self.c.config("model", {"provider": "mock", "script": [output]})
        agent, _, _ = self.c.config(
            "agent",
            {
                "model": model,
                "output_format": "json",
                "builtin_tools": ["respond"],
            },
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "no real operation"}]})
        )
        self.assertEqual(out["status"], "completed", out)
        self.assertEqual(
            out["reply"],
            [
                {"type": "text", "text": "工单已"},
                {"type": "text", "text": "创建"},
            ],
        )
        self.assertEqual(out["result"], {"ticket_id": "MODEL-DATA-ONLY"})
        self.assertEqual(self.details(out)["tool_calls"], 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
