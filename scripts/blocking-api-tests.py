#!/usr/bin/env python3
"""Focused HTTP wait checks against Docker/MySQL/Redis, with controlled model latency."""

from importlib.machinery import SourceFileLoader
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import json
import time
import unittest
import uuid

s = SourceFileLoader(
    "blocking_smoke", str(Path(__file__).with_name("api-smoke.py"))
).load_module()
report = []


class BlockingAPI(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        (s.ROOT / ".run/blocking").mkdir(parents=True, exist_ok=True)
        cls.c = s.Client()
        cls.c.login()
        cls.config_ids = []

    @classmethod
    def tearDownClass(cls):
        for config_id in reversed(cls.config_ids):
            config = cls.c.admin("/configs/" + config_id)
            cls.c.admin(
                "/configs/" + config_id,
                {"expected_version": config["version"], "status": "inactive"},
                method="PATCH",
            )

    def slow_agent(self, delay):
        model, config, _ = self.c.config(
            "model",
            {
                "provider": "mock",
                "model_id": "blocking-test",
                "delay_ms": delay,
                "script": [
                    {"role": "assistant", "content": "blocking check completed"}
                ],
            },
        )
        self.config_ids.append(config["id"])
        agent, config, _ = self.c.config("agent", {"model": model})
        self.config_ids.append(config["id"])
        return agent

    def submit(self, body, idem, prefer=None):
        headers = {
            "Authorization": "Bearer " + self.c.key,
            "Content-Type": "application/json",
            "Idempotency-Key": idem,
        }
        if prefer is not None:
            headers["Prefer"] = prefer
        request = Request(
            s.BASE + "/api/v1/runs", data=json.dumps(body).encode(), headers=headers
        )
        started = time.monotonic()
        try:
            response = urlopen(request, timeout=15)
        except HTTPError as error:
            response = error
        with response:
            result = json.loads(response.read())
            return (
                response.status,
                result,
                response.headers.get("Location"),
                time.monotonic() - started,
            )

    def record(self, name, out, **evidence):
        report.append(
            {"name": name, "passed": True, "run_id": out["run_id"], **evidence}
        )
        (s.ROOT / ".run/blocking/api-report.json").write_text(
            json.dumps(report, indent=2)
        )

    def test_01_default_wait_returns_a_result_after_the_old_2_5_second_limit(self):
        body = {
            "agent": self.slow_agent(3200),
            "messages": [{"content": "default wait"}],
        }
        status, out, location, elapsed = self.submit(body, uuid.uuid4().hex)
        self.assertEqual(status, 200)
        self.assertEqual(out["status"], "completed")
        self.assertEqual(out["reply"], "blocking check completed")
        self.assertGreaterEqual(elapsed, 3.2)
        self.assertEqual(location, "/api/v1/runs/" + out["run_id"])
        self.assertEqual(self.c.admin("/runs/" + out["run_id"])["model_calls"], 1)
        self.record("default_blocking", out, seconds=round(elapsed, 3))

    def test_02_timeout_retry_and_sse_continue_the_same_single_execution(self):
        body = {
            "agent": self.slow_agent(4000),
            "messages": [
                {
                    "content": "timeout then resume",
                    "client_message_id": uuid.uuid4().hex,
                }
            ],
        }
        idem = uuid.uuid4().hex
        status, out, location, elapsed = self.submit(body, idem, "wait=1")
        self.assertEqual(status, 202)
        self.assertIn(out["status"], ["queued", "running"])
        self.assertGreaterEqual(elapsed, 0.95)
        self.assertLess(elapsed, 3)
        self.assertEqual(location, "/api/v1/runs/" + out["run_id"])
        _, retried, _, _ = self.submit(body, idem, "respond-async")
        self.assertEqual(retried["run_id"], out["run_id"])
        self.assertEqual(retried["session_id"], out["session_id"])
        with urlopen(
            Request(
                s.BASE + location + "/stream",
                headers={
                    "Authorization": "Bearer " + self.c.key,
                    "Accept": "text/event-stream",
                },
            ),
            timeout=15,
        ) as response:
            events = response.read().decode()
        self.assertIn("event:run.completed", events.replace("event: ", "event:"))
        self.assertIn(out["run_id"], events)
        final = self.c.call(location, expected=200)[1]
        self.assertEqual(final["status"], "completed")
        self.assertEqual(final["reply"], "blocking check completed")
        self.assertEqual(self.c.admin("/runs/" + out["run_id"])["model_calls"], 1)
        _, repeated, _, _ = self.submit(body, idem)
        self.assertEqual(repeated["run_id"], out["run_id"])
        self.assertEqual(repeated["status"], "completed")
        self.record(
            "timeout_retry_sse_same_run", out, seconds=round(elapsed, 3), model_calls=1
        )

    def test_03_async_precedence_and_invalid_wait(self):
        body = {"agent": self.slow_agent(2200), "messages": [{"content": "async wait"}]}
        idem = uuid.uuid4().hex
        status, rejected, _, _ = self.submit(body, idem, "wait=301")
        self.assertEqual(status, 400)
        self.assertEqual(rejected["error"]["code"], "INVALID_WAIT")
        self.assertNotIn("run_id", rejected)
        status, out, _, elapsed = self.submit(body, idem, "wait=60, respond-async")
        self.assertEqual(status, 202)
        self.assertLess(elapsed, 1.5)
        final = self.c.wait(out)
        self.assertEqual(final["status"], "completed")
        self.assertEqual(self.c.admin("/runs/" + out["run_id"])["model_calls"], 1)
        self.record("async_precedence_invalid_wait", out, seconds=round(elapsed, 3))


if __name__ == "__main__":
    unittest.main(verbosity=2)
