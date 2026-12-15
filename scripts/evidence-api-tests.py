"""Tool evidence: real persisted actions, exact readback, input horizon and bounded context."""

from pathlib import Path
from importlib.machinery import SourceFileLoader
import hashlib, json, subprocess, unittest, uuid

s = SourceFileLoader(
    "evidence_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()


def uid():
    return "it-" + uuid.uuid4().hex[:24]


def sqljson(value):
    return (
        "CONVERT(0x"
        + json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode().hex()
        + " USING utf8mb4)"
    )


def sql(statement):
    return subprocess.check_output(
        [
            str(s.ROOT / "scripts/docker.sh"),
            "exec",
            "-i",
            "iris-dev-mysql",
            "sh",
            "-c",
            "MYSQL_PWD=iris_dev mysql -N -B -uiris iris",
        ],
        input=statement,
        text=True,
        stderr=subprocess.DEVNULL,
    )


class EvidenceAPI(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def session(self, script):
        agent = self.c.scripted(
            script, budget={"max_model_calls": 12, "max_tool_calls": 16}
        )
        return self.c.admin("/sessions", {"agent": agent})["session_id"]

    def seed(
        self,
        sid,
        aid=None,
        seq=1,
        status="succeeded",
        result=None,
        error=None,
        args=None,
    ):
        aid = aid or uid()
        rid = uid()
        args = args or {"query": "original query"}
        result = {"answer": "original evidence"} if result is None else result
        sql(
            f"INSERT INTO iris_run(id,session_id,run_seq,input_message_ids_json,input_context_json,budget_json,status,expires_at) VALUES('{rid}','{sid}',{seq},'[]','{{}}','{{}}','completed','2099-01-01'); INSERT INTO iris_action(id,session_id,run_id,tool_version_id,tool_id,provider_tool_call_id,execution_mode,effect,arguments_json,arguments_hash,status,result_json,error_json) VALUES('{aid}','{sid}','{rid}','ver-evidence-fixture','source.lookup','{uid()}','java','read',{sqljson(args)},'{hashlib.sha256(json.dumps(args).encode()).hexdigest()}','{status}',{sqljson(result)},{sqljson(error)}); UPDATE iris_session SET next_run_seq=2,version=version+1 WHERE id='{sid}';"
        )
        return (aid, rid)

    def execute(self, sid):
        out = self.c.wait(
            self.c.run(
                {
                    "session_id": sid,
                    "messages": [
                        {
                            "sender_id": "member",
                            "content": "Continue from source evidence",
                        }
                    ],
                }
            )
        )
        self.assertEqual(out["status"], "completed", out)
        return self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]

    def outputs(self, rounds):
        return [
            json.loads(m["content"])
            for m in rounds[-1]["request_snapshot"]["messages"]
            if m["role"] == "tool"
        ]

    def context(self, rounds):
        for message in rounds[0]["request_snapshot"]["messages"]:
            if message["role"] == "user" and '"tool_evidence"' in message.get(
                "content", ""
            ):
                return json.loads(message["content"])
        self.fail("No tool evidence in actual provider input")

    def test_original_result_and_pointer_read_never_reexecute(self):
        aid = uid()
        sid = self.session(
            [
                s.tool(
                    "read_tool_result",
                    {"action_id": aid, "path": "/result/documents/0/content"},
                ),
                s.response("read complete"),
            ]
        )
        self.seed(
            sid,
            aid,
            result={
                "documents": [{"content": "唯一原始内容", "search_source": "source-7"}]
            },
            args={"model": "X300", "query": "power"},
        )
        before = sql(f"SELECT COUNT(*) FROM iris_action WHERE session_id='{sid}';")
        rounds = self.execute(sid)
        self.assertEqual(
            before, sql(f"SELECT COUNT(*) FROM iris_action WHERE session_id='{sid}';")
        )
        evidence = self.context(rounds)["tool_evidence"]
        entry = evidence["entries"][0]
        self.assertEqual(entry["action_id"], aid)
        self.assertEqual(entry["tool_version_id"], "ver-evidence-fixture")
        self.assertEqual(entry["read_ref"], {"action_id": aid, "path": "/result"})
        output = self.outputs(rounds)[0]
        self.assertEqual(output["data"], "唯一原始内容")
        self.assertEqual(output["source"]["status"], "succeeded")
        self.assertEqual(output["source"]["action_id"], aid)

    def test_other_session_and_future_run_are_unreadable(self):
        own, foreign, future = (uid(), uid(), uid())
        sid = self.session(
            [
                s.tool("read_tool_result", {"action_id": foreign}),
                s.tool("read_tool_result", {"action_id": future}),
                s.response("scope checked"),
            ]
        )
        other = self.session([s.response()])
        self.seed(sid, own)
        self.seed(other, foreign, result={"private": "foreign secret"})
        self.seed(sid, future, seq=3, result={"private": "future secret"})
        rounds = self.execute(sid)
        wire = json.dumps(rounds, ensure_ascii=False)
        self.assertNotIn("foreign secret", wire)
        self.assertNotIn("future secret", wire)
        self.assertEqual(
            [e["action_id"] for e in self.context(rounds)["tool_evidence"]["entries"]],
            [own],
        )
        self.assertEqual(
            [o["error"]["code"] for o in self.outputs(rounds)],
            ["TOOL_EVIDENCE_NOT_FOUND"] * 2,
        )

    def test_failed_and_unknown_status_are_preserved(self):
        a, b = (uid(), uid())
        sid = self.session(
            [
                s.tool("read_tool_result", {"action_id": a}),
                s.tool("read_tool_result", {"action_id": b}),
                s.response(),
            ]
        )
        self.seed(
            sid, a, status="failed", result=None, error={"code": "UPSTREAM_REJECTED"}
        )
        self.seed(sid, b, seq=0, status="unknown", error={"code": "TIMEOUT"})
        rounds = self.execute(sid)
        entries = self.context(rounds)["tool_evidence"]["entries"]
        self.assertEqual({e["status"] for e in entries}, {"failed", "unknown"})
        self.assertTrue(all(("error" in e for e in entries)))
        self.assertEqual(
            [o["source"]["status"] for o in self.outputs(rounds)], ["failed", "unknown"]
        )
        self.assertEqual(
            self.outputs(rounds)[0]["data"]["error"]["code"], "UPSTREAM_REJECTED"
        )

    def test_large_record_requires_precise_read_and_index_is_bounded(self):
        aid = uid()
        sid = self.session(
            [
                s.tool("read_tool_result", {"action_id": aid}),
                s.tool("read_tool_result", {"action_id": aid, "path": "/result/value"}),
                s.response(),
            ]
        )
        self.seed(sid, aid, result={"blob": "大" * 20000, "value": "exact field"})
        rounds = self.execute(sid)
        entry = self.context(rounds)["tool_evidence"]["entries"][0]
        self.assertTrue(entry["result"]["truncated"])
        self.assertEqual(
            entry["result"]["chars"],
            len(
                json.dumps(
                    {"blob": "大" * 20000, "value": "exact field"},
                    ensure_ascii=False,
                    separators=(",", ":"),
                )
            ),
        )
        self.assertEqual(len(entry["result"]["sha256"]), 64)
        self.assertEqual(
            self.outputs(rounds)[0]["error"]["code"], "TOOL_EVIDENCE_READ_LIMIT"
        )
        self.assertEqual(self.outputs(rounds)[1]["data"], "exact field")

    def test_index_limit_reports_omitted_records_without_silent_loss(self):
        sid = self.session([s.response()])
        for n in range(25):
            self.seed(sid, seq=-n)
        index = self.context(self.execute(sid))["tool_evidence"]
        self.assertEqual(index["total"], 25)
        self.assertLessEqual(len(index["entries"]), 20)
        self.assertEqual(index["omitted"], 25 - len(index["entries"]))
        self.assertLessEqual(
            len(json.dumps(index, ensure_ascii=False, separators=(",", ":"))),
            index["selection"]["max_index_chars"],
        )

    def test_invalid_or_missing_pointer_is_feedback_not_invented_data(self):
        aid = uid()
        sid = self.session(
            [
                s.tool("read_tool_result", {"action_id": aid, "path": "wrong"}),
                s.tool(
                    "read_tool_result", {"action_id": aid, "path": "/result/missing"}
                ),
                s.response(),
            ]
        )
        self.seed(sid, aid)
        self.assertEqual(
            [o["error"]["code"] for o in self.outputs(self.execute(sid))],
            ["INVALID_EVIDENCE_PATH", "TOOL_EVIDENCE_PATH_NOT_FOUND"],
        )

    def test_preview_and_minimal_agent_have_explicit_capabilities(self):
        rich = self.c.admin(
            "/config-previews/agent",
            {
                "document": {
                    "model": "mock",
                    "builtin_tools": [
                        "read_session_history",
                        "read_run_result",
                        "read_tool_result",
                    ],
                    "instructions": "\n{{tool_evidence}}\n{{prior_results}}",
                }
            },
        )
        plain = self.c.admin("/config-previews/agent", {"document": {"model": "mock"}})
        self.assertIn(
            "read_tool_result",
            {t["function"]["name"] for t in rich["request_preview"]["tools"]},
        )
        self.assertEqual(plain["request_preview"]["tools"], [])
        self.assertIn("tool_evidence", json.dumps(rich["request_preview"]["messages"]))
        self.assertNotIn(
            "tool_evidence", json.dumps(plain["request_preview"]["messages"])
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
