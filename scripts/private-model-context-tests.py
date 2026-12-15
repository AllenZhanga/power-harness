#!/usr/bin/env python3
"""TLS OpenAI contract and trusted-context integration against real MySQL/Redis/Docker."""

from importlib.machinery import SourceFileLoader
from pathlib import Path
from urllib.request import Request, urlopen
import base64, hashlib, json, subprocess, time, unittest, uuid

s = SourceFileLoader(
    "private_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()
BASE = "https://iris-tool-fixture:8443/v1"


def fixture(path):
    code = "import ssl,urllib.request,sys; print(urllib.request.urlopen('https://iris-tool-fixture:8443'+sys.argv[1],context=ssl.create_default_context(cafile='/fixture/cert.pem')).read().decode())"
    return json.loads(
        subprocess.check_output(
            [
                str(s.ROOT / "scripts/docker.sh"),
                "exec",
                "iris-tool-fixture",
                "python",
                "-c",
                code,
                path,
            ],
            text=True,
        )
    )


def digest(value):
    return hashlib.sha256(
        json.dumps(
            value, sort_keys=True, ensure_ascii=False, separators=(",", ":")
        ).encode()
    ).hexdigest()


class PrivateModelAndContext(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = s.Client()
        cls.c.login()

    def model(self, name="fixture-default", **fields):
        return self.c.config(
            "model",
            dict(provider="openai-compatible", model_id=name, base_url=BASE, **fields),
        )[0]

    def agent(self, name="fixture-default", model_fields=None, **fields):
        return self.c.config(
            "agent", dict(model=self.model(name, **(model_fields or {})), **fields)
        )[0]

    def execute(self, agent, context=None, session_id=None, execution_context=None):
        body = {
            "messages": [
                {"sender_id": "alice", "content": "private-" + uuid.uuid4().hex}
            ]
        }
        body["session_id" if session_id else "agent"] = session_id or agent
        if context is not None:
            body["context"] = context
        if execution_context is not None:
            body["execution_context"] = execution_context
        return self.c.wait(self.c.run(body))

    def tool(self, mode="http", effect="read"):
        return self.c.config(
            "tool",
            dict(
                name="inspect_" + mode + "_context",
                description="Isolated execution-context check",
                execution_mode=mode,
                effect=effect,
                input_schema={"type": "object"},
                **(
                    {"url": "https://iris-tool-fixture:8443/inspect-context"}
                    if mode == "http"
                    else {"handler": "demo.ticket"} if mode == "java" else {}
                )
            ),
        )[0]

    def action(self, out):
        return self.c.admin("/runs/" + out["run_id"])["actions"][0]

    def stream(self, out):
        with urlopen(
            Request(
                s.BASE + "/api/v1/runs/" + out["run_id"] + "/stream",
                headers={"Authorization": "Bearer " + self.c.key},
            ),
            timeout=25,
        ) as response:
            return response.read().decode()

    def upload(self, data, mime):
        upload = self.c.call(
            "/api/v1/media/uploads",
            {"filename": "fixture", "mime_type": mime, "size_bytes": len(data)},
            expected=200,
        )[1]
        self.c.call(
            "/api/v1/media/uploads/" + upload["upload_id"] + "/content",
            method="PUT",
            raw=data,
            expected=200,
        )
        self.c.call(
            "/api/v1/media/uploads/" + upload["upload_id"] + "/complete",
            {},
            expected=200,
        )
        return upload["resource_ref"]

    def test_01_private_nonstream_vendor_parameters_and_optional_auth(self):
        agent = self.agent(
            model_fields={
                "streaming": False,
                "token_limit_field": "max_completion_tokens",
                "request_options": {
                    "temperature": 0.2,
                    "chat_template_kwargs": {"enable_thinking": False},
                },
            }
        )
        out = self.execute(agent)
        self.assertEqual(out["status"], "completed", out)
        request = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"][0][
            "request_snapshot"
        ]
        wire = next(
            x
            for x in reversed(fixture("/model-requests")["items"])
            if x["body"]["messages"][-1]["content"]
            == request["messages"][-1]["content"]
        )
        self.assertFalse(wire["has_authorization"])
        self.assertFalse(wire["body"]["stream"])
        self.assertNotIn("thinking", wire["body"])
        self.assertNotIn("stream_options", wire["body"])
        self.assertEqual(wire["body"]["temperature"], 0.2)
        self.assertEqual(
            wire["body"]["max_completion_tokens"],
            request["parameters"]["max_completion_tokens"],
        )

    def test_02_private_stream_arrives_before_completion(self):
        agent = self.agent()
        out = self.c.run(
            {"agent": agent, "messages": [{"content": "stream " + uuid.uuid4().hex}]}
        )
        received = []
        start = time.monotonic()
        with urlopen(
            Request(
                s.BASE + "/api/v1/runs/" + out["run_id"] + "/stream",
                headers={"Authorization": "Bearer " + self.c.key},
            ),
            timeout=25,
        ) as response:
            for line in response:
                line = line.decode().strip()
                if line.startswith("event:"):
                    received.append(
                        (line.split(":", 1)[1].strip(), time.monotonic() - start)
                    )
        first = next(t for event, t in received if event == "reply.delta")
        last = next(t for event, t in received if event == "run.completed")
        self.assertLess(first, last - 0.05)

    def test_03_json_protocol_and_prompt_only_modes(self):
        for mode in ["json_object", "prompt"]:
            with self.subTest(mode=mode):
                agent = self.agent(
                    "fixture-json-prompt",
                    model_fields={"json_mode": mode},
                    output_format="json",
                )
                out = self.execute(agent)
                self.assertEqual(out.get("result"), {"verified": True}, out)
                self.assertNotIn("reply", out)
                self.assertNotIn("reply.delta", self.stream(out))
                body = fixture("/model-requests")["items"][-1]["body"]
                self.assertEqual("response_format" in body, mode == "json_object")

    def test_04_http_context_is_separate_frozen_and_not_in_model_requests(self):
        tool = self.tool()
        agent = self.agent("fixture-tools", tools=[tool])
        attrs = {
            "subject_id": "平台用户甲",
            "scope_ref": "SCOPE_PRIVATE_" + uuid.uuid4().hex,
        }
        out = self.execute(agent, execution_context=attrs)
        self.assertEqual(out["status"], "completed", out)
        action = self.action(out)
        envelope = action["execution_context"]
        self.assertEqual(envelope["attributes"], attrs)
        self.assertEqual(envelope["run_id"], out["run_id"])
        self.assertEqual(envelope["action_id"], action["id"])
        self.assertEqual(envelope["sender_ids"], ["alice"])
        self.assertNotEqual(envelope["app_id"], "model-spoof")
        received = next(
            v["context"]
            for v in fixture("/tool-contexts")["items"]
            if v["context"]["action_id"] == action["id"]
        )
        self.assertEqual(received, envelope)
        self.assertEqual(action["result"]["context_sha256"], digest(envelope))
        self.assertEqual(
            action["arguments"]["execution_context"]["app_id"], "model-spoof"
        )
        rounds = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]
        self.assertNotIn(attrs["scope_ref"], json.dumps(rounds, ensure_ascii=False))

    def test_05_java_receives_same_context_record(self):
        tool = self.tool("java", "write")
        agent = self.agent("fixture-tools", tools=[tool])
        out = self.execute(agent, execution_context={"scope_ref": "java-scope"})
        self.assertEqual(out["status"], "completed", out)
        action = self.action(out)
        self.assertEqual(
            action["result"]["execution_context_sha256"],
            digest(action["execution_context"]),
        )
        self.assertTrue(action["result"]["ticket_id"].startswith("TEST-JAVA-"))

    def test_06_caller_claim_preserves_original_attestation_on_retries(self):
        tool = self.tool("caller")
        agent = self.agent("fixture-tools", tools=[tool])
        out = self.execute(agent, execution_context={"subject_id": "caller-user"})
        self.assertEqual(out["status"], "needs_action", out)
        action = self.action(out)
        path = "/api/v1/runs/" + out["run_id"] + "/actions/" + action["id"] + "/claim"
        idem = uuid.uuid4().hex
        first = self.c.call(path, {}, idem=idem, expected=200)[1]
        second = self.c.call(path, {}, idem=idem, expected=200)[1]
        self.assertEqual(first, second)
        self.assertEqual(first["execution_context"], action["execution_context"])
        self.c.call(
            "/api/v1/runs/" + out["run_id"] + "/tool-results",
            {
                "results": [
                    {
                        "action_id": action["id"],
                        "execution_token": first["execution_token"],
                        "status": "succeeded",
                        "output": {"received": True},
                    }
                ]
            },
            expected=202,
        )
        final = self.c.wait(
            self.c.call("/api/v1/runs/" + out["run_id"], expected=200)[1]
        )
        self.assertEqual(final["status"], "completed", final)
        self.assertEqual(
            self.action(final)["execution_context"], action["execution_context"]
        )

        # Simulate a historical action with no attestation. A remembered claim must not
        # bypass the same invariant as a fresh claim; restore this test row afterward.
        def set_context(expression):
            subprocess.run(
                [
                    str(s.ROOT / "scripts/docker.sh"),
                    "exec",
                    "-i",
                    "iris-dev-mysql",
                    "sh",
                    "-c",
                    "MYSQL_PWD=iris_dev mysql -uiris iris",
                ],
                input="UPDATE iris_action SET execution_context_json="
                + expression
                + " WHERE id='"
                + action["id"]
                + "';",
                text=True,
                check=True,
                stdout=subprocess.DEVNULL,
            )

        try:
            set_context("NULL")
            for claim_key in [idem, uuid.uuid4().hex]:
                status, rejected = self.c.call(path, {}, idem=claim_key)
                self.assertEqual(status, 409)
                self.assertEqual(rejected["error"]["code"], "EXECUTION_CONTEXT_MISSING")
                self.assertNotIn("execution_token", rejected)
        finally:
            frozen = (
                json.dumps(action["execution_context"], ensure_ascii=False)
                .encode()
                .hex()
            )
            set_context("CONVERT(0x" + frozen + " USING utf8mb4)")

    def test_07_omitted_context_does_not_reuse_prior_authority(self):
        tool = self.tool()
        agent = self.agent("fixture-tools", tools=[tool])
        first = self.execute(agent, execution_context={"scope_ref": "first-only"})
        second = self.execute(agent, session_id=first["session_id"])
        self.assertEqual(second["status"], "completed", second)
        self.assertEqual(self.action(second)["execution_context"]["attributes"], {})

    def test_08_invalid_execution_context_and_changed_idempotent_input_are_rejected(
        self,
    ):
        for value in [
            None,
            [],
            {"app_id": "spoof"},
            {"attributes": {}},
            {"nested": {"access_token": "do-not-store"}},
            {"oversized": "字" * 800},
        ]:
            with self.subTest(value_type=type(value).__name__):
                self.c.call(
                    "/api/v1/runs",
                    {
                        "agent": "mock-agent",
                        "messages": [{"content": "invalid"}],
                        "execution_context": value,
                    },
                    expected=400,
                )
        idem = uuid.uuid4().hex
        body = {
            "agent": "mock-agent",
            "messages": [
                {
                    "content": "identity input",
                    "client_message_id": "ctx-" + uuid.uuid4().hex,
                }
            ],
            "execution_context": {"scope_ref": "a"},
        }
        accepted = self.c.run(body, idem)
        body["execution_context"]["scope_ref"] = "b"
        self.c.call("/api/v1/runs", body, idem=idem, expected=409)
        body["session_id"] = accepted["session_id"]
        del body["agent"]
        self.c.call("/api/v1/runs", body, expected=409)
        self.c.admin(
            "/config-previews/agent",
            {"document": {"model": "mock", "instructions": "{{execution_context}}"}},
            expected=422,
        )

    def test_09_completed_write_cannot_reuse_result_under_changed_scope(self):
        tool = self.tool("java", "write")
        agent = self.agent("fixture-tools", tools=[tool])
        first = self.execute(agent, execution_context={"scope_ref": "first"})
        self.assertEqual(first["status"], "completed", first)
        second = self.execute(
            agent,
            session_id=first["session_id"],
            execution_context={"scope_ref": "second"},
        )
        self.assertEqual(second["status"], "completed", second)
        old, new = self.action(first), self.action(second)
        self.assertEqual(old["arguments"], new["arguments"])
        self.assertNotEqual(old["id"], new["id"])
        self.assertNotEqual(old["result"]["ticket_id"], new["result"]["ticket_id"])
        for action, scope in [(old, "first"), (new, "second")]:
            ctx = action["execution_context"]
            self.assertEqual(ctx["attributes"]["scope_ref"], scope)
            self.assertEqual(ctx["idempotency_key"], action["id"])
            self.assertEqual(action["result"]["execution_context_sha256"], digest(ctx))

    def test_10_private_guardrail_uses_same_factory_and_never_reads_attestation(self):
        review = self.model("fixture-review")
        for name, allowed in [("fixture-default", True), ("fixture-block", False)]:
            with self.subTest(model=name):
                agent = self.agent(
                    name,
                    guardrail={
                        "enabled": True,
                        "model": review,
                        "instructions": "Review candidate via review_reply.",
                    },
                )
                marker = "HIDDEN_EXECUTION_" + uuid.uuid4().hex
                out = self.execute(agent, execution_context={"scope_ref": marker})
                self.assertEqual(
                    out["status"], "completed" if allowed else "failed", out
                )
                if not allowed:
                    self.assertEqual(out["error"]["code"], "OUTPUT_BLOCKED")
                    self.assertNotIn("reply", out)
                rounds = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]
                self.assertEqual(
                    [r["call_type"] for r in rounds], ["chat", "guardrail"]
                )
                self.assertFalse(rounds[-1]["request_snapshot"]["parameters"]["stream"])
                self.assertNotIn(marker, json.dumps(rounds))
                self.assertNotIn("reply.delta", self.stream(out))

    def test_11_unapproved_endpoints_and_reserved_options_fail_validation(self):
        for fields in [
            {"base_url": "https://unapproved.example/v1"},
            {"base_url": BASE + "?key=x"},
            {"request_options": {"messages": []}},
            {"token_limit_field": "unbounded"},
            {"streaming": "yes"},
        ]:
            with self.subTest(fields=fields):
                cfg = self.c.admin(
                    "/configs",
                    {
                        "kind": "model",
                        "config_key": "it-" + uuid.uuid4().hex[:12],
                        "name": "Invalid private model",
                    },
                )
                document = dict(
                    provider="openai-compatible",
                    base_url=BASE,
                    model_id="fixture-default",
                )
                document.update(fields)
                v = self.c.admin(
                    "/configs/" + cfg["id"] + "/versions",
                    {"version_key": "1", "document": document},
                )
                validation = self.c.admin(
                    "/configs/" + cfg["id"] + "/versions/" + v["id"] + "/validate", {}
                )
                self.assertFalse(validation["valid"])

    def test_12_raw_video_has_explicit_rejection(self):
        out = self.c.call(
            "/api/v1/runs",
            {
                "agent": "mock-agent",
                "messages": [
                    {"content": [{"type": "video", "resource_ref": "unused"}]}
                ],
            },
            expected=422,
        )[1]
        self.assertEqual(out["error"]["code"], "UNSUPPORTED_VIDEO")
        out = self.c.call(
            "/api/v1/media/uploads",
            {"mime_type": "video/mp4", "size_bytes": 32},
            expected=422,
        )[1]
        self.assertEqual(out["error"]["code"], "UNSUPPORTED_VIDEO")

    def test_13_provider_errors_and_truncation_do_not_deliver_partial_output(self):
        for name, streaming in [
            ("fixture-error", False),
            ("fixture-truncated", False),
            ("fixture-truncated", True),
        ]:
            with self.subTest(name=name, streaming=streaming):
                out = self.execute(
                    self.agent(name, model_fields={"streaming": streaming})
                )
                self.assertEqual(out["status"], "failed", out)
                self.assertNotIn("reply", out)
                self.assertNotIn("PRIVATE_MODEL_ERROR_SHOULD_NOT_LEAK", json.dumps(out))

    def test_14_private_image_input_reaches_provider_without_media_bytes_in_trace(self):
        data = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aL1kAAAAASUVORK5CYII="
        )
        ref = self.upload(data, "image/png")
        agent = self.agent("fixture-image", model_fields={"vision": True})
        out = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [
                        {
                            "content": [
                                {"type": "text", "text": "inspect image"},
                                {"type": "image", "resource_ref": ref},
                            ]
                        }
                    ],
                }
            )
        )
        self.assertEqual(out["status"], "completed", out)
        wire = fixture("/model-requests")["items"][-1]["body"]
        self.assertIn("data:image/png;base64,", json.dumps(wire))
        trace = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]
        self.assertNotIn("data:image/png;base64,", json.dumps(trace))

    def test_15_private_file_asr_runs_within_the_same_model_endpoint_policy(self):
        import io, wave

        buffer = io.BytesIO()
        with wave.open(buffer, "wb") as f:
            f.setnchannels(1)
            f.setsampwidth(2)
            f.setframerate(16000)
            f.writeframes(b"\x00\x00" * 1600)
        ref = self.upload(buffer.getvalue(), "audio/wav")
        model = self.c.config(
            "model",
            {
                "provider": "openai-compatible-asr",
                "base_url": BASE,
                "model_id": "private-asr",
                "request_options": {"language": "zh"},
            },
        )[0]
        agent = self.c.config("agent", {"model": self.model(), "asr_model": model})[0]
        out = self.c.wait(
            self.c.run(
                {
                    "agent": agent,
                    "messages": [{"content": [{"type": "audio", "resource_ref": ref}]}],
                }
            )
        )
        self.assertEqual(out["status"], "completed", out)
        rows = self.c.admin("/runs/" + out["run_id"] + "/rounds")["items"]
        self.assertIn("私有语音转写验收", json.dumps(rows, ensure_ascii=False))
        self.assertTrue(any(r["call_type"] == "asr" for r in rows))

    def test_16_changed_scope_cannot_bypass_unknown_write_barrier(self):
        tool = self.tool("caller", "write")
        agent = self.agent("fixture-tools", tools=[tool])
        case = "scope-barrier-" + uuid.uuid4().hex
        first = self.execute(
            agent, context={"case_id": case}, execution_context={"scope_ref": "first"}
        )
        self.assertEqual(first["status"], "needs_action", first)
        action = self.action(first)
        claim = self.c.call(
            "/api/v1/runs/" + first["run_id"] + "/actions/" + action["id"] + "/claim",
            {},
            expected=200,
        )[1]
        self.c.call(
            "/api/v1/runs/" + first["run_id"] + "/tool-results",
            {
                "results": [
                    {
                        "action_id": action["id"],
                        "execution_token": claim["execution_token"],
                        "status": "unknown",
                        "output": {"reason": "test unknown"},
                    }
                ]
            },
            expected=202,
        )
        second = self.execute(
            agent,
            context={"case_id": case + "-other"},
            execution_context={"scope_ref": "second"},
        )
        self.assertEqual(second["status"], "failed", second)
        self.assertEqual(second["error"]["code"], "OPERATION_PENDING")
        self.assertEqual(self.action(first)["status"], "unknown")


if __name__ == "__main__":
    unittest.main(verbosity=2)
