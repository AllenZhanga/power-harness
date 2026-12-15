#!/usr/bin/env python3
"""Exercise a packaged Skill in disposable storage. Optionally run its cases on the live model."""

import argparse
import os
import subprocess
import io
import json
from pathlib import Path
import runpy
import time
import zipfile

fixture = runpy.run_path(str(Path(__file__).with_name("test_fixture.py")))
publish = fixture["publish"]


def bundle(admin):
    data = io.BytesIO()
    folder = Path("examples/service-status")
    with zipfile.ZipFile(data, "w") as archive:
        for path in sorted(folder.rglob("*")):
            if path.is_file():
                archive.write(path, path.relative_to(folder.parent))
    upload = admin.call(
        "/media/uploads",
        dict(
            filename="service-status.zip",
            mime_type="application/zip",
            size_bytes=len(data.getvalue()),
        ),
    )
    print("upload", upload["upload_id"])
    path = "/media/uploads/" + upload["upload_id"]
    admin.call(
        path + "/content",
        data.getvalue(),
        method="PUT",
        extra={"Content-Type": "application/octet-stream"},
    )
    media = admin.call(path + "/complete", None, method="POST")
    print("media", media["id"])
    skill = admin.call("/configs/imports", dict(bundle_ref=media["id"]))["items"][0]
    print("import", skill["config_id"], skill["version_id"])
    path = "/configs/" + skill["config_id"] + "/versions/" + skill["version_id"]
    validation = admin.call(path + "/validate", {})
    assert validation["valid"], validation
    admin.call(
        path + "/publish",
        dict(
            expected_version=admin.call("/configs/" + skill["config_id"])["versions"][
                0
            ]["version"],
            validated_digest=validation["digest"],
        ),
    )
    return skill


def tool(function, **args):
    return dict(
        role="assistant",
        tool_calls=[
            dict(
                type="function",
                function=dict(name=function, arguments=json.dumps(args)),
            )
        ],
    )


def install(admin, live=False):
    skill = bundle(admin)
    publish(
        admin,
        "tool",
        "progress",
        dict(
            name="progress",
            description="按维修单号查询最新进度",
            effect="read",
            execution_mode="caller",
            input_schema=dict(
                type="object",
                properties=dict(ref=dict(type="string")),
                required=["ref"],
                additionalProperties=False,
            ),
        ),
    )
    if live:
        model = dict(
            provider="deepseek",
            model_id="deepseek-flash",
            secret_ref="deepseek-api-key",
            thinking="disabled",
            timeout_seconds=40,
        )
    else:
        model = dict(
            provider="mock",
            script=[
                tool("activate_skill", name="service-status"),
                tool("progress", ref="T862"),
                tool(
                    "read_skill_resource",
                    name="service-status",
                    path="references/status.md",
                ),
                tool(
                    "write_memory",
                    updates=[dict(subject="user_test", key="ref", value="T862")],
                ),
                dict(role="assistant", content="维修单 T862 当前待取件。"),
            ],
        )
    publish(admin, "model", "trial-model", model)
    publish(
        admin,
        "agent",
        "trial-agent",
        dict(
            model="trial-model",
            skills=["service-status"],
            tools=["progress"],
            builtin_tools=["write_memory", "read_memory"],
            instructions="简短中文回答。按需选用 Skill，状态说明以指南为准。",
        ),
    )
    publish(admin, "agent", "unbound", dict(model="trial-model"))
    return skill


def execute(admin, name, agent="trial-agent", mode="simulation", status=200):
    spec = {"skill": "service-status@1.0.0", "case": name, "agent": agent}
    item = admin.call("/test-executions", dict(mode=mode, skill_case=spec), status)
    if status != 200:
        return item["error"]["code"]
    print("execution", item["id"], name)
    assert "tests" not in item["config_snapshot"]["resolved_config"]["skills"][0]
    for _ in range(200):
        time.sleep(0.6)
        row = admin.call("/test-executions/" + item["id"])
        if row["status"] in ("completed", "failed"):
            report = row["assertions"]
            print("session", row.get("session_id"), row["status"], report.get("error"))
            for t in report.get("evidence_refs", []):
                print(
                    "run",
                    t["run_id"],
                    t["calls"],
                    [r["action_id"] for r in t["ledger"]],
                    t["reply"],
                )
            return report
    raise TimeoutError(name)


def check_version_drift(admin, name):
    # A floating tool upgrade must not silently displace the Skill's pinned contract.
    progress = next(
        c for c in admin.call("/configs")["items"] if c["config_key"] == "progress"
    )
    versions = "/configs/" + progress["id"] + "/versions"
    version = admin.call(
        versions, dict(version_key="2.0", document=progress["published_document"])
    )
    print("new tool revision", version["id"])
    path = versions + "/" + version["id"]
    validation = admin.call(path + "/validate", {})
    assert validation["valid"], validation
    admin.call(
        path + "/publish",
        dict(
            expected_version=version["version"], validated_digest=validation["digest"]
        ),
    )
    assert execute(admin, name, status=422) == "SKILL_TOOL_DEPENDENCY"


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--live", action="store_true")
    mode.add_argument(
        "--ui",
        action="store_true",
        help="Use Playwright against the packaged console with a scripted model",
    )
    args = parser.parse_args()
    with fixture["environment"]() as settings:
        if args.live:
            key = settings[0] / "deepseek-api-key"
            key.unlink()
            key.symlink_to(Path(".secrets/deepseek-api-key").resolve(strict=True))
        with fixture["start"](*settings, "lite") as url:
            admin = fixture["Client"](url, settings[-1])
            skill = install(admin, args.live)
            name = "查询并解释进度"
            assert (
                execute(admin, name, agent="unbound", status=422) == "SKILL_NOT_BOUND"
            )
            assert (
                execute(admin, name, mode="sandbox", status=422) == "INVALID_TEST_MODE"
            )
            if args.ui:
                env = dict(
                    os.environ,
                    IRIS_TRIAL_FIXTURE=json.dumps(
                        dict(url=url, password=settings[-1], id=skill["config_id"])
                    ),
                )
                subprocess.run(
                    ["node", "tests/skill-trials.mjs"],
                    cwd="iris-console",
                    env=env,
                    check=True,
                )
            reports = [execute(admin, name)]
            if not args.live:
                check_version_drift(admin, name)
            if args.live:
                reports.extend(execute(admin, key) for key in ("单号缺失", "无关请求"))
            assert all(r.get("passed") for r in reports), [
                x for r in reports for x in r.get("assertions", []) if not x["passed"]
            ]


if __name__ == "__main__":
    main()
