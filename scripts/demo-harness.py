#!/usr/bin/env python3
"""Zero-key 4-act end-to-end demo of PowerHarness capabilities."""

from http.cookiejar import CookieJar
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, Request, build_opener
import argparse
import json
import subprocess
import sys
import time
import uuid

sys.dont_write_bytecode = True

ROOT = Path(__file__).resolve().parent.parent
DEMO_CONFIG = ROOT / "examples/harness-demo.json"


def read_secret(name: str, cli_value: str | None) -> str:
    if cli_value:
        return cli_value.strip()
    local = ROOT / ".secrets" / name
    if local.exists():
        return local.read_text(encoding="utf-8").strip()
    for compose_file in ("compose.quickstart.yaml", "compose.yaml"):
        path = ROOT / compose_file
        if not path.exists():
            continue
        try:
            res = subprocess.run(
                [
                    "docker",
                    "compose",
                    "-f",
                    str(path),
                    "exec",
                    "-T",
                    "iris",
                    "cat",
                    f"/run/secrets/{name}",
                ],
                capture_output=True,
                text=True,
                timeout=8,
            )
            if res.returncode == 0 and res.stdout.strip():
                return res.stdout.strip()
        except Exception:
            pass
    raise SystemExit(
        f"Missing secret '{name}'. Start quickstart via `docker compose -f compose.quickstart.yaml up -d --build` "
        f"or pass --{name}."
    )


class IrisClient:
    def __init__(self, base_url: str, admin_password: str):
        self.base = base_url.rstrip("/")
        self.admin_password = admin_password
        self.csrf = ""
        self.opener = build_opener(HTTPCookieProcessor(CookieJar()))

    def call(
        self,
        path: str,
        body=None,
        method: str | None = None,
        bearer: str | None = None,
        admin: bool = False,
        expected=200,
    ):
        method = method or ("POST" if body is not None else "GET")
        headers = {"Content-Type": "application/json"}
        if bearer:
            headers["Authorization"] = f"Bearer {bearer}"
        if admin and self.csrf:
            headers["X-CSRF-Token"] = self.csrf
        if method not in ("GET", "HEAD"):
            headers["Idempotency-Key"] = str(uuid.uuid4())
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=30) as resp:
                status = resp.status
                raw = resp.read()
        except HTTPError as err:
            status = err.code
            raw = err.read()
        try:
            payload = json.loads(raw) if raw else {}
        except Exception:
            payload = {"raw": raw.decode("utf-8", errors="replace")}
        allowed = [expected] if isinstance(expected, int) else expected
        if expected is not None and status not in allowed:
            raise AssertionError(f"{method} {path} -> HTTP {status}: {payload}")
        return status, payload

    def login(self):
        _, res = self.call(
            "/admin/v1/auth/login",
            {"username": "admin", "password": self.admin_password},
            admin=True,
            expected=200,
        )
        self.csrf = res["csrf_token"]
        return res

    def admin(self, path: str, body=None, method: str | None = None, expected=200):
        return self.call("/admin/v1" + path, body, method=method, admin=True, expected=expected)[1]

    def publish_configs(self, configs: list[dict]) -> list[dict]:
        existing = {(c["kind"], c["config_key"]): c for c in self.admin("/configs")["items"]}
        published = []
        for item in configs:
            key = (item["kind"], item["config_key"])
            cfg = existing.get(key)
            if cfg is None:
                cfg = self.admin(
                    "/configs",
                    {"kind": item["kind"], "config_key": item["config_key"], "name": item["name"]},
                )
            elif cfg.get("status") != "active":
                cfg = self.admin(
                    f"/configs/{cfg['id']}",
                    {"status": "active", "expected_version": cfg["version"]},
                    method="PATCH",
                )
            detail = self.admin(f"/configs/{cfg['id']}")
            current = next(
                (v for v in detail["versions"] if v["id"] == detail.get("published_version_id")),
                None,
            )
            if not (current and current["document"] == item["document"]):
                draft = self.admin(
                    f"/configs/{cfg['id']}/versions",
                    {"version_key": "demo-" + uuid.uuid4().hex[:8], "document": item["document"]},
                )
                ver_path = f"/configs/{cfg['id']}/versions/{draft['id']}"
                val = self.admin(ver_path + "/validate", {})
                assert val["valid"], f"Config validation failed for {key}: {val}"
                self.admin(
                    ver_path + "/publish",
                    {"expected_version": draft["version"], "validated_digest": val["digest"]},
                )
            published.append(self.admin(f"/configs/{cfg['id']}"))
        return published

    def wait_run(self, bearer: str, run_id: str, timeout: float = 20.0) -> dict:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            _, res = self.call(f"/api/v1/runs/{run_id}", bearer=bearer, expected=200)
            if res["status"] not in ("queued", "running"):
                return res
            time.sleep(0.15)
        raise AssertionError(f"Run {run_id} did not settle within {timeout}s")


def banner(title: str):
    print(f"\n{'=' * 72}\n{title}\n{'=' * 72}")


def run_demo(client: IrisClient, cleanup: bool):
    demo_data = json.loads(DEMO_CONFIG.read_text(encoding="utf-8"))
    configs = client.publish_configs(demo_data["configs"])
    print(f"[setup] Published {len(configs)} demo configs (provider=mock, 0 external API keys)")

    # Create a dedicated app with two scoped keys: caller key vs independent approver key.
    app_key_name = "demo-harness-" + uuid.uuid4().hex[:8]
    app = client.admin(
        "/apps",
        {
            "app_key": app_key_name,
            "name": "Harness 演示应用 " + app_key_name[-4:],
            "default_agent": "iris-harness-demo",
            "allowed_agents": ["iris-harness-demo"],
            "scopes": ["runs:read", "runs:write", "tools:execute", "actions:approve"],
        },
    )
    app_id = app["id"]
    caller_key = client.admin(
        f"/apps/{app_id}/api-keys",
        {"scopes": ["runs:read", "runs:write", "tools:execute"], "expires_in_days": 1},
    )
    approver_key = client.admin(
        f"/apps/{app_id}/api-keys",
        {"scopes": ["runs:read", "actions:approve"], "expires_in_days": 1},
    )
    caller_secret = caller_key["api_key"]
    approver_secret = approver_key["api_key"]
    print(f"[setup] Created app={app_id} with separate caller & approver keys")

    session_id = None
    try:
        # ------------------------------------------------------------------
        # Act 1: Initial report (X200 + memory + task + doc search)
        # ------------------------------------------------------------------
        banner("Act 1 · 初次报修：写入多参与者记忆、创建任务并检索 X200 指南")
        _, r1 = client.call(
            "/api/v1/runs",
            {
                "agent": "iris-harness-demo",
                "messages": [{"sender_id": "alice", "content": "我的 X200 开机黑屏，已经重启两次了"}],
            },
            bearer=caller_secret,
            expected=[200, 202],
        )
        r1 = client.wait_run(caller_secret, r1["run_id"])
        session_id = r1["session_id"]
        assert r1["status"] == "completed", r1
        assert "X200" in r1["reply"], r1
        print(f"Alice      : 我的 X200 开机黑屏，已经重启两次了")
        print(f"PowerHarness: {r1['reply']}")
        print(f"Session    : {session_id} (Run: {r1['run_id']})")

        # ------------------------------------------------------------------
        # Act 2: Correction to X300 -> ToolContract blocks mismatched X200 doc
        # ------------------------------------------------------------------
        banner("Act 2 · 中途改口 X300：ToolContract 实时拦截错配资料并保留原故障")
        _, r2 = client.call(
            "/api/v1/runs",
            {
                "session_id": session_id,
                "messages": [{"sender_id": "alice", "content": "不好意思我看错了，设备型号是 X300，不是 X200"}],
            },
            bearer=caller_secret,
            expected=[200, 202],
        )
        r2 = client.wait_run(caller_secret, r2["run_id"])
        assert r2["status"] == "completed", r2
        r2_detail = client.admin(f"/runs/{r2['run_id']}")
        inapplicable = [
            a
            for a in r2_detail.get("actions", [])
            if a.get("tool_id") == "demo.device.docs"
            and a.get("result", {}).get("error", {}).get("code") == "INAPPLICABLE_RESULT"
        ]
        assert inapplicable, f"Expected INAPPLICABLE_RESULT action in {r2_detail}"
        facts = client.admin(f"/sessions/{session_id}").get("working_state", {}).get("facts", {}).get("alice", {})
        assert facts.get("device_model", {}).get("value") == "X300", facts
        assert facts.get("symptom", {}).get("value") == "开机黑屏，已重启两次", facts
        print(f"Alice      : 不好意思我看错了，设备型号是 X300，不是 X200")
        print(f"Guard      : ToolContract 拦截错配查询 -> code=INAPPLICABLE_RESULT (action={inapplicable[0]['id']})")
        print(f"Memory     : alice.device_model=X300, alice.symptom={facts['symptom']['value']}")
        print(f"PowerHarness: {r2['reply']}")

        # ------------------------------------------------------------------
        # Act 3: Confirm ticket -> pauses for approval & releases session slot
        # ------------------------------------------------------------------
        banner("Act 3 · 确认建单：触发写操作逐动作审批，且释放会话执行位允许并发提问")
        _, r3 = client.call(
            "/api/v1/runs",
            {
                "session_id": session_id,
                "messages": [{"sender_id": "alice", "content": "好的，请按 X300 直接帮我提交维修工单"}],
            },
            bearer=caller_secret,
            expected=[200, 202],
        )
        r3 = client.wait_run(caller_secret, r3["run_id"])
        assert r3["status"] == "needs_action", r3
        assert r3.get("stop_reason") == "approval_required", r3
        pending = [a for a in r3.get("actions", []) if a.get("state") == "awaiting_approval"]
        assert len(pending) == 1, r3
        action_id = pending[0]["action_id"]
        print(f"Alice   : 好的，请按 X300 直接帮我提交维修工单")
        print(f"Paused  : status={r3['status']}, stop_reason={r3['stop_reason']}, action={action_id}")

        # Verify another participant in the SAME session is not blocked while awaiting approval!
        _, r3b = client.call(
            "/api/v1/runs",
            {
                "session_id": session_id,
                "messages": [{"sender_id": "bob", "content": "顺便问一下 X 系列质保几年？"}],
            },
            bearer=caller_secret,
            expected=[200, 202],
        )
        r3b = client.wait_run(caller_secret, r3b["run_id"])
        assert r3b["status"] == "completed", r3b
        print(f"Bob        : 顺便问一下 X 系列质保几年？（审批等待期间同会话并发插问）")
        print(f"PowerHarness: {r3b['reply']}")

        # ------------------------------------------------------------------
        # Act 4: Independent approver approves -> Run resumes & creates ticket
        # ------------------------------------------------------------------
        banner("Act 4 · 独立审批方放行：从检查点恢复执行并生成持久化业务回执")
        _, decided = client.call(
            f"/api/v1/runs/{r3['run_id']}/actions/{action_id}/decision",
            {
                "decision": "approve",
                "operator_id": "supervisor_li",
                "reason": "已核实 X300 黑屏现象，准予建单",
            },
            bearer=approver_secret,
            expected=200,
        )
        assert decided["run_id"] == r3["run_id"], decided
        r4 = client.wait_run(caller_secret, r3["run_id"])
        assert r4["status"] == "completed", r4
        r4_detail = client.admin(f"/runs/{r3['run_id']}")
        ticket_action = next(
            a for a in r4_detail.get("actions", []) if a["id"] == action_id
        )
        assert ticket_action["status"] == "succeeded", ticket_action
        ticket_id = ticket_action["result"]["ticket_id"]
        assert ticket_id.startswith("TEST-JAVA-"), ticket_action
        print(f"Approver   : supervisor_li 批准动作 {action_id}")
        print(f"Receipt    : demo.ticket 执行成功 -> ticket_id={ticket_id}")
        print(f"PowerHarness: {r4['reply']}")
        print(f"\n控制台查看本次全链路时间线: {client.base}/console/sessions/{session_id}")
        print("DEMO PASSED: 4/4 acts verified.")
    finally:
        if cleanup:
            banner("Cleanup · 清理演示应用、密钥与配置")
            for k in (caller_key["key_id"], approver_key["key_id"]):
                client.admin(f"/api-keys/{k}/revoke", {})
                client.admin(f"/api-keys/{k}", method="DELETE")
            latest_app = next(
                a for a in client.admin("/apps")["items"] if a["id"] == app_id
            )
            client.admin(
                f"/apps/{app_id}",
                {
                    "name": latest_app["name"],
                    "status": "inactive",
                    "default_agent": None,
                    "allowed_agents": [],
                    "scopes": [],
                    "quota": latest_app.get("quota", {"requests_per_minute": 120, "max_queue": 50}),
                    "expected_version": latest_app["version"],
                },
                method="PATCH",
            )
            # Disable demo configs (agent first, then tools, then model)
            for key in ("iris-harness-demo", "demo.device.docs", "demo.ticket.create", "demo-harness-model"):
                items = [c for c in client.admin("/configs")["items"] if c["config_key"] == key]
                for cfg in items:
                    if cfg.get("status") == "active":
                        client.admin(
                            f"/configs/{cfg['id']}",
                            {"status": "inactive", "expected_version": cfg["version"]},
                            method="PATCH",
                        )
            # Read-only verification of cleanup state
            check_app = next(a for a in client.admin("/apps")["items"] if a["id"] == app_id)
            assert check_app["status"] == "inactive", check_app
            assert client.admin(f"/apps/{app_id}/api-keys")["items"] == []
            print(f"[cleanup] Revoked/deleted keys, inactivated app={app_id} and demo configs.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8080", help="Iris base URL")
    parser.add_argument("--admin-password", help="Admin password override")
    parser.add_argument("--cleanup", action="store_true", help="Revoke keys and deactivate demo app/configs after run")
    args = parser.parse_args()

    password = read_secret("admin-password", args.admin_password)
    client = IrisClient(args.url, password)
    client.login()
    run_demo(client, args.cleanup)


if __name__ == "__main__":
    main()
