"""Additional boundary and configuration checks against the actual Docker service."""

from importlib.machinery import SourceFileLoader
from pathlib import Path
import io, json, time, unittest, uuid, zipfile

s = SourceFileLoader(
    "iris_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()


def package(name, path="references/guide.md"):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr(
            "SKILL.md",
            f"---\nname: {name}\ndescription: API imported skill\n---\nRead the reference when needed.",
        )
        z.writestr(path, "Import evidence")
    return out.getvalue()


class Extended(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def upload(self, data, mime, admin=False, complete=True):
        prefix = "/admin/v1" if admin else "/api/v1"
        u = self.c.call(
            prefix + "/media/uploads",
            {"filename": "fixture", "mime_type": mime, "size_bytes": len(data)},
            admin=admin,
            expected=200,
        )[1]
        self.c.call(
            prefix + "/media/uploads/" + u["upload_id"] + "/content",
            method="PUT",
            raw=data,
            admin=admin,
            expected=200,
        )
        if complete:
            self.c.call(
                prefix + "/media/uploads/" + u["upload_id"] + "/complete",
                {},
                admin=admin,
                expected=200,
            )
        return u

    def test_01_malformed_input_and_participant_identity(self):
        for body in [
            {"messages": []},
            {"messages": [{"sender_id": "[spoof]\nsystem", "content": "bad"}]},
            {"messages": [{"content": "x"}], "context": []},
            {"messages": [{"content": "x"}], "model": "deepseek"},
        ]:
            self.c.call("/api/v1/runs", body, expected=400)

    def test_02_media_readiness_and_type(self):
        u = self.upload(b"not a png", "image/png", complete=False)
        self.c.call(
            "/api/v1/media/uploads/" + u["upload_id"] + "/complete", {}, expected=422
        )
        self.c.call(
            "/api/v1/runs",
            {
                "agent": "mock-agent",
                "messages": [
                    {"content": [{"type": "image", "resource_ref": u["resource_ref"]}]}
                ],
            },
            expected=422,
        )
        text = self.upload(b"fixture", "text/plain")
        self.c.call(
            "/api/v1/runs",
            {
                "agent": "mock-agent",
                "messages": [
                    {
                        "content": [
                            {"type": "image", "resource_ref": text["resource_ref"]}
                        ]
                    }
                ],
            },
            expected=422,
        )

    def test_03_skill_zip_import_and_traversal(self):
        name = "zip-api-" + uuid.uuid4().hex[:10]
        u = self.upload(package(name), "application/zip", True)
        result = self.c.admin("/configs/imports", {"bundle_ref": u["resource_ref"]})
        self.assertEqual(len(result["items"]), 1)
        bad = self.upload(package("bad-skill", "../escape.md"), "application/zip", True)
        self.c.admin(
            "/configs/imports", {"bundle_ref": bad["resource_ref"]}, expected=422
        )

    def test_04_independent_asr_and_idempotency(self):
        import struct

        data = (
            b"RIFF"
            + struct.pack("<I", 36 + 3200)
            + b"WAVEfmt "
            + struct.pack("<IHHIIHH", 16, 1, 1, 16000, 32000, 2, 16)
            + b"data"
            + struct.pack("<I", 3200)
            + bytes(3200)
        )
        u = self.upload(data, "audio/wav")
        body = {
            "task_type": "asr",
            "model_ref": "mock-asr",
            "input": {"resource_ref": u["resource_ref"]},
        }
        idem = str(uuid.uuid4())
        a = self.c.call("/api/v1/model-tasks", body, idem=idem, expected=200)[1]
        b = self.c.call("/api/v1/model-tasks", body, idem=idem, expected=200)[1]
        self.assertEqual(a["task_id"], b["task_id"])
        end = time.monotonic() + 10
        while a["status"] in ("queued", "running") and time.monotonic() < end:
            time.sleep(0.1)
            a = self.c.call("/api/v1/model-tasks/" + a["task_id"], expected=200)[1]
        self.assertEqual(a["status"], "completed")
        self.assertIn("transcript", a["result"])
        self.c.call(
            "/api/v1/model-tasks",
            {**body, "options": {"timestamps": True}},
            expected=422,
        )

    def test_05_persona_and_direct_prompt_are_in_the_actual_request(self):
        agent, _, _ = self.c.config(
            "agent",
            {
                "model": "mock",
                "persona": "PERSONA_MARKER",
                "instructions": "DIRECT_PROMPT_MARKER {{participants}}",
            },
        )
        run = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [{"sender_id": "member", "content": "direct config"}],
                }
            )
        )
        request = self.c.admin("/runs/" + run["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]
        wire = json.dumps(request)
        self.assertIn("PERSONA_MARKER", wire)
        self.assertIn("DIRECT_PROMPT_MARKER", wire)
        self.assertIn("member", wire)

    def test_06_business_wording_is_not_a_programmed_gate(self):
        model, _, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "script": [{"role": "assistant", "content": "还不能确认工单已创建。"}],
            },
        )
        agent, _, _ = self.c.config("agent", {"model": model})
        r = self.c.wait(self.c.run({"agent": agent, "messages": [{"content": "test"}]}))
        self.assertEqual(r["status"], "completed")
        self.assertEqual(r["reply"], "还不能确认工单已创建。")
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["tool_calls"], 0)

    def test_07_case_is_per_run_supplement(self):
        r = self.c.wait(
            self.c.run(
                {
                    "agent": "mock-agent",
                    "messages": [{"content": "case"}],
                    "context": {"case_id": "case-A"},
                }
            )
        )
        second = self.c.wait(
            self.c.run(
                {
                    "session_id": r["session_id"],
                    "messages": [{"sender_id": "bob", "content": "changed"}],
                    "context": {"case_id": "case-B"},
                }
            )
        )
        self.assertEqual(second["status"], "completed")
        session = self.c.admin("/sessions/" + r["session_id"])
        self.assertNotIn("case_id", session)
        for run, case in [(r, "case-A"), (second, "case-B")]:
            self.assertEqual(
                session["context"][run["run_id"]],
                {"context": {"case_id": case}, "source_run_id": run["run_id"]},
            )

    def test_08_published_versions_frozen_per_session(self):
        model, c, v = self.c.config(
            "model", {"provider": "mock", "script": [s.response("old version")]}
        )
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "test"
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
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "first"}]})
        )
        new = self.c.admin(
            "/configs/" + c["id"] + "/versions",
            {
                "version_key": "2.0",
                "document": {"provider": "mock", "script": [s.response("new version")]},
            },
        )
        valid = self.c.admin(f"/configs/{c['id']}/versions/{new['id']}/validate", {})
        self.c.admin(
            f"/configs/{c['id']}/versions/{new['id']}/publish",
            {"expected_version": new["version"], "validated_digest": valid["digest"]},
        )
        old = self.c.wait(
            self.c.run(
                {
                    "session_id": first["session_id"],
                    "messages": [{"content": "continue"}],
                }
            )
        )
        fresh = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "new"}]})
        )
        self.assertEqual(old["reply"], "old version")
        self.assertEqual(fresh["reply"], "new version")

    def test_09_history_compaction_retains_original_sources(self):
        agent = self.c.scripted(
            [s.response("summary test")],
            budget={
                "max_model_calls": 6,
                "max_tool_calls": 10,
                "max_input_chars": 10000,
            },
        )
        first = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "start"}]})
        )
        msgs = [
            {"sender_id": "alice", "content": f"entry {i}: " + "history details " * 40}
            for i in range(20)
        ]
        self.c.admin(
            "/sessions/" + first["session_id"] + "/messages", {"messages": msgs}
        )
        second = self.c.wait(
            self.c.run(
                {"session_id": first["session_id"], "messages": [{"content": "next"}]}
            )
        )
        self.assertEqual(second["status"], "completed")
        detail = self.c.admin("/runs/" + second["run_id"])
        summary = detail["snapshot"]["history_summary"]
        self.assertEqual(summary["strategy"], "extractive")
        self.assertTrue(summary["source_message_ids"])
        stored = self.c.admin("/sessions/" + first["session_id"] + "/messages")["items"]
        self.assertTrue(any((m["parts"] == msgs[0]["content"] for m in stored)))

    def test_10_invalid_config_secrets_and_tool_handler(self):
        for kind, doc in [
            (
                "model",
                {
                    "provider": "deepseek",
                    "model_id": "x",
                    "api_key": "should-not-store",
                },
            ),
            (
                "tool",
                {
                    "name": "invalid_builtin",
                    "description": "test",
                    "input_schema": {},
                    "effect": "read",
                    "execution_mode": "java",
                    "handler": "shell",
                },
            ),
        ]:
            c = self.c.admin(
                "/configs",
                {
                    "kind": kind,
                    "config_key": "bad-" + uuid.uuid4().hex[:10],
                    "name": "Invalid test",
                },
            )
            v = self.c.admin(
                "/configs/" + c["id"] + "/versions",
                {"version_key": "1", "document": doc},
                expected=422 if kind == "model" else 200,
            )
            if kind == "tool":
                self.assertFalse(
                    self.c.admin(f"/configs/{c['id']}/versions/{v['id']}/validate", {})[
                        "valid"
                    ]
                )

    def test_11_management_mutation_idempotency(self):
        app = self.c.admin(
            "/apps",
            {
                "app_key": "idem-" + uuid.uuid4().hex[:10],
                "name": "Idempotent management",
                "default_agent": "mock-agent",
                "allowed_agents": ["mock-agent"],
                "scopes": ["runs:read", "runs:write"],
            },
        )
        path = "/admin/v1/apps/" + app["id"] + "/api-keys"
        idem = str(uuid.uuid4())
        first = self.c.call(path, {}, admin=True, idem=idem, expected=200)[1]
        second = self.c.call(path, {}, admin=True, idem=idem, expected=200)[1]
        self.assertEqual(first["key_id"], second["key_id"])
        self.assertEqual(first["api_key"], second["api_key"])
        self.c.call(
            path, {"scopes": ["runs:read"]}, admin=True, idem=idem, expected=409
        )

    def test_12_cancelled_unknown_write_blocks_duplicate_and_reconciles(self):
        args = {
            "product_model": "X200",
            "symptom": "fault",
            "contact_phone": "13800000000",
            "service_address": "test",
        }
        agent = self.c.scripted(
            [s.tool("ticket_create", args), s.response("verified")],
            tools=["ticket.create"],
        )
        r = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "create"}]})
        )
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
                        "status": "unknown",
                        "output": {},
                    }
                ]
            },
            expected=202,
        )
        self.c.call(f"/api/v1/runs/{r['run_id']}/cancel", {}, expected=200)
        duplicate = self.c.wait(
            self.c.run(
                {
                    "session_id": r["session_id"],
                    "messages": [{"sender_id": "bob", "content": "try create again"}],
                    "context": {"case_id": "different"},
                    "execution_context": {"subject_id": "bob"},
                }
            )
        )
        self.assertEqual(duplicate["status"], "failed")
        self.assertEqual(duplicate["error"]["code"], "OPERATION_PENDING")
        action = self.c.admin("/runs/" + r["run_id"])["actions"][0]
        self.c.admin(
            "/actions/" + aid + "/reconcile",
            {
                "expected_action_version": action["version"],
                "status": "succeeded",
                "evidence": {"source": "verified test business query"},
                "output": {"ticket_id": "TEST-RECONCILED"},
            },
        )
        self.assertEqual(
            self.c.call("/api/v1/runs/" + r["run_id"], expected=200)[1]["status"],
            "cancelled",
        )

        new = self.c.wait(
            self.c.run(
                {
                    "session_id": r["session_id"],
                    "messages": [
                        {"sender_id": "bob", "content": "independent request"}
                    ],
                }
            )
        )
        self.assertEqual(new["status"], "needs_action", new)
        self.assertNotEqual(
            new["actions"][0]["idempotency_key"], claim["idempotency_key"]
        )
        self.c.call(f"/api/v1/runs/{new['run_id']}/cancel", {}, expected=200)

    def test_write_registration_blocks_concurrent_duplicates_only_while_pending(self):
        tool = self.c.config(
            "tool",
            {
                "name": "submit_request",
                "description": "test pending writes",
                "input_schema": {"type": "object"},
                "execution_mode": "caller",
                "effect": "write",
            },
        )[0]
        agent = self.c.scripted([s.tool("submit_request", {"x": 1})], tools=[tool])
        body = {"agent": agent, "messages": [{"content": "submit"}]}
        runs = [self.c.run(body) for _ in range(2)]
        results = {r["status"]: r for r in map(self.c.wait, runs)}
        self.assertEqual(set(results), {"needs_action", "failed"})
        self.assertEqual(results["failed"]["error"]["code"], "OPERATION_PENDING")
        self.assertFalse(
            self.c.admin("/runs/" + results["failed"]["run_id"])["actions"]
        )
        self.c.call(
            "/api/v1/runs/" + results["needs_action"]["run_id"] + "/cancel",
            {},
            expected=200,
        )
        new = self.c.wait(self.c.run(body))
        self.assertEqual(new["status"], "needs_action", new)
        self.c.call("/api/v1/runs/" + new["run_id"] + "/cancel", {}, expected=200)

    def test_write_batch_keeps_distinct_requests_claimable(self):
        tool = self.c.config(
            "tool",
            {
                "name": "submit_batch",
                "description": "test batch",
                "input_schema": {"type": "object"},
                "execution_mode": "caller",
                "effect": "write",
            },
        )[0]
        batch = {
            "role": "assistant",
            "tool_calls": [
                s.tool("submit_batch", {"x": x})["tool_calls"][0] for x in (1, 2, 1)
            ],
        }
        agent = self.c.scripted(
            [batch, s.response("done")],
            tools=[tool],
            budget={"max_same_action_retries": 1},
        )
        out = self.c.wait(
            self.c.run({"agent": agent, "messages": [{"content": "batch"}]})
        )
        self.assertEqual(out["status"], "needs_action", out)
        self.assertCountEqual([x["arguments"]["x"] for x in out["actions"]], [1, 2])
        path = "/api/v1/runs/" + out["run_id"]
        results = []
        for a in out["actions"]:
            claim = self.c.call(
                path + "/actions/" + a["action_id"] + "/claim", {}, expected=200
            )[1]
            self.assertEqual(claim["idempotency_key"], a["idempotency_key"])
            results.append(
                {
                    "action_id": a["action_id"],
                    "execution_token": claim["execution_token"],
                    "status": "succeeded",
                    "output": a["arguments"],
                }
            )
        final = self.c.wait(
            self.c.call(path + "/tool-results", {"results": results}, expected=202)[1]
        )
        self.assertEqual(final["status"], "completed", final)
        detail = self.c.admin("/runs/" + out["run_id"])
        self.assertEqual(len(detail["actions"]), 2)
        self.assertEqual(
            detail["checkpoint"]["tool_results"][0]["error"]["code"],
            "OPERATION_PENDING",
        )

    def test_13_fork_never_inherits_write_permission(self):
        original = self.c.wait(
            self.c.run(
                {"agent": "mock-agent", "messages": [{"content": "fork source"}]}
            )
        )
        args = {
            "product_model": "X200",
            "symptom": "fault",
            "contact_phone": "13800000000",
            "service_address": "test",
        }
        agent = self.c.scripted(
            [s.tool("ticket_create", args)], tools=["ticket.create"]
        )
        fork = self.c.admin(
            "/sessions/" + original["session_id"] + "/fork", {"agent": agent}
        )
        r = self.c.wait(
            self.c.run(
                {
                    "session_id": fork["session_id"],
                    "messages": [{"content": "attempt write"}],
                }
            )
        )
        self.assertEqual(r["status"], "failed")
        self.assertEqual(r["error"]["code"], "FORK_WRITE_DENIED")
        self.assertEqual(self.c.admin("/runs/" + r["run_id"])["actions"], [])

    def test_14_cancel_inflight_model_preserves_attempt_audit(self):
        agent = self.c.scripted([s.response("late model reply")], delay=1500)
        r = self.c.run(
            {"agent": agent, "messages": [{"content": "cancel model in flight"}]}
        )
        end = time.monotonic() + 10
        while (
            self.c.admin("/runs/" + r["run_id"])["model_calls"] == 0
            and time.monotonic() < end
        ):
            time.sleep(0.05)
        self.c.call("/api/v1/runs/" + r["run_id"] + "/cancel", {}, expected=200)
        time.sleep(1.7)
        out = self.c.call("/api/v1/runs/" + r["run_id"], expected=200)[1]
        rounds = self.c.admin("/runs/" + r["run_id"] + "/rounds")["items"]
        self.assertEqual(out["status"], "cancelled")
        self.assertNotIn("reply", out)
        self.assertEqual(len(rounds), 1)
        self.assertEqual(rounds[0]["status"], "unknown")

    def test_15_background_result_without_reply(self):
        output = {
            "role": "assistant",
            "tool_calls": [
                {
                    "id": "background",
                    "type": "function",
                    "function": {
                        "name": "respond",
                        "arguments": json.dumps(
                            {"status": "completed", "result": {"background": True}}
                        ),
                    },
                }
            ],
        }
        model, _, _ = self.c.config("model", {"provider": "mock", "script": [output]})
        agent, _, _ = self.c.config(
            "agent",
            {
                "instructions": "返回后台结构化结果"
                + "\n{{participants}}\n{{current_messages}}\n{{context}}\n{{tool_evidence}}\n{{prior_results}}",
                "model": model,
                "output_format": "json",
                "builtin_tools": [
                    "respond",
                    "read_session_history",
                    "read_run_result",
                    "read_tool_result",
                ],
            },
        )
        r = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [{"content": "produce background result only"}],
                }
            )
        )
        self.assertEqual(r["status"], "completed")
        self.assertEqual(r["result"], {"background": True})
        self.assertNotIn("reply", r)
        self.assertNotIn("reply_id", r)

    def test_16_precreate_empty_session_is_idempotent_and_does_not_infer(self):
        path = "/admin/v1/sessions"
        body = {"agent": "mock-agent"}
        idem = str(uuid.uuid4())
        a = self.c.call(path, body, admin=True, idem=idem, expected=200)[1]
        b = self.c.call(path, body, admin=True, idem=idem, expected=200)[1]
        self.assertEqual(a["session_id"], b["session_id"])
        self.assertFalse(a["inference_triggered"])
        self.assertEqual(
            self.c.admin("/sessions/" + a["session_id"] + "/runs")["items"], []
        )
        r = self.c.wait(
            self.c.run(
                {
                    "session_id": a["session_id"],
                    "messages": [{"content": "first real input"}],
                }
            )
        )
        self.assertEqual(r["status"], "completed")

    def test_17_registered_media_checks_ownership_digest_and_id(self):
        import hashlib

        root = Path(__file__).resolve().parent.parent
        folder = root / ".run/media-registry"
        folder.mkdir(exist_ok=True)
        external = "registry-" + uuid.uuid4().hex[:12]
        data = b"Trusted registry fixture"
        manifest = {
            "app_id": "app_bootstrap",
            "filename": "registered.txt",
            "mime_type": "text/plain",
            "size_bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }
        (folder / (external + ".bin")).write_bytes(data)
        (folder / (external + ".json")).write_text(json.dumps(manifest))
        body = {"provider": "local-registry", "resource_id": external}
        idem = str(uuid.uuid4())
        first = self.c.call(
            "/api/v1/media/registrations", body, idem=idem, expected=200
        )[1]
        same = self.c.call(
            "/api/v1/media/registrations", body, idem=idem, expected=200
        )[1]
        self.assertEqual(first["id"], same["id"])
        self.assertEqual(first["origin"]["resource_id"], external)
        self.assertEqual(first["status"], "ready")
        manifest["app_id"] = "different-app"
        (folder / (external + ".json")).write_text(json.dumps(manifest))
        self.c.call("/api/v1/media/registrations", body, expected=404)
        manifest["app_id"] = "app_bootstrap"
        manifest["sha256"] = "0" * 64
        (folder / (external + ".json")).write_text(json.dumps(manifest))
        self.c.call("/api/v1/media/registrations", body, expected=422)
        self.c.call(
            "/api/v1/media/registrations",
            {"provider": "local-registry", "resource_id": "../secret"},
            expected=400,
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
