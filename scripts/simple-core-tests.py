"""Simple Agent core: actual provider payload, optional capabilities and parameter provenance."""

from importlib.machinery import SourceFileLoader
from pathlib import Path
import json, unittest

s = SourceFileLoader(
    "smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()


class SimpleCore(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def preview(self, doc, **kw):
        return self.c.admin("/config-previews/agent", {"document": doc, **kw})[
            "request_preview"
        ]

    def request(self, out):
        return self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]

    def test_01_empty_business_config_inherits_model_and_adds_no_prompts_or_tools(self):
        self.assertEqual(self.c.admin("/config-templates/agent"), {})
        out = self.preview({})
        self.assertEqual(out["messages"], [{"role": "user", "content": "你好"}])
        self.assertEqual(out["tools"], [])
        self.assertEqual(out["sources"]["model_selection"], "workspace.default_model")
        self.assertTrue(out["parameters"]["model"])
        self.assertTrue(
            all((v.startswith("workspace.") for v in out["budget_sources"].values()))
        )
        _, cfg, v = self.c.config("agent", {})
        self.assertTrue(self.c.admin("/configs/" + cfg["id"])["published_version_id"])

    def test_02_model_only_native_chat_saves_history_with_one_call(self):
        agent, _, _ = self.c.config("agent", {"model": "mock"})
        first = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [{"sender_id": "alice", "content": "原样输入 X300"}],
                }
            )
        )
        self.assertEqual(first["reply"], "Mock 已收到：原样输入 X300")
        req = self.request(first)
        self.assertEqual(
            req["messages"], [{"role": "user", "content": "原样输入 X300"}]
        )
        self.assertEqual(req["tools"], [])
        second = self.c.wait(
            self.c.run(
                {"session_id": first["session_id"], "messages": [{"content": "继续"}]}
            )
        )
        self.assertEqual(second["status"], "completed")
        messages = self.request(second)["messages"]
        self.assertIn({"role": "assistant", "content": first["reply"]}, messages)
        self.assertIn({"role": "user", "content": "原样输入 X300"}, messages)
        self.assertEqual(self.c.admin("/runs/" + second["run_id"])["model_calls"], 1)

    def test_03_preview_matches_actual_empty_payload_and_parameters_without_4000_clamp(
        self,
    ):
        doc = {"model": "mock", "budget": {"max_output_tokens_per_call": 8192}}
        preview = self.preview(doc, input="same input")
        agent, _, _ = self.c.config("agent", doc)
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "same input"}]})
        )
        actual = self.request(out)
        for field in [
            "messages",
            "tools",
            "parameters",
            "budget",
            "budget_sources",
            "budget_limits",
        ]:
            self.assertEqual(actual[field], preview[field], field)
        self.assertEqual(actual["parameters"]["max_tokens"], 8192)
        self.assertEqual(
            actual["budget_sources"]["max_output_tokens_per_call"],
            "agent.budget.max_output_tokens_per_call",
        )

    def test_04_explicit_prompt_and_environment_variables_are_rendered_once(self):
        p = self.preview(
            {
                "model": "mock",
                "persona": "角色",
                "instructions": "GOAL {{variables.office}} END {{context}}",
                "variables": {"office": "上海 {{budget}}"},
            },
            context={"order": "order-77"},
        )
        self.assertEqual(p["messages"][0], {"role": "system", "content": "角色"})
        wire = json.dumps(p["messages"], ensure_ascii=False)
        self.assertIn("上海 {{budget}}", wire)
        self.assertIn("order-77", wire)
        self.assertFalse(
            any(
                ("上海" in m["content"] for m in p["messages"] if m["role"] == "system")
            )
        )

    def test_05_memory_response_history_and_skills_are_independently_opted_in(self):
        for names in [
            [],
            ["write_memory"],
            ["respond"],
            ["read_session_history"],
            ["read_run_result"],
            ["read_tool_result"],
        ]:
            self.assertEqual(
                {
                    t["function"]["name"]
                    for t in self.preview({"model": "mock", "builtin_tools": names})[
                        "tools"
                    ]
                },
                set(names),
            )
        self.assertEqual(
            self.preview(
                {"model": "mock", "instructions": "{{memory}} {{tool_evidence}}"}
            )["tools"],
            [],
        )
        skill, _, _ = self.c.config(
            "skill",
            {
                "name": "simple-skill",
                "description": "INDEX_ONLY",
                "instructions": "BODY_LAZY",
                "resources": {},
            },
        )
        p = self.preview({"model": "mock", "skills": [skill]})
        self.assertEqual(
            {t["function"]["name"] for t in p["tools"]},
            {"activate_skill", "read_skill_resource"},
        )
        self.assertIn("INDEX_ONLY", json.dumps(p))
        self.assertNotIn("BODY_LAZY", json.dumps(p))

    def test_06_absent_tools_cannot_be_invoked_by_model(self):
        model, _, _ = self.c.config(
            "model",
            {"provider": "mock", "script": [s.tool("write_memory", {"updates": []})]},
        )
        agent, _, _ = self.c.config("agent", {"model": model})
        out = self.c.wait(self.c.run({"agent": agent, "messages": [{"content": "x"}]}))
        self.assertEqual(out["status"], "failed")
        self.assertEqual(out["stop_reason"], "TOOL_NOT_ALLOWED")

    def test_07_removed_settings_are_rejected_instead_of_silently_converted(self):
        for key, value in [
            ("harness", {}),
            ("runtime_prompt", "old"),
            ("scenario", "old"),
        ]:
            self.c.admin(
                "/config-previews/agent",
                {"document": {"model": "mock", key: value}},
                expected=422,
            )
        for kind in ["prompt", "scenario", "schema"]:
            self.c.admin(
                "/configs",
                {"kind": kind, "config_key": "it-removed-" + kind, "name": "removed"},
                expected=400,
            )

    def test_08_unsupported_legacy_memory_field_is_rejected_and_not_applied(self):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "script": [
                    s.tool(
                        "respond",
                        {
                            "reply": "bad",
                            "memory_updates": [
                                {"subject": "case", "key": "bad", "value": True}
                            ],
                        },
                    ),
                    {"role": "assistant", "content": "corrected"},
                ],
            },
        )
        agent, _, _ = self.c.config(
            "agent", {"model": model, "builtin_tools": ["respond"]}
        )
        out = self.c.wait(self.c.run({"agent": agent, "messages": [{"content": "x"}]}))
        self.assertEqual(out["reply"], "corrected")
        self.assertEqual(
            self.c.admin("/runs/" + out["run_id"])["working_state"]["facts"], {}
        )

    def test_09_agent_budget_origin_and_platform_configuration_guards(self):
        out = self.preview(
            {"model": "mock", "budget": {"max_output_tokens_per_call": 8192}}
        )
        self.assertEqual(out["parameters"]["max_tokens"], 8192)
        self.assertEqual(
            out["budget_sources"]["max_output_tokens_per_call"],
            "agent.budget.max_output_tokens_per_call",
        )
        platform = next(
            (
                x
                for x in self.c.admin("/configs?kind=workspace")["items"]
                if x["config_key"] == "default"
            )
        )
        self.c.admin(
            "/configs/" + platform["id"],
            {"status": "inactive", "expected_version": platform["version"]},
            method="PATCH",
            expected=422,
        )

    def test_10_business_result_memory_does_not_require_semantic_memory_or_context_flag(
        self,
    ):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "script": [
                    s.tool("respond", {"result": {"ticket_id": "TEST-RESULT-MEMORY"}})
                ],
            },
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "model": model,
                "builtin_tools": ["respond"],
                "output_format": "json",
                "instructions": "{{prior_results}}",
            },
        )
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "result only"}]})
        )
        self.assertEqual(first["result"]["ticket_id"], "TEST-RESULT-MEMORY")
        self.assertNotIn("reply", first)
        second = self.c.wait(
            self.c.run(
                {
                    "session_id": first["session_id"],
                    "messages": [{"content": "follow up"}],
                }
            )
        )
        req = self.request(second)
        self.assertIn(first["run_id"], json.dumps(req["messages"]))
        self.assertIn("TEST-RESULT-MEMORY", json.dumps(req["messages"]))
        self.assertEqual([t["function"]["name"] for t in req["tools"]], ["respond"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
